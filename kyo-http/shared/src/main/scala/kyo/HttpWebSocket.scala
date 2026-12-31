package kyo

import kyo.*
import kyo.internal.websocket.WebSocketCodec

/** A bidirectional WebSocket connection handle, usable from both the client and server side.
  *
  * Follows [[kyo.Channel]] vocabulary — `put`/`take`/`offer`/`poll`/`stream` — so users already familiar with kyo's Channel API can work
  * with WebSockets immediately. Internally backed by two channels: one for inbound messages (received from the remote peer) and one for
  * outbound messages (sent to the remote peer).
  *
  * Backpressure is built in on both directions: when the outbound channel is full, `put` suspends until space is available. When the
  * inbound channel is full, the backend pauses reading from the network, propagating backpressure to the sender.
  *
  * The connection closes when either side calls `close`, when the handler function returns, or when the underlying transport detects an
  * EOF. After closing, further `put` and `take` calls fail with `Abort[Closed]`. The close code and reason sent by the remote peer are
  * available via `closeReason`.
  *
  * Protocol-level frames (ping, pong, close) are handled internally by the backend and are not exposed through this API. Use
  * `HttpWebSocket.Config.autoPingInterval` to enable keep-alive pings automatically.
  *
  * @see
  *   [[kyo.HttpWebSocket.connect]] Local testing without a network roundtrip
  * @see
  *   [[kyo.HttpHandler.webSocket]] Server-side WebSocket endpoint definition
  * @see
  *   [[kyo.HttpClient.webSocket]] Client-side WebSocket connection
  * @see
  *   [[kyo.HttpWebSocket.Config]] Buffer sizes, frame limits, and ping interval
  */
final class HttpWebSocket private[kyo] (
    private[kyo] val inbound: Channel[HttpWebSocket.Payload],
    private[kyo] val outbound: Channel[HttpWebSocket.Payload],
    private[kyo] val closeReasonRef: AtomicRef[Maybe[(Int, String)]],
    private[kyo] val peerClosedPromise: Fiber.Promise[Unit, Any],
    private[kyo] val closeFn: (Int, String) => Unit < Async
):

    /** Sends a frame to the remote peer. Suspends if the outbound buffer is full. */
    def put(frame: HttpWebSocket.Payload)(using Frame): Unit < (Async & Abort[Closed]) =
        outbound.put(frame)

    /** Receives one complete message, reassembling fragments before decoding text. */
    def take()(using Frame): HttpWebSocket.Payload < (Async & Abort[Closed]) =
        inbound.take

    /** Attempts to send a frame without suspending. Returns false if the outbound buffer is full. */
    def offer(frame: HttpWebSocket.Payload)(using Frame): Boolean < (Abort[Closed] & Sync) =
        outbound.offer(frame)

    /** Attempts to receive a complete message without suspending. Returns Absent if none is available. */
    def poll()(using Frame): Maybe[HttpWebSocket.Payload] < (Abort[Closed] & Sync) =
        inbound.poll

    /** Returns a stream of all inbound messages. Terminates when the connection closes. */
    def stream(using Tag[Emit[Chunk[HttpWebSocket.Payload]]], Frame): Stream[HttpWebSocket.Payload, Async] =
        inbound.streamUntilClosed()

    /** Initiates a close handshake with the given code and reason. */
    def close(code: Int = 1000, reason: String = "")(using Frame): Unit < Async =
        closeFn(code, reason)

    /** Returns the close code and reason if the connection has been closed. */
    def closeReason(using Frame): Maybe[(Int, String)] < Sync =
        closeReasonRef.get

    /** Completes when the remote peer closes the WebSocket (graceful close frame or transport EOF).
      *
      * Interrupting one wait leaves other and future waits intact.
      * The peer's close closes the outbound channel at once, and a later `put` fails with `Closed`. After a Close frame the frames already
      * put are sent, then the Close frame that answers it (RFC 6455 section 5.5.1); after a transport EOF nothing more is sent.
      * Applications that compose long-lived fibers waiting on something other than this WebSocket (e.g. via `Async.race`) should include
      * `onPeerClose` in the race to terminate promptly when the peer goes away:
      *
      * {{{
      * Async.race(sender, receiver, ws.onPeerClose).unit
      * }}}
      *
      * For graceful peer-initiated close, [[closeReason]] returns the code and reason after this
      * completes. For abnormal close (transport EOF without a close frame), [[closeReason]] returns
      * `Absent`.
      */
    def onPeerClose(using Frame): Unit < Async = peerClosedPromise.get.unit

end HttpWebSocket

