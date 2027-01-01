package kyo

import kyo.*

/** An executable endpoint that pairs an [[kyo.HttpRoute]] with a request handler function.
  *
  * `HttpHandler` is what the server dispatches to when an incoming request matches the route's method and path. It wraps the route's filter
  * chain so route-level filters are applied automatically on every request. Server-wide auto filters contributed via
  * [[kyo.HttpFilter.Factory]] are applied by [[kyo.HttpServer]] according to [[kyo.HttpServerConfig]]. The handler function receives a typed
  * `HttpRequest[In]` with all declared fields accessible via `req.fields`.
  *
  * For common use cases, use the convenience methods on the companion object (`getJson`, `postText`, `getSseJson`, etc.). These create both
  * a route and a handler in one call and automatically wrap the return value in `HttpResponse.ok`. For full control over response status,
  * headers, and cookies, use `HttpRoute.handler` or `HttpHandler.init(route)(handler)` directly.
  *
  * Route `E` errors that are mapped via `.error[E](status)` are caught and converted to the corresponding HTTP status before sending the
  * response. Unmapped `Abort` failures propagate as `HttpHandlerException` with a 500 status.
  *
  * @tparam In
  *   the request field record type, composed from path captures, query params, headers, cookies, and body declared on the route
  * @tparam Out
  *   the response field record type, describing the body, headers, and cookies the handler returns
  * @tparam E
  *   domain error types that are mapped to HTTP status codes by the route's `.error[E](status)` declarations
  *
  * @see
  *   [[kyo.HttpRoute.handler]] Primary way to build a handler from an existing route
  * @see
  *   [[kyo.HttpServer]] Registers handlers and binds them to a port
  * @see
  *   [[kyo.HttpResponse.Halt]] Short-circuit mechanism for early response exits
  * @see
  *   [[kyo.HttpFilter.Factory]] SPI for contributing server-wide auto filters
  */
sealed abstract class HttpHandler[In, Out, +E](val route: HttpRoute[In, Out, E]):

    def apply(request: HttpRequest[In])(using Frame): HttpResponse[Out] < (Async & Abort[E | HttpResponse.Halt])

    // These methods close over concrete In/Out/E types so the server dispatch
    // can handle the existential HttpHandler[?, ?, ?] from the router without casting.

    /** Decode a buffered request from raw wire data and invoke the handler. No casts needed — this method has access to the concrete types
      * In, Out, E through `this`. Used by the server dispatch to serve requests without type erasure issues.
      */
    final private[kyo] def serveBuffered(
        pathFields: DictBuilder[String, Any],
        queryParam: Maybe[HttpUrl],
        headers: HttpHeaders,
        body: Span[Byte],
        path: String,
        method: HttpMethod
    )(using Frame): Result[HttpException, HttpResponse[Out] < (Async & Abort[E | HttpResponse.Halt])] =
        internal.server.RouteUtil.decodeBufferedRequest(route, pathFields, queryParam, headers, body, path, Present(method))
            .map(request => this(request))

    /** Decode a streaming request from raw wire data and invoke the handler. */
    final private[kyo] def serveStreaming(
        pathFields: DictBuilder[String, Any],
        queryParam: Maybe[HttpUrl],
        headers: HttpHeaders,
        body: Stream[Span[Byte], Async & Abort[HttpException]],
        maxPartSize: Int,
        path: String,
        method: HttpMethod
    )(using Frame): Result[HttpException, HttpResponse[Out] < (Async & Abort[E | HttpResponse.Halt])] =
        internal.server.RouteUtil.decodeStreamingRequest(route, pathFields, queryParam, headers, body, maxPartSize, path, Present(method))
            .map(request => this(request))

    /** Encode a successful response to wire format using RouteUtil callbacks, failing with [[HttpCookieException]] on a cookie field the
      * RFC 6265 grammar refuses.
      */
    final private[kyo] def encodeResponse[A, S](response: HttpResponse[Out])(
        onEmpty: (HttpStatus, HttpHeaders) => A < S,
        onBuffered: (HttpStatus, HttpHeaders, Span[Byte]) => A < S,
        onStreaming: (HttpStatus, HttpHeaders, Stream[Span[Byte], Async & Abort[HttpException]]) => A < S
    )(using Frame): A < (S & Sync & Abort[HttpCookieException]) =
        internal.server.RouteUtil.encodeResponse(route, response)(onEmpty, onBuffered, onStreaming)

    /** Try to encode a typed error via the route's error mappings. */
    final private[kyo] def encodeError(error: Any)(using Frame): Maybe[(HttpStatus, HttpHeaders, Span[Byte])] =
        internal.server.RouteUtil.encodeError(route, error)

