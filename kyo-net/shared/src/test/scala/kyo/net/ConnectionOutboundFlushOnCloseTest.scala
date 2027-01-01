package kyo.net

import kyo.*
import kyo.net.internal.transport.Connection
import kyo.net.internal.transport.IoDriver
import kyo.net.internal.transport.ReadOutcome
import kyo.net.internal.transport.WriteResult

/** The write-side half of the flush-before-close contract: the queued outbound is flushed to the driver BEFORE the fd is closed. The teardown's
  * ReleaseRequested -> Draining -> AwaitingInFlight gate waits on the WRITE-side drain (the WritePump takes the closing outbound channel to empty and writes
  * each span, then re-enters closeFn), so every queued span is written before closeHandle runs.
  *
  * The SpyDriver records whether any `write` lands AFTER `closeHandle` (an ordering violation) and counts the writes; the closeHandle promise is
  * the deterministic settle point (no sleep).
  */
class ConnectionOutboundFlushOnCloseTest extends Test:

    import AllowUnsafe.embrace.danger
    given Frame = Frame.internal

    private class SpyDriver extends IoDriver[Unit]:
        val writeCount      = AtomicInt.Unsafe.init(0)
        val closeHandleSeen = AtomicBoolean.Unsafe.init(false)
        val writeAfterClose = AtomicBoolean.Unsafe.init(false)
        val closeHandleDone = Promise.Unsafe.init[Unit, Any]()

        def start()(using AllowUnsafe, Frame): Fiber.Unsafe[Unit, Any] =
            Promise.Unsafe.init[Unit, Any]().asInstanceOf[Fiber.Unsafe[Unit, Any]]
        def awaitRead(handle: Unit, promise: Promise.Unsafe[ReadOutcome, Abort[Closed]])(using AllowUnsafe, Frame): Unit             = ()
        def awaitWritable(handle: Unit, promise: Promise.Unsafe[Unit, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit = ()
        def awaitConnect(handle: Unit, promise: Promise.Unsafe[Unit, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit  = ()
        def awaitAccept(handle: Unit, promise: Promise.Unsafe[Int, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit    = ()
        def write(handle: Unit, data: Span[Byte], offset: Int)(using AllowUnsafe): WriteResult                                       =
            if closeHandleSeen.get() then writeAfterClose.set(true)
            discard(writeCount.incrementAndGet())
            WriteResult.Done
        end write
        def cancel(handle: Unit)(using AllowUnsafe, Frame): Unit      = ()
        def closeHandle(handle: Unit)(using AllowUnsafe, Frame): Unit =
            closeHandleSeen.set(true)
            discard(closeHandleDone.complete(Result.succeed(())))
        def releaseFd(handle: Unit, closeFd: () => Unit)(using AllowUnsafe, Frame): Unit     = closeFd()
        def closeListener(handle: Unit, closeFd: () => Unit)(using AllowUnsafe, Frame): Unit =
            try cancel(handle)
            finally releaseFd(handle, closeFd)
        def close()(using AllowUnsafe, Frame): Unit = ()
        def label: String                           = "SpyDriver"
        def handleLabel(handle: Unit): String       = "spy"
    end SpyDriver

    "queued-outbound-flushed-before-fd-close" in {
        val spy   = new SpyDriver
        val conn  = Connection.init[Unit]((), spy, 8)
        val spans = List(Span(1.toByte), Span(2.toByte), Span(3.toByte))
        conn.start()
        for
            _ <- Sync.defer(spans.foreach(s => discard(conn.outbound.offer(s))))
            _ <- Sync.defer(conn.close())
            _ <- spy.closeHandleDone.safe.get
        yield
            assert(!spy.writeAfterClose.get(), "no outbound write may land after the fd close (the write-side drain gates the close)")
            assert(
                spy.writeCount.get() == spans.size,
                s"all ${spans.size} queued outbound spans must be flushed before the close, got ${spy.writeCount.get()}"
            )
        end for
    }

    "release waits for both the driver tail and the deferred descriptor close" in {
        val drain      = Promise.Unsafe.init[Unit, Any]()
        val descriptor = Promise.Unsafe.init[Unit, Any]()
        val spy        = new SpyDriver:
            override def awaitWriteDrain(handle: Unit, drained: () => Unit)(using AllowUnsafe, Frame): Unit =
                drain.onComplete(_ => drained())
            override def closeConnection(handle: Unit, abort: Boolean, released: Promise.Unsafe[Unit, Any])(using
                AllowUnsafe,
                Frame
            ): Unit =
                closeHandle(handle)
                descriptor.onComplete(_ => released.completeUnitDiscard())
            end closeConnection
        val conn = Connection.init[Unit]((), spy, 1)
        conn.start()
        discard(conn.outbound.offer(Span(1.toByte)))
        conn.close()
        assert(!spy.closeHandleSeen.get())
        drain.completeUnitDiscard()
        assert(spy.closeHandleSeen.get())
        assert(!conn.released.done())
        descriptor.completeUnitDiscard()
        assert(conn.released.done())
    }

    "close flush grace" - {

        "progress below the driver high-water mark renews the grace window after the pump has finished" in {
            Clock.withTimeControl { tc =>
                Clock.get.map { clock =>
                    val pending = AtomicInt.Unsafe.init(2)
                    val aborted = AtomicBoolean.Unsafe.init(false)
                    val drain   = Promise.Unsafe.init[Unit, Any]()
                    val driver  = new SpyDriver:
                        override def pendingWriteBytes(handle: Unit)(using AllowUnsafe): Int                            = pending.get()
                        override def awaitWriteDrain(handle: Unit, drained: () => Unit)(using AllowUnsafe, Frame): Unit =
                            drain.onComplete(_ => drained())
                        override def closeConnection(handle: Unit, abort: Boolean, released: Promise.Unsafe[Unit, Any])(using
                            AllowUnsafe,
                            Frame
                        ): Unit =
                            aborted.set(abort)
                            super.closeConnection(handle, abort, released)
                        end closeConnection
                    val conn = Connection.init[Unit]((), driver, 1, closeFlushGrace = 1.second, clock = clock)
                    discard(conn.start())
                    discard(conn.outbound.offer(Span(1.toByte, 2.toByte)))
                    conn.close()
                    pending.set(1)
                    for
                        _ <- tc.advance(1.second)
                        _ = assert(!conn.released.done())
                        _ <- tc.advance(1.second)
                    yield
                        assert(aborted.get())
                        assert(conn.released.done())
                        drain.completeUnitDiscard()
                        assert(aborted.get())
                    end for
                }
            }
        }

        /** Writes one byte per call and parks on writability after each, so the test decides when the peer reads. `cancel` fails the parked
          * writable the way the real drivers do.
          */
        final class StalledPeerDriver extends IoDriver[Unit]:
            val written                                                                     = AtomicInt.Unsafe.init(0)
            val closeHandleCalls                                                            = AtomicInt.Unsafe.init(0)
            @volatile var parked: Maybe[Promise.Unsafe[Unit, Abort[Closed | NetException]]] = Absent

            def peerReads()(using AllowUnsafe): Unit =
                parked.foreach { p =>
                    parked = Absent
                    p.completeDiscard(Result.succeed(()))
                }

            def start()(using AllowUnsafe, Frame): Fiber.Unsafe[Unit, Any] =
                Promise.Unsafe.init[Unit, Any]().asInstanceOf[Fiber.Unsafe[Unit, Any]]
            def awaitRead(handle: Unit, promise: Promise.Unsafe[ReadOutcome, Abort[Closed]])(using AllowUnsafe, Frame): Unit = ()
            def awaitWritable(handle: Unit, promise: Promise.Unsafe[Unit, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit =
                parked = Present(promise)
            def awaitConnect(handle: Unit, promise: Promise.Unsafe[Unit, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit = ()
            def awaitAccept(handle: Unit, promise: Promise.Unsafe[Int, Abort[Closed | NetException]])(using AllowUnsafe, Frame): Unit   = ()
            def write(handle: Unit, data: Span[Byte], offset: Int)(using AllowUnsafe): WriteResult                                      =
                discard(written.incrementAndGet())
                if offset + 1 < data.size then WriteResult.Partial(data, offset + 1) else WriteResult.Done
            def cancel(handle: Unit)(using AllowUnsafe, Frame): Unit =
                parked.foreach { p =>
                    parked = Absent
                    p.completeDiscard(Result.fail(Closed("stalled peer", summon[Frame], "canceled")))
                }
            def closeHandle(handle: Unit)(using AllowUnsafe, Frame): Unit                    = discard(closeHandleCalls.incrementAndGet())
            def releaseFd(handle: Unit, closeFd: () => Unit)(using AllowUnsafe, Frame): Unit = closeFd()
            def closeListener(handle: Unit, closeFd: () => Unit)(using AllowUnsafe, Frame): Unit =
                try cancel(handle)
                finally releaseFd(handle, closeFd)
            def close()(using AllowUnsafe, Frame): Unit = ()
            def label: String                           = "StalledPeerDriver"
            def handleLabel(handle: Unit): String       = "stalled"
        end StalledPeerDriver

        "a repeated close cannot overtake a parked write or the next queued span" in {
            val driver = new StalledPeerDriver
            val conn   = Connection.init[Unit]((), driver, 1)
            conn.start()
            discard(conn.outbound.offer(Span(1.toByte, 2.toByte)))
            discard(conn.outbound.offer(Span(3.toByte)))
            conn.close()
            conn.close()
            assert(driver.closeHandleCalls.get() == 0)
            driver.peerReads()
            assert(driver.written.get() == 3)
            assert(driver.closeHandleCalls.get() == 1)
        }

        "abort cuts short a stalled graceful close and a cancelled waiter cannot consume the release" in {
            val driver = new StalledPeerDriver
            val conn   = Connection.init[Unit]((), driver, 1)
            conn.start()
            discard(conn.outbound.offer(Span(1.toByte, 2.toByte)))
            discard(conn.outbound.offer(Span(3.toByte)))
            conn.close()
            for
                waiter <- Fiber.init(conn.released.safe.get)
                _      <- waiter.interrupt
                pending = !conn.released.done()
                _ <- Sync.defer {
                    conn.abort()
                    conn.close()
                    conn.abort()
                }
                _ <- conn.released.safe.get
            yield
                assert(pending)
                assert(driver.closeHandleCalls.get() == 1)
                assert(driver.written.get() == 1)
                assert(driver.parked.isEmpty)
            end for
        }

        "the tail of a span parked mid-write reaches the peer before the fd closes" in {
            val driver = new StalledPeerDriver
            val conn   = Connection.init[Unit]((), driver, 8)
            conn.start()
            discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](3)(1))))
            conn.close()
            assert(
                driver.closeHandleCalls.get() == 0,
                s"close must wait for the parked span's tail; closeHandle=${driver.closeHandleCalls.get()}"
            )
            driver.peerReads()
            driver.peerReads()
            assert(driver.written.get() == 3, s"every byte of the parked span must be written; writes=${driver.written.get()}")
            assert(
                driver.closeHandleCalls.get() == 1,
                s"the fd must close once the tail is written; closeHandle=${driver.closeHandleCalls.get()}"
            )
        }

        "a peer that never reads is released after a window with no write progress" in {
            Clock.withTimeControl { tc =>
                Clock.get.map { clock =>
                    val driver = new StalledPeerDriver
                    val conn   = Connection.init[Unit]((), driver, 8, closeFlushGrace = 1.second, clock = clock)
                    conn.start()
                    discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](8)(1))))
                    discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](8)(2))))
                    conn.close()
                    assert(
                        driver.closeHandleCalls.get() == 0,
                        s"the flush must start out waiting; closeHandle=${driver.closeHandleCalls.get()}"
                    )
                    tc.advance(1.second).map { _ =>
                        assert(
                            driver.closeHandleCalls.get() == 1,
                            s"a window with no write progress must release the fd; closeHandle=${driver.closeHandleCalls.get()}"
                        )
                        assert(driver.written.get() == 1, s"nothing may be written after the release; writes=${driver.written.get()}")
                        assert(!conn.isOpen, "the released connection must read as closed")
                    }
                }
            }
        }

        "a peer that keeps reading is never cut and receives the whole tail" in {
            Clock.withTimeControl { tc =>
                Clock.get.map { clock =>
                    val driver = new StalledPeerDriver
                    val conn   = Connection.init[Unit]((), driver, 8, closeFlushGrace = 1.second, clock = clock)
                    conn.start()
                    discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](4)(1))))
                    conn.close()
                    for
                        _      <- tc.advance(600.millis)
                        _      <- Sync.defer(driver.peerReads())
                        _      <- tc.advance(600.millis)
                        _      <- Sync.defer(driver.peerReads())
                        _      <- tc.advance(600.millis)
                        midway <- Sync.defer(driver.closeHandleCalls.get())
                        _      <- Sync.defer(driver.peerReads())
                    yield
                        assert(midway == 0, s"a window with progress must not release the fd; closeHandle=$midway")
                        assert(driver.written.get() == 4, s"every byte must be written; writes=${driver.written.get()}")
                        assert(
                            driver.closeHandleCalls.get() == 1,
                            s"the fd must close once the flush completes; closeHandle=${driver.closeHandleCalls.get()}"
                        )
                    end for
                }
            }
        }

        "an infinite grace keeps waiting for the peer" in {
            Clock.withTimeControl { tc =>
                Clock.get.map { clock =>
                    val driver = new StalledPeerDriver
                    val conn   = Connection.init[Unit]((), driver, 8, closeFlushGrace = Duration.Infinity, clock = clock)
                    conn.start()
                    discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](8)(1))))
                    discard(conn.outbound.offer(Span.fromUnsafe(Array.fill[Byte](8)(2))))
                    conn.close()
                    tc.advance(1.hour).map { _ =>
                        assert(
                            driver.closeHandleCalls.get() == 0,
                            s"an infinite grace must hold the fd for the peer; closeHandle=${driver.closeHandleCalls.get()}"
                        )
                    }
                }
            }
        }
    }

end ConnectionOutboundFlushOnCloseTest