object HttpWebSocket:

    // Unsafe: every waiter shares the same promise. Losing a race cancels only that waiter.
    private[kyo] def initPeerClosed(using Frame): Fiber.Promise[Unit, Any] < Sync =
        Sync.Unsafe.defer(Fiber.Promise.Unsafe.initUninterruptible[Unit, Any]().safe)

    /** A HttpWebSocket message frame — either text (UTF-8) or binary.
      *
      * Protocol-level frames (ping, pong, close) are handled internally by backends and are not exposed to user code.
      */
    enum Payload derives CanEqual:
        case Text(data: String)
        case Binary(data: Span[Byte])

    /** Configuration for a HttpWebSocket endpoint or connection.
      *
      * @param bufferSize
      *   Channel capacity for inbound and outbound message queues. Controls backpressure — when a channel is full, the sender suspends.
      * @param maxFrameSize
      *   Maximum size of a single HttpWebSocket data frame, and of a message reassembled from fragments, narrowed where it is used as kyo-core's
      *   stream reads narrow their buffers: zero becomes one byte and a size beyond `Int.MaxValue` becomes `Int.MaxValue`, the most one
      *   frame payload can hold. A frame or message exceeding this limit closes the connection with code 1009. Default is 16 MiB,
      *   which comfortably handles realistic single-frame payloads (Chrome CDP screenshots up to ~4K, large RPC responses, base64-encoded
      *   binary uploads) while still capping pathological remotes. Lower it for memory-sensitive deployments; raise it for clients that need
      *   to receive larger frames in one go.
      * @param autoPingInterval
      *   If set to a positive, finite interval, the backend sends a ping frame at this interval to keep the connection alive through
      *   proxies.
      * @param closeTimeout
      *   Maximum time to wait for a clean close handshake before forcibly closing the connection: the queued frames and the Close frame
      *   being written, then the peer's Close.
      * @param subprotocols
      *   HttpWebSocket subprotocols to advertise during the handshake (e.g. "graphql-transport-ws").
      */
    case class Config(
        bufferSize: Int = 32,
        maxFrameSize: ByteSize = 16.mib,
        autoPingInterval: Maybe[Duration] = Absent,
        closeTimeout: Duration = 5.seconds,
        subprotocols: Seq[String] = Seq.empty
    ) derives CanEqual

    /** Connects two HttpWebSocket participants locally without any network.
      *
      * Creates cross-wired channels: what one side puts, the other side takes. Both participants run concurrently. The connection closes
      * when either participant completes or fails.
      *
      * Useful for testing HttpWebSocket handlers without starting a server.
      */
    def connect(
        p1: HttpWebSocket => Unit < (Async & Abort[Closed]),
        p2: HttpWebSocket => Unit < (Async & Abort[Closed])
    )(using Frame): Unit < (Async & Scope) =
        Channel.initWith[Payload](32) { ch1to2 =>
            Channel.initWith[Payload](32) { ch2to1 =>
                AtomicRef.initWith(Absent: Maybe[(Int, String)]) { closeRef1 =>
                    AtomicRef.initWith(Absent: Maybe[(Int, String)]) { closeRef2 =>
                        initPeerClosed.map { peerClosed1 =>
                            initPeerClosed.map { peerClosed2 =>
                                val doClose: (Int, String) => Unit < Async = (code, reason) =>
                                    closeRef1.set(Present((code, reason)))
                                        .andThen(closeRef2.set(Present((code, reason))))
                                        .andThen(WebSocketCodec.closeKeepingQueued(ch1to2))
                                        .andThen(WebSocketCodec.closeKeepingQueued(ch2to1))
                                        .andThen(peerClosed1.completeUnit.unit)
                                        .andThen(peerClosed2.completeUnit.unit)
                                val ws1 = new HttpWebSocket(ch2to1, ch1to2, closeRef1, peerClosed1, doClose)
                                val ws2 = new HttpWebSocket(ch1to2, ch2to1, closeRef2, peerClosed2, doClose)
                                Sync.ensure {
                                    ch1to2.closeDiscard.andThen(ch2to1.closeDiscard)
                                } {
                                    // Race: when either party completes, close channels to unblock the other
                                    Async.raceFirst(
                                        Abort.run[Closed](p1(ws1)).unit,
                                        Abort.run[Closed](p2(ws2)).unit
                                    ).unit
                                }
                            }
                        }
                    }
                }
            }
        }

    /** Convenience overload for reusing server handler functions that take `(HttpRequest[Any], HttpWebSocket)`. */
    def connect(
        p1: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed]),
        p2: HttpWebSocket => Unit < (Async & Abort[Closed])
    )(using Frame): Unit < (Async & Scope) =
        val dummyReq = HttpRequest(HttpMethod.GET, HttpUrl(Absent, "", 0, "/", Absent), HttpHeaders.empty, Record.empty)
        connect(ws => p1(dummyReq, ws), p2)
    end connect

end HttpWebSocket