end HttpHandler

/** A HttpWebSocket endpoint handler. Extends HttpHandler so it can be registered with HttpServer.init alongside normal HTTP handlers. The
  * backend detects this type and performs a HttpWebSocket upgrade instead of normal request-response dispatch.
  */
final private[kyo] class WebSocketHttpHandler(
    route: HttpRoute[Any, Any, Nothing],
    private[kyo] val wsHandler: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed]),
    private[kyo] val wsConfig: HttpWebSocket.Config,
    accept: HttpRequest[Any] => Unit < (Async & Abort[HttpResponse.Halt]),
    filter: HttpFilter.Passthrough[Nothing] = HttpFilter.noop
) extends HttpHandler[Any, Any, Nothing](route):
    def filtered(outer: HttpFilter.Passthrough[Nothing]): WebSocketHttpHandler =
        new WebSocketHttpHandler(route, wsHandler, wsConfig, accept, outer.andThen(filter))

    // Carry the request passed to next through the response filters. A filter can still halt after next returns,
    // so the dispatch must wait for the entire chain before committing the upgrade.
    def handshake(request: HttpRequest[Any])(using
        Frame
    ): HttpResponse["upgradeRequest" ~ HttpRequest[Any]] < (Async & Abort[HttpResponse.Halt]) =
        filter(
            request,
            req =>
                // Filters can wrap a refusal, but a malformed handshake must not consume an application's one-time ticket.
                if !internal.websocket.WebSocketCodec.validKey(req.headers) then HttpResponse.halt(HttpResponse.badRequest)
                else accept(req).andThen(HttpResponse(HttpStatus.SwitchingProtocols).addField("upgradeRequest", req))
        )

    def apply(request: HttpRequest[Any])(using Frame) =
        handshake(request).map(res => HttpResponse(res.status, res.headers, Record.empty))
end WebSocketHttpHandler

