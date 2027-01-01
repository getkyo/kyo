package kyo.net.internal.posix

import kyo.*
import kyo.ffi.Buffer
import kyo.ffi.Ffi
import kyo.net.Test
import kyo.net.internal.transport.ReadOutcome

/** Reproduce-first regression for a `CLOSE_WAIT` leak in the deferred fd-close guard: in [[IoUringDriver.registerDeferredClose]]'s deferred branch (an
  * in-flight recv races a close), registering the handle in its private `closeAfterDrain` map WITHOUT holding [[PosixHandle]]'s guard
  * open for that window leaves it invisible to the guard, so a concurrent, unrelated `PosixHandle.close` caller that loses the
  * `claimFdClose` race below (any release path that reaches `PosixHandle.close` unconditionally, regardless of the claim outcome, while
  * the driver still owes the deferred close) would see zero active holders and run `freeResources` immediately -- before
  * `closeNow` ever installs the real `close(fd)` credit (`fdCloseSink`). `freeResources` runs at most once per handle, so once it has run
  * with no credit installed, `closeNow`'s LATER `PosixHandle.close` call (once the recv's CQE finally reaps) is a no-op: the just-installed
  * credit sits unconsumed forever and the real `close(fd)` syscall never runs, leaving the socket in `CLOSE_WAIT` past process exit.
  *
  * `registerDeferredClose` holds a guard slot ([[PosixHandle.beginDeferredClose]]) for the entire deferred window, acquired
  * BEFORE attempting `claimFdClose`, released only once `closeNow` has installed the credit ([[IoUringDriver.dischargeDeferredClose]]). A
  * concurrent `PosixHandle.close` caller sees an active holder and correctly defers instead of freeing prematurely, regardless of which
  * side wins the (independent) `claimFdClose` race.
  *
  * Anti-flakiness: awaits `driver.hasInFlightRead(handle)` becoming true (the recv is genuinely kernel-owned) before closing, then drives
  * the racing `PosixHandle.close` call itself through `submitEngineOp`, in the SAME op-drain batch as `closeHandle`'s own submission
  * (`drainEngineOps` runs the whole queued batch to completion before the reap carrier ever waits for or processes a CQE), rather than
  * from a separate fiber woken by a completed promise: waking a parked fiber is a real scheduling hop, and gives the reap carrier's own
  * CQE-driven `closeNow` (triggered by the `shutdown(SHUT_RD)` above, which resolves near-instantly on a loopback pair) ample time to win
  * that race first, so the racer's close would land on an already-closed handle instead of the live one and the bug would not reproduce.
  * Routing the racer through the engine queue instead pins the interleaving deterministically: it runs strictly after
  * `registerDeferredClose` has completed (with or without its guard hold) and strictly before the recv's
  * CQE can be reaped. The final assertion awaits `RecordingSocketBindings.closed`, a per-fd latch that only ever completes once the real
  * `close(fd)` syscall actually runs, rather than polling.
  */
