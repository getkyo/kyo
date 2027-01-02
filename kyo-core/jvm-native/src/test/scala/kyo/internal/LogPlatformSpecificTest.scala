package kyo.internal

import kyo.*

class LogPlatformSpecificTest extends kyo.test.Test[Any]:

    private def makeSink(ref: AtomicRef.Unsafe[List[String]], prefix: String)(using AllowUnsafe): Log.Unsafe =
        new Log.Unsafe:
            val level: Log.Level                = Log.Level.trace
            val name: String                    = s"test-$prefix"
            def withName(n: String): Log.Unsafe = makeSink(ref, n)
            private def append(m: String): Unit =
                val entry = prefix + ":" + m
                discard(ref.getAndUpdate(prev => entry :: prev))
            def trace(msg: => String)(using Frame, AllowUnsafe): Unit                  = append(msg)
            def trace(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = append(msg)
            def debug(msg: => String)(using Frame, AllowUnsafe): Unit                  = append(msg)
            def debug(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = append(msg)
            def info(msg: => String)(using Frame, AllowUnsafe): Unit                   = append(msg)
            def info(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = append(msg)
            def warn(msg: => String)(using Frame, AllowUnsafe): Unit                   = append(msg)
            def warn(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = append(msg)
            def error(msg: => String)(using Frame, AllowUnsafe): Unit                  = append(msg)
            def error(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = append(msg)

    // Builds a synthetic Event carrying the given sink, level, and message. The sink is the
    // unit under observation; level/timestamp are irrelevant to the drain dispatch path.
    private def event(sink: Log.Unsafe, level: Log.Level, msg: String)(using AllowUnsafe): Log.Event =
        Log.Event(level, sink, msg, Absent, Frame.internal, Instant.Min)

    // Builds a daemon over a fresh channel of the given capacity WITHOUT starting its drain,
    // via the real internal API. Tests fill the channel and register flush waiters before the
    // drain runs, so the channel-full / fence-dropped ordering is deterministic, independent of
    // the process-global daemon and its resolve-once capacity flag.
    private def newDaemon(cap: Int)(using AllowUnsafe): LogDaemon.Daemon =
        val channel = Channel.Unsafe.init[Log.Event](Math.max(1, cap), Access.MultiProducerSingleConsumer)
        val waiters = Queue.Unbounded.Unsafe.init[Promise.Unsafe[Unit, Any]](Access.MultiProducerMultiConsumer)
        new LogDaemon.Daemon(channel, waiters, Log.Overflow.SyncFallback)
    end newDaemon

    // Starts the real drain fiber over the daemon's channel and waiters.
    private def startDrain(daemon: LogDaemon.Daemon)(using AllowUnsafe, Frame): Unit =
        discard(Fiber.Unsafe.init(LogDaemon.runDrain(daemon.channel, daemon.flushWaiters)))

    // Registers a flush waiter on a test daemon and awaits it, bounded by a timeout so a
    // stranded waiter surfaces as a Timeout failure (an assertion the test can observe) rather
    // than an infinite hang that stalls the whole suite. The fence is offered exactly as the
    // production flushDaemon does (best-effort wake of an idle drain); the caller decides
    // whether the channel is full when it fires.
    private def registerAndAwait(daemon: LogDaemon.Daemon)(using AllowUnsafe): Result[Timeout, Unit] < Async =
        val p = Promise.Unsafe.init[Unit, Any]()
        daemon.flushWaiters.add(p)
        discard(daemon.channel.offer(LogShared.fence))
        p.safe.get.handle(Async.timeout(5.seconds), Abort.run[Timeout])
    end registerAndAwait

    "a throwing sink does not kill the drain; later events still dispatch and flush completes" in {
        import AllowUnsafe.embrace.danger
        // A sink that throws while dispatching, including a fatal (NonFatal-false) throwable,
        // must not end the single drain fiber: the drain contains the throw, reports it off the
        // Log path, and keeps draining. Events and the flush waiter are enqueued before the drain
        // starts, so the throwing event is dispatched first and the ordering is deterministic.
        val captured = AtomicRef.Unsafe.init(List.empty[String])
        val throwOn  = "boom"
        val sink     = new Log.Unsafe:
            val level: Log.Level                                        = Log.Level.trace
            val name: String                                            = "throwing-sink"
            def withName(n: String): Log.Unsafe                         = this
            private def record(msg: => String)(using AllowUnsafe): Unit =
                val m = msg
                // A fatal throwable (NonFatal returns false), which the drain must still contain.
                if m == throwOn then throw new LinkageError("sink exploded")
                else discard(captured.getAndUpdate(m :: _))
            end record
            def trace(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def trace(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
            def debug(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def debug(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
            def info(msg: => String)(using Frame, AllowUnsafe): Unit                   = record(msg)
            def info(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = record(msg)
            def warn(msg: => String)(using Frame, AllowUnsafe): Unit                   = record(msg)
            def warn(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = record(msg)
            def error(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def error(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
        end sink
        val daemon = newDaemon(8)
        // Interleave TWO throwing events among the good ones: the drain must survive every throw
        // and still dispatch every non-throwing event that follows.
        discard(daemon.channel.offer(event(sink, Log.Level.info, throwOn)))
        discard(daemon.channel.offer(event(sink, Log.Level.info, "after-1")))
        discard(daemon.channel.offer(event(sink, Log.Level.info, throwOn)))
        discard(daemon.channel.offer(event(sink, Log.Level.info, "after-2")))
        startDrain(daemon)
        registerAndAwait(daemon).map { flushed =>
            assert(flushed.isSuccess, s"flush must complete; the drain must survive a throwing sink: $flushed")
            val msgs = captured.get()
            assert(msgs.contains("after-1"), s"event after a throwing sink must still dispatch: $msgs")
            assert(msgs.contains("after-2"), s"event after a second throwing sink must still dispatch: $msgs")
            assert(!msgs.contains(throwOn), s"the throwing event must not be recorded: $msgs")
        }
    }

    "flush awaits dispatch of every enqueued event, not just the first" in {
        import AllowUnsafe.embrace.danger
        // Regression: when the drain pulled the whole channel into one chunk, channel.empty() read
        // true after the first dispatch, so a flush waiter completed while later events of the same
        // batch were still undispatched. Draining one event at a time keeps flush awaiting all of
        // them. The events, the waiter, and the fence are all enqueued before the drain starts, so
        // the whole batch reaches the drain together (the condition that surfaced the defect).
        val captured = AtomicRef.Unsafe.init(List.empty[String])
        val sink     = makeSink(captured, "batch")
        val daemon   = newDaemon(16)
        val n        = 8
        (0 until n).foreach(i => discard(daemon.channel.offer(event(sink, Log.Level.info, s"e$i"))))
        val p = Promise.Unsafe.init[Unit, Any]()
        daemon.flushWaiters.add(p)
        discard(daemon.channel.offer(LogShared.fence))
        startDrain(daemon)
        p.safe.get.handle(Async.timeout(5.seconds), Abort.run[Timeout]).map { flushed =>
            assert(flushed.isSuccess, s"flush must complete: $flushed")
            assert(
                captured.get().length == n,
                s"flush must await all $n events dispatched, got ${captured.get().length}: ${captured.get()}"
            )
        }
    }

    "Log.flush completes when the fence is dropped on a full channel" in {
        import AllowUnsafe.embrace.danger
        // flush registers a waiter then offers a fence sentinel on the bounded channel; on a full
        // channel that offer is dropped. flush must still complete, because the drain completes
        // waiters when it observes the channel empty rather than relying on the fence. The channel
        // is filled and the fence dropped before the drain starts, so the dropped-fence-on-full
        // ordering is deterministic.
        val captured = AtomicRef.Unsafe.init(List.empty[String])
        val sink     = makeSink(captured, "fullbuffer")
        // Capacity-1 daemon, drain not yet started. The first offer fills the single slot.
        val daemon = newDaemon(1)
        assert(daemon.channel.offer(event(sink, Log.Level.info, "filler")).contains(true), "first offer must fill the channel")
        assert(daemon.channel.full().contains(true), "capacity-1 channel must be full after one offer")
        // Register the waiter and offer the fence while the channel is FULL: the fence is dropped.
        val p = Promise.Unsafe.init[Unit, Any]()
        daemon.flushWaiters.add(p)
        assert(daemon.channel.offer(LogShared.fence).contains(false), "fence must be dropped on the full channel")
        // Now start the drain. It must reach empty and complete the stranded waiter.
        startDrain(daemon)
        p.safe.get.handle(Async.timeout(5.seconds), Abort.run[Timeout]).map { flushed =>
            assert(flushed.isSuccess, s"flush must complete even when the fence is dropped on a full channel: $flushed")
            assert(captured.get().exists(_.contains("filler")), s"the buffered event must still be dispatched: ${captured.get()}")
        }
    }

    "a sink whose toString throws does not kill the drain; later events still dispatch and flush completes" in {
        import AllowUnsafe.embrace.danger
        // The off-Log drain-failure reporter must stay total: when the failing Throwable's toString
        // itself throws, reporting must not propagate that throw and end the drain. A broken stderr
        // is not deterministically testable, but the same containment covers it.
        val captured = AtomicRef.Unsafe.init(List.empty[String])
        // A Throwable subclass whose toString itself throws, so reportDrainFailure is the failure site.
        val throwingToString = new RuntimeException("sink exploded"):
            override def toString: String = throw new RuntimeException("toString itself threw")
        val sink = new Log.Unsafe:
            val level: Log.Level                                        = Log.Level.trace
            val name: String                                            = "throwing-tostring-sink"
            def withName(n: String): Log.Unsafe                         = this
            private def record(msg: => String)(using AllowUnsafe): Unit =
                val m = msg
                if m == "boom-tostring" then throw throwingToString
                else discard(captured.getAndUpdate(m :: _))
            end record
            def trace(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def trace(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
            def debug(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def debug(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
            def info(msg: => String)(using Frame, AllowUnsafe): Unit                   = record(msg)
            def info(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = record(msg)
            def warn(msg: => String)(using Frame, AllowUnsafe): Unit                   = record(msg)
            def warn(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit  = record(msg)
            def error(msg: => String)(using Frame, AllowUnsafe): Unit                  = record(msg)
            def error(msg: => String, t: => Throwable)(using Frame, AllowUnsafe): Unit = record(msg)
        end sink
        val daemon = newDaemon(8)
        // Enqueue events before the drain starts for deterministic ordering.
        discard(daemon.channel.offer(event(sink, Log.Level.info, "boom-tostring")))
        discard(daemon.channel.offer(event(sink, Log.Level.info, "after-tostring")))
        startDrain(daemon)
        registerAndAwait(daemon).map { flushed =>
            assert(flushed.isSuccess, s"flush must complete; drain must survive a sink whose toString throws: $flushed")
            val msgs = captured.get()
            assert(msgs.contains("after-tostring"), s"event after the throwing-toString sink must still dispatch: $msgs")
            assert(!msgs.contains("boom-tostring"), s"the throwing event must not be recorded: $msgs")
        }
    }

end LogPlatformSpecificTest