object HttpHandler:

    def init[In, Out, E](
        route: HttpRoute[In, Out, E]
    )(
        handler: HttpRequest[In] => HttpResponse[Out] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[In, Out, E] =
        val f = route.filter
            .asInstanceOf[HttpFilter[Any, Any, Any, Any, E]]
        new HttpHandler[In, Out, E](route):
            def apply(request: HttpRequest[In])(using Frame) =
                f(request, handler)
    end init

    private[kyo] def withFilter[In, Out, E](
        handler: HttpHandler[In, Out, E],
        filter: HttpFilter.Passthrough[Nothing]
    ): HttpHandler[In, Out, E] =
        if filter eq HttpFilter.noop then handler
        else
            handler match
                case ws: WebSocketHttpHandler => ws.filtered(filter)
                case h                        =>
                    new HttpHandler[In, Out, E](h.route):
                        def apply(request: HttpRequest[In])(using Frame) =
                            filter(request, h.apply)
                    end new
    end withFilter

    private[kyo] def wrapHeaders[In, Out, E](
        handler: HttpHandler[In, Out, E],
        addHeaders: Seq[(String, String)]
    ): HttpHandler[In, Out, E] =
        withFilter(
            handler,
            new HttpFilter.Passthrough[Nothing]:
                private def applyHeaders[F](response: HttpResponse[F]): HttpResponse[F] =
                    addHeaders.foldLeft(response)((r, kv) => r.addHeader(kv._1, kv._2))

                def apply[I, O, E2, S](
                    request: HttpRequest[I],
                    next: HttpRequest[I] => HttpResponse[O] < (S & Async & Abort[E2 | HttpResponse.Halt])
                )(using Frame): HttpResponse[O] < (S & Async & Abort[E2 | HttpResponse.Halt]) =
                    Abort.recover[HttpResponse.Halt](halt => HttpResponse.halt(applyHeaders(halt.response)))(
                        next(request).map(applyHeaders)
                    )
        )
    end wrapHeaders

    // ==================== Convenience helpers ====================

    def health()(using Frame): HttpHandler[Any, "body" ~ String, Nothing] =
        health("health")

    def health(path: String)(using Frame): HttpHandler[Any, "body" ~ String, Nothing] =
        val route    = HttpRoute.getRaw(path).response(_.bodyText)
        val response = HttpResponse.ok("healthy")
        route.handler(_ => response)
    end health

    def const(method: HttpMethod, path: String, status: HttpStatus)(using Frame): HttpHandler[Any, Any, Nothing] =
        val response = HttpResponse(status)
        const(method, path, response)

    def const(method: HttpMethod, path: String, response: HttpResponse[Any])(using Frame): HttpHandler[Any, Any, Nothing] =
        HttpRoute(method, HttpRoute.RequestDef(path)).handler(_ => response)

    // ==================== Raw methods ====================

    def getRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.getRaw(path))(f)

    def postRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.postRaw(path))(f)

    def putRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.putRaw(path))(f)

    def patchRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.patchRaw(path))(f)

    def deleteRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.deleteRaw(path))(f)

    def headRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.headRaw(path))(f)

    def optionsRaw[E](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => HttpResponse[Any] < (Async & Abort[E | HttpResponse.Halt])
    ): HttpHandler[Any, Any, E] =
        init(HttpRoute.optionsRaw(path))(f)

    // ==================== JSON methods ====================

    def getJson[A: Schema](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => A < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ A, Nothing] =
        HttpRoute.getJson[A](path).handler(req => f(req).map(HttpResponse.ok(_)))

    def postJson[A: Schema](path: String)(using
        Frame
    )[B: Schema](
        f: (HttpRequest["body" ~ A], A) => B < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ A, "body" ~ B, Nothing] =
        HttpRoute.postJson[B, A](path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def putJson[A: Schema](path: String)(using
        Frame
    )[B: Schema](
        f: (HttpRequest["body" ~ A], A) => B < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ A, "body" ~ B, Nothing] =
        HttpRoute.putJson[B, A](path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def patchJson[A: Schema](path: String)(using
        Frame
    )[B: Schema](
        f: (HttpRequest["body" ~ A], A) => B < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ A, "body" ~ B, Nothing] =
        HttpRoute.patchJson[B, A](path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def deleteJson[A: Schema](path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => A < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ A, Nothing] =
        HttpRoute.deleteJson[A](path).handler(req => f(req).map(HttpResponse.ok(_)))

    // ==================== Text methods ====================

    def getText(path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => String < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ String, Nothing] =
        HttpRoute.getText(path).handler(req => f(req).map(HttpResponse.ok(_)))

    def postText(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ String], String) => String < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ String, "body" ~ String, Nothing] =
        HttpRoute.postText(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def putText(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ String], String) => String < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ String, "body" ~ String, Nothing] =
        HttpRoute.putText(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def patchText(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ String], String) => String < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ String, "body" ~ String, Nothing] =
        HttpRoute.patchText(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def deleteText(path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => String < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ String, Nothing] =
        HttpRoute.deleteText(path).handler(req => f(req).map(HttpResponse.ok(_)))

    // ==================== Binary methods ====================

    def getBinary(path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => Span[Byte] < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ Span[Byte], Nothing] =
        HttpRoute.getBinary(path).handler(req => f(req).map(HttpResponse.ok(_)))

    def postBinary(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ Span[Byte]], Span[Byte]) => Span[Byte] < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ Span[Byte], "body" ~ Span[Byte], Nothing] =
        HttpRoute.postBinary(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def putBinary(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ Span[Byte]], Span[Byte]) => Span[Byte] < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ Span[Byte], "body" ~ Span[Byte], Nothing] =
        HttpRoute.putBinary(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def patchBinary(path: String)(using
        Frame
    )(
        f: (HttpRequest["body" ~ Span[Byte]], Span[Byte]) => Span[Byte] < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler["body" ~ Span[Byte], "body" ~ Span[Byte], Nothing] =
        HttpRoute.patchBinary(path).handler(req => f(req, req.fields.body).map(HttpResponse.ok(_)))

    def deleteBinary(path: String)(using
        Frame
    )(
        f: HttpRequest[Any] => Span[Byte] < (Async & Abort[HttpResponse.Halt])
    ): HttpHandler[Any, "body" ~ Span[Byte], Nothing] =
        HttpRoute.deleteBinary(path).handler(req => f(req).map(HttpResponse.ok(_)))

    // ==================== Streaming methods ====================

    def getSseJson[V: Schema: Tag](path: String)(using
        Frame,
        Tag[Emit[Chunk[HttpSseEvent[V]]]]
    )(
        f: HttpRequest[Any] => Stream[HttpSseEvent[V], Async & Abort[HttpException]] < Async
    ): HttpHandler[Any, "body" ~ Stream[HttpSseEvent[V], Async & Abort[HttpException]], Nothing] =
        val route = HttpRoute.getRaw(path).response(_.bodySseJson[V])
        route.handler(req => f(req).map(stream => HttpResponse.ok.addField("body", stream)))
    end getSseJson

    def getSseText(path: String)(using
        Frame,
        Tag[Emit[Chunk[HttpSseEvent[String]]]]
    )(
        f: HttpRequest[Any] => Stream[HttpSseEvent[String], Async & Abort[HttpException]] < Async
    ): HttpHandler[Any, "body" ~ Stream[HttpSseEvent[String], Async & Abort[HttpException]], Nothing] =
        val route = HttpRoute.getRaw(path).response(_.bodySseText)
        route.handler(req => f(req).map(stream => HttpResponse.ok.addField("body", stream)))
    end getSseText

    def getNdJson[V: Schema: Tag](path: String)(using
        Frame,
        Tag[Emit[Chunk[V]]]
    )(
        f: HttpRequest[Any] => Stream[V, Async & Abort[HttpException]] < Async
    ): HttpHandler[Any, "body" ~ Stream[V, Async & Abort[HttpException]], Nothing] =
        val route = HttpRoute.getRaw(path).response(_.bodyNdjson[V])
        route.handler(req => f(req).map(stream => HttpResponse.ok.addField("body", stream)))
    end getNdJson

    // ==================== HttpWebSocket methods ====================

    /** Creates a WebSocket endpoint. The session starts after the server sends 101 and closes when `f` returns. */
    def webSocket(path: String)(
        f: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed])
    )(using Frame): HttpHandler[Any, Any, Nothing] =
        webSocket(path, HttpWebSocket.Config())(f)

    /** Creates a WebSocket endpoint with custom configuration. */
    def webSocket(path: String, config: HttpWebSocket.Config)(
        f: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed])
    )(using Frame): HttpHandler[Any, Any, Nothing] =
        webSocket(path, config, _ => Kyo.unit)(f)

    /** Checks the request before upgrading. Call `HttpResponse.halt(response)` in `accept` to refuse the handshake without running `f`. */
    def webSocket(path: String, accept: HttpRequest[Any] => Unit < (Async & Abort[HttpResponse.Halt]))(
        f: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed])
    )(using Frame): HttpHandler[Any, Any, Nothing] =
        webSocket(path, HttpWebSocket.Config(), accept)(f)

    /** Runs `accept` inside the server filters before sending 101. A halt sends the HTTP response and skips the session.
      * On success, `f` receives the same filtered request and the upgraded socket.
      */
    def webSocket(path: String, config: HttpWebSocket.Config, accept: HttpRequest[Any] => Unit < (Async & Abort[HttpResponse.Halt]))(
        f: (HttpRequest[Any], HttpWebSocket) => Unit < (Async & Abort[Closed])
    )(using Frame): HttpHandler[Any, Any, Nothing] =
        new WebSocketHttpHandler(HttpRoute.getRaw(path), f, config, accept)

end HttpHandler