class IoUringDriverDeferredCloseGuardTest extends Test:

    import AllowUnsafe.embrace.danger

    private def withConnection[A](f: (IoUringDriver, PosixHandle, RecordingSocketBindings, Fiber.Unsafe[Unit, Any]) => A <
        (Async & Abort[Timeout]))(using
        Frame
    ): A < (Async & Abort[Timeout]) =
        PosixTestSockets.assumeUring()
        val depth     = math.max(256, kyo.net.ioPoolSize() * 64)
        val realUring = Ffi.load[IoUringBindings]
        val realRing  = Buffer.alloc[Byte](realUring.kyo_uring_sizeof().toInt)
        val rc        = realUring.io_uring_queue_init(depth, realRing, 0)
        if rc != 0 then
            realRing.close()
            throw Closed("IoUringDriverDeferredCloseGuardTest", summon[Frame], s"queue_init failed: rc=$rc")
        val spy     = RecordingSocketBindings(Ffi.load[SocketBindings])
        val driver  = TestDrivers.forBindings(realUring, realRing, spy)
        val stopped = driver.start()
        Sync.ensure(Sync.defer(driver.close())) {
            PosixTestSockets.loopbackPair(spy).map { case (client, accepted) =>
                val handle = PosixHandle.socket(accepted, PosixHandle.DefaultReadBufferSize, Absent, Frame.internal)
                handle.driver = driver
                Sync.ensure(Sync.defer(discard(spy.close(client)))) {
                    f(driver, handle, spy, stopped)
                }
            }
        }
    end withConnection

    "IoUringDriver deferred close guard race" - {

        "closing a split descriptor cancels an idle recv without closing the borrowed socket" in {
            withConnection { (driver, owner, spy, _) =>
                val handle = PosixHandle.split(owner.readFd, 1, PosixHandle.DefaultReadBufferSize, Frame.internal)
                handle.driver = driver
                val conn = kyo.net.internal.transport.Connection.init(handle, driver, 1)
                Sync.ensure(Sync.defer(driver.closeHandle(owner))) {
                    discard(conn.start())
                    driver.submitEngineOp(() => conn.close())
                    Async.timeout(5.seconds)(conn.released.safe.get).map { _ =>
                        assert(spy.closeCounts.getOrDefault(owner.readFd, 0) == 0)
                    }
                }
            }
        }

        "abort discards writes still queued on the engine before they reach the socket" in {
            withConnection { (driver, handle, _, _) =>
                val conn = kyo.net.internal.transport.Connection.init(handle, driver, 1)
                val sent = Promise.Unsafe.init[Boolean, Any]()
                driver.submitEngineOp { () =>
                    discard(driver.write(handle, Span.fromUnsafe(Array[Byte](1)), 0))
                    driver.submitEngineOp(() => sent.completeDiscard(Result.succeed(handle.rawSendInFlight)))
                    conn.abort()
                }
                conn.released.safe.get.andThen(sent.safe.get).map(inFlight => assert(!inFlight))
            }
        }

        "driver shutdown discharges a connection waiting for its final send" in {
            withConnection { (driver, handle, spy, stopped) =>
                val conn    = kyo.net.internal.transport.Connection.init(handle, driver, 1)
                val payload = Span.fromUnsafe(new Array[Byte](8 * 1024 * 1024))
                // Queue the send, drain request and driver shutdown on the same turn, before a send completion can run.
                driver.submitEngineOp { () =>
                    discard(conn.start())
                    discard(conn.outbound.offer(payload))
                    conn.close()
                    driver.submitEngineOp(() => driver.close())
                }
                stopped.safe.get.map { _ =>
                    assert(spy.closeCounts.getOrDefault(handle.readFd, 0) == 1)
                    assert(conn.released.done())
                }
            }
        }

        "a driver-initiated close publishes release only after the socket close completes" in {
            withConnection { (driver, handle, spy, _) =>
                val conn = kyo.net.internal.transport.Connection.init(handle, driver, 1)
                val hold = spy.holdClose(handle.readFd)
                // A fatal record can send the handle to the driver before the read pump asks the connection to close.
                driver.closeHandle(handle)
                for
                    _ <- spy.closed(handle.readFd).safe.get
                    pending = !conn.released.done()
                    _ <- Sync.defer {
                        conn.close()
                        hold.completeUnitDiscard()
                    }
                    _ <- conn.released.safe.get
                yield
                    assert(pending)
                    assert(spy.closeCounts.getOrDefault(handle.readFd, 0) == 1)
                end for
            }
        }

        "keeps a racing PosixHandle.close caller deferred until the real close(fd) credit is installed, so it is never stranded" in {
            PosixTestSockets.assumeUring()
            given Frame   = Frame.internal
            val depth     = math.max(256, kyo.net.ioPoolSize() * 64)
            val realUring = Ffi.load[IoUringBindings]
            val realRing  = Buffer.alloc[Byte](realUring.kyo_uring_sizeof().toInt)
            val rc        = realUring.io_uring_queue_init(depth, realRing, 0)
            if rc != 0 then
                realRing.close()
                throw Closed("IoUringDriverDeferredCloseGuardTest", summon[Frame], s"queue_init failed: rc=$rc")
            val spy    = RecordingSocketBindings(Ffi.load[SocketBindings])
            val driver = TestDrivers.forBindings(realUring, realRing, spy)
            discard(driver.start())
            Sync.ensure(Sync.defer(driver.close())) {
                PosixTestSockets.loopbackPair(spy).map { case (client, accepted) =>
                    val handle = PosixHandle.socket(accepted, PosixHandle.DefaultReadBufferSize, Absent, Frame.internal)
                    handle.driver = driver
                    Sync.ensure(Sync.defer(discard(spy.close(client)))) {
                        val readPromise = Promise.Unsafe.init[ReadOutcome, Abort[Closed]]()
                        driver.awaitRead(handle, readPromise)
                        assertEventually(Sync.defer(driver.hasInFlightRead(handle))).map { _ =>
                            driver.closeHandle(handle)
                            // Drive the racer through the SAME engine queue as closeHandle's own submission: drainEngineOps runs the
                            // whole batch (closeHandle's op, then this one) to completion before the reap carrier ever waits for or
                            // processes a CQE, so this op is guaranteed to observe registerDeferredClose's completed state (won
                            // claimFdClose, taken the deferred-close guard hold) and to run strictly before the recv's CQE
                            // can reap -- the exact "racer lands while the close is still deferred" interleaving the bug requires,
                            // pinned deterministically instead of left to a fiber-wakeup-vs-kernel-reap race.
                            val racerClaimedFd = new java.util.concurrent.atomic.AtomicBoolean(true)
                            val racerDone      = Promise.Unsafe.init[Unit, Abort[Closed]]()
                            driver.submitEngineOp { () =>
                                // Simulate a transport-path racer that loses the fd claim (registerDeferredClose already won it above)
                                // but calls PosixHandle.close unconditionally regardless of that outcome.
                                racerClaimedFd.set(handle.claimFdClose())
                                PosixHandle.close(handle)
                                racerDone.completeDiscard(Result.succeed(()))
                            }
                            racerDone.safe.get.map { _ =>
                                assert(!racerClaimedFd.get(), "test setup: registerDeferredClose must already own the fd claim")
                                // The recv is still kernel-owned at this point (registerDeferredClose's shutdown(SHUT_RD) above forces
                                // it to EOF soon, but has not necessarily reaped yet); the real close(fd) can only run once that CQE
                                // reaps and discharges closeAfterDrain. Bounded, not a sleep: a real settle would need to reap a CQE on
                                // the driver's own dedicated thread, which happens on its own schedule.
                                Abort.run[Closed | Timeout](Async.timeout(5.seconds)(spy.closed(accepted).safe.get)).map { outcome =>
                                    assert(
                                        outcome.isSuccess,
                                        "the real close(fd) for the deferred handle never ran: the racing PosixHandle.close call stole " +
                                            s"the one-shot terminal free before the credit existed, stranding it forever. Got $outcome"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        "does not strand the deferred close when one handle is closeHandle'd twice while a recv is in flight (one guard hold per closeAfterDrain entry)" in {
            PosixTestSockets.assumeUring()
            given Frame   = Frame.internal
            val depth     = math.max(256, kyo.net.ioPoolSize() * 64)
            val realUring = Ffi.load[IoUringBindings]
            val realRing  = Buffer.alloc[Byte](realUring.kyo_uring_sizeof().toInt)
            val rc        = realUring.io_uring_queue_init(depth, realRing, 0)
            if rc != 0 then
                realRing.close()
                throw Closed("IoUringDriverDeferredCloseGuardTest", summon[Frame], s"queue_init failed: rc=$rc")
            val spy    = RecordingSocketBindings(Ffi.load[SocketBindings])
            val driver = TestDrivers.forBindings(realUring, realRing, spy)
            discard(driver.start())
            Sync.ensure(Sync.defer(driver.close())) {
                PosixTestSockets.loopbackPair(spy).map { case (client, accepted) =>
                    val handle = PosixHandle.socket(accepted, PosixHandle.DefaultReadBufferSize, Absent, Frame.internal)
                    handle.driver = driver
                    Sync.ensure(Sync.defer(discard(spy.close(client)))) {
                        val readPromise = Promise.Unsafe.init[ReadOutcome, Abort[Closed]]()
                        driver.awaitRead(handle, readPromise)
                        assertEventually(Sync.defer(driver.hasInFlightRead(handle))).map { _ =>
                            // The production double-close shape (an onFatal closeHandle plus the ReadPump-teardown closeHandle, both drained
                            // in one pass while an unrelated in-flight op keeps inFlight above zero), collapsed to its driver-level essence:
                            // two closeHandle calls for the same handle. Both are adjacent in the engine queue and drain in one
                            // drainEngineOps pass, before the SHUT_RD-forced EOF CQE can reap (the reap carrier runs the whole queued batch
                            // to completion before it processes a CQE), so both observe inFlight == 1 and both take registerDeferredClose's
                            // deferral branch. Under the bug the second stacks a redundant beginDeferredClose hold behind the single
                            // closeAfterDrain entry: the one discharge under-releases the guard, freeResources never runs, and the installed
                            // close(fd) credit strands forever.
                            driver.closeHandle(handle)
                            driver.closeHandle(handle)
                            // Bounded, not a sleep: the real close(fd) runs only once the recv's CQE reaps and discharges closeAfterDrain,
                            // on the driver's own dedicated reap thread. spy.closed is a per-fd latch completed only by the real close(fd).
                            Abort.run[Closed | Timeout](Async.timeout(5.seconds)(spy.closed(accepted).safe.get)).map { outcome =>
                                assert(
                                    outcome.isSuccess,
                                    "the real close(fd) never ran: a second closeHandle stacked a redundant deferred-close guard hold behind " +
                                        s"the single closeAfterDrain entry, stranding the terminal free forever. Got $outcome"
                                )
                            }
                        }
                    }
                }
            }
        }
    }

end IoUringDriverDeferredCloseGuardTest
