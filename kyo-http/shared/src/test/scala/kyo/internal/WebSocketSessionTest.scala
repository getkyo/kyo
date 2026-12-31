package kyo.internal

import kyo.*
import kyo.internal.websocket.WebSocketSession

class WebSocketSessionTest extends kyo.BaseHttpTest:

    "a client callback abort preserves the failure and drains data and Close before releasing the writer" in {
        for
            sent  <- AtomicRef.init(Chunk.empty[Int])
            reply <- Latch.init(1)
            transport = new kyo.internal.transport.TransportStream:
                def read(using Frame): Stream[Span[Byte], Async] =
                    Stream.init(reply.await.andThen(Seq(Span.fromUnsafe(Array[Byte](0x88.toByte, 0)))))
                def write(data: Span[Byte])(using Frame): Unit < Async =
                    val opcode = data(0) & 15
                    sent.updateAndGet(_.append(opcode)).andThen(if opcode == 8 then reply.release else Kyo.unit)
            result <- Abort.run[String] {
                WebSocketSession.run(transport, transport.read, HttpWebSocket.Config(), mask = true) { ws =>
                    ws.put(HttpWebSocket.Payload.Text("last")).andThen(Abort.fail("stopped"))
                }
            }
            frames <- sent.get
        yield
            assert(result.failure == Present("stopped"))
            assert(frames == Chunk(1, 8), frames.toString)
        end for
    }

    "a client take aborted by a peer Close still finishes the masked reply" in {
        for
            sent <- AtomicInt.init
            transport = new kyo.internal.transport.TransportStream:
                def read(using Frame): Stream[Span[Byte], Async]       = Stream.init(Seq(Span.fromUnsafe(Array[Byte](0x88.toByte, 0))))
                def write(data: Span[Byte])(using Frame): Unit < Async = sent.set((data(0) & 255) << 8 | (data(1) & 255))
            result <- Abort.run[Closed](WebSocketSession.run(transport, transport.read, HttpWebSocket.Config(), mask = true)(_.take()))
            frame  <- sent.get
        yield
            assert(result.isFailure)
            assert(frame == 0x8880)
        end for
    }

    "transport EOF discards queued messages while a write is in flight" in {
        for
            sent    <- AtomicInt.init
            started <- Latch.init(1)
            eof     <- Latch.init(1)
            resume  <- Latch.init(1)
            transport = new kyo.internal.transport.TransportStream:
                def read(using Frame): Stream[Span[Byte], Async]       = Stream(eof.await)
                def write(data: Span[Byte])(using Frame): Unit < Async =
                    started.release.andThen(resume.await).andThen(sent.incrementAndGet.unit)
            _ <- WebSocketSession.run(transport, transport.read, HttpWebSocket.Config(), mask = true) { ws =>
                ws.put(HttpWebSocket.Payload.Text("writing")).andThen(started.await)
                    .andThen(ws.put(HttpWebSocket.Payload.Text("queued"))).andThen(eof.release)
                    .andThen(ws.onPeerClose).andThen(resume.release)
            }
            count <- sent.get
        yield assert(count == 1)
    }

    "interrupting either loop is quiet while reader and writer defects still warn" in {
        def runReader(error: Throwable)(using Frame) =
            val transport = new kyo.internal.transport.TransportStream:
                def read(using Frame): Stream[Span[Byte], Async]       = Stream.init(Abort.panic(error): Seq[Span[Byte]] < Async)
                def write(data: Span[Byte])(using Frame): Unit < Async = Kyo.unit
            WebSocketSession.run(transport, transport.read, HttpWebSocket.Config(), mask = true)(_.onPeerClose)
        end runReader

        def runWriter(error: Throwable)(using Frame) =
            Latch.init(1).map { reply =>
                val transport = new kyo.internal.transport.TransportStream:
                    def read(using Frame): Stream[Span[Byte], Async] =
                        Stream.init(reply.await.andThen(Seq(Span.fromUnsafe(Array[Byte](0x88.toByte, 0)))))
                    def write(data: Span[Byte])(using Frame): Unit < Async =
                        if (data(0) & 15) == 8 then reply.release else Abort.panic(error)
                WebSocketSession.run(
                    transport,
                    transport.read,
                    HttpWebSocket.Config(),
                    mask = true
                )(_.put(HttpWebSocket.Payload.Text("last")))
            }
        end runWriter

        val writerDefect = new IllegalStateException("writer defect")
        val defect       = new IllegalStateException("reader defect")
        for
            events <- AtomicRef.init(Chunk.empty[Log.Event])
            sink = new Log.Unsafe.ConsoleLogger("reader", Log.Level.warn):
                // Unsafe: the log dispatcher can call this sink on a separate fiber.
                override def emit(event: Log.Event)(using AllowUnsafe): Unit =
                    discard(events.unsafe.getAndUpdate(_.append(event)))
            _ <- Log.let(Log(sink)) {
                runReader(Interrupted(Frame.internal, "session closed")).andThen(runReader(defect))
                    .andThen(runWriter(Interrupted(Frame.internal, "session closed"))).andThen(runWriter(writerDefect))
            }
            // The session waits for the reader, while the log daemon dispatches independently.
            _        <- Log.flush
            warnings <- events.get
        yield
            assert(warnings.map(_.message) == Chunk("HttpWebSocket reader panicked", "HttpWebSocket writer panicked"), warnings.toString)
            assert(warnings.head.throwable.contains(defect))
            assert(warnings.last.throwable.contains(writerDefect))
        end for
    }

    "closeOnReturn" - {

        "closes with 1000 when no close was decided and the reader still runs" in {
            AtomicRef.init(Absent: Maybe[(Int, String)]).map { ref =>
                WebSocketSession.closeOnReturn(ref, false).andThen(ref.get).map { reason =>
                    assert(reason == Present((1000, "")))
                }
            }
        }

        "decides nothing once the reader has ended" in {
            AtomicRef.init(Absent: Maybe[(Int, String)]).map { ref =>
                WebSocketSession.closeOnReturn(ref, true).andThen(ref.get).map { reason =>
                    assert(reason == Absent)
                }
            }
        }

        "keeps a reason already decided" in {
            AtomicRef.init(Present((4001, "bye")): Maybe[(Int, String)]).map { ref =>
                WebSocketSession.closeOnReturn(ref, false).andThen(ref.get).map { reason =>
                    assert(reason == Present((4001, "bye")))
                }
            }
        }

        // The reader records a peer's Close concurrently with the handler's return; the probe of the reader's state is where that
        // interleaving is pinned, after the decision has begun and before it is written.
        "keeps a peer's Close recorded while the decision is being made" in {
            AtomicRef.init(Absent: Maybe[(Int, String)]).map { ref =>
                val peerCloseLandsNow = ref.set(Present((4001, "bye"))).andThen(false)
                WebSocketSession.closeOnReturn(ref, peerCloseLandsNow).andThen(ref.get).map { reason =>
                    assert(reason == Present((4001, "bye")), s"the close reason after a peer's Close 4001 landed mid-decision: $reason")
                }
            }
        }
    }

end WebSocketSessionTest
