package kyo.stats.otlp

import kyo.*
import kyo.stats.*
import kyo.stats.Attributes
import kyo.stats.internal.TraceExporter
import kyo.stats.internal.TraceSpan
import kyo.stats.internal.UnsafeTraceSpan

class OTLPTraceExporterTest extends kyo.test.Test[Any]:

    // Socket-only opt-out: this suite runs an HttpServer/HttpClient on the NIO transport, whose closed-channel fd
    // close is deferred to the idle selector's next select() (an opaque socket:[inode] no allowlist matches), the
    // same transport-deferred reason as BaseHttpTest. Thread, fiber, and file-descriptor detection stay on.
    override def config = super.config.leakCheckSockets(false)

    import AllowUnsafe.embrace.danger

    given CanEqual[KeyValue, KeyValue] = CanEqual.derived

    private def now() = java.time.Instant.now()

    "noop exporter" - {
        val exporter = TraceExporter.noop

        "startSpan returns noop" in {
            val span = exporter.startSpan(List("test"), "op", now())
            assert(span eq UnsafeTraceSpan.noop)
        }

        "end is safe" in {
            val span = exporter.startSpan(List("test"), "op", now())
            span.end(now())
            succeed("runs without error: noop span.end does not throw")
        }

        "event is safe" in {
            val span = exporter.startSpan(List("test"), "op", now())
            span.event("test-event", Attributes.empty, now())
            succeed("runs without error: noop span.event does not throw")
        }

        "setStatus is safe for all statuses" in {
            val span = exporter.startSpan(List("test"), "op", now())
            span.setStatus(UnsafeTraceSpan.Status.Unset)
            span.setStatus(UnsafeTraceSpan.Status.Ok)
            span.setStatus(UnsafeTraceSpan.Status.Error("test error"))
            succeed("runs without error: noop span.setStatus handles all status variants")
        }

        "setAttributes is safe" in {
            val span = exporter.startSpan(List("test"), "op", now())
            span.setAttributes(Attributes.add("http.response.status_code", 200))
            span.end(now())
            succeed("runs without error: noop span.setAttributes does not throw")
        }
    }

    "trace integration" - {
        val exporter = TraceExporter.noop

        "executes body when disabled" in {
            TraceSpan.trace(exporter, List("test"), "op") {
                42
            }.map(result => assert(result == 42))
        }

        "sets current span in trace block" in {
            TraceSpan.trace(exporter, List("test"), "op") {
                TraceSpan.current
            }.map { span =>
                span match
                    case Present(_) => succeed("current span was set inside trace block")
                    case _          => fail("Expected current span to be set")
            }
        }

        "nested traces work" in {
            TraceSpan.trace(exporter, List("test"), "outer") {
                TraceSpan.trace(exporter, List("test"), "inner") {
                    TraceSpan.current
                }
            }.map { span =>
                span match
                    case Present(_) => succeed("current span is set inside nested trace block")
                    case _          => fail("Expected current span")
            }
        }

        "trace with attributes" in {
            val attrs = Attributes.add("http.method", "GET").add("http.status_code", 200)
            TraceSpan.trace(exporter, List("http"), "request", attrs) {
                TraceSpan.current
            }.map { span =>
                span match
                    case Present(_) => succeed("current span is set in trace block with attributes")
                    case _          => fail("Expected current span")
            }
        }
    }

    def exporterTestConfig(
        port: Int,
        queueSize: Int = 100,
        batchSize: Int = 50,
        scheduleDelay: Duration = 60.seconds
    ) = OTLPConfig(
        endpoint = s"http://127.0.0.1:$port",
        tracesEndpoint = s"http://127.0.0.1:$port/v1/traces",
        metricsEndpoint = s"http://127.0.0.1:$port/v1/metrics",
        headers = Map.empty,
        timeout = 5.seconds,
        compression = "none",
        serviceName = "test-exporter",
        resourceAttributes = Map.empty,
        bspScheduleDelay = scheduleDelay,
        bspMaxQueueSize = queueSize,
        bspMaxExportBatchSize = batchSize,
        bspExportTimeout = 30.seconds,
        metricExportInterval = 60.seconds,
        metricExportTimeout = 30.seconds
    )

    def mkTraceRoute = HttpRoute.postRaw("v1" / "traces")
        .request(_.bodyJson[ExportTraceRequest])
        .response(_.bodyJson[ExportTraceResponse])

    def mkMetricRoute = HttpRoute.postRaw("v1" / "metrics")
        .request(_.bodyJson[ExportMetricsRequest])
        .response(_.bodyJson[ExportMetricsResponse])

    def defaultHandlers =
        val traceHandler = mkTraceRoute.handler { _ =>
            HttpResponse.ok.addField("body", ExportTraceResponse())
        }
        val metricHandler = mkMetricRoute.handler { _ =>
            HttpResponse.ok.addField("body", ExportMetricsResponse())
        }
        (traceHandler, metricHandler)
    end defaultHandlers

    "startSpan" - {

        "generates valid hex trace and span IDs" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, batchSize = 1)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    _ = exporter.startSpan(List("test"), "id-test", now()).end(now())
                    received <- traceCh.take
                yield
                    val span = received.resourceSpans.head.scopeSpans.head.spans.head
                    assert(span.traceId.length == 32, s"traceId should be 32 hex chars, got ${span.traceId.length}")
                    assert(span.spanId.length == 16, s"spanId should be 16 hex chars, got ${span.spanId.length}")
                    assert(span.traceId.matches("[0-9a-f]+"), s"traceId should be lowercase hex: ${span.traceId}")
                    assert(span.spanId.matches("[0-9a-f]+"), s"spanId should be lowercase hex: ${span.spanId}")
                    assert(span.parentSpanId.isEmpty, "root span should have empty parentSpanId")
            }
        }

        "child inherits traceId from Propagatable parent" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, batchSize = 2)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    parent = exporter.startSpan(List("test"), "parent-op", now())
                    child  = exporter.startSpan(List("test"), "child-op", now(), parent = Some(parent))
                    _      = child.end(now())
                    _      = parent.end(now())
                    received <- traceCh.take
                yield
                    val spans      = received.resourceSpans.head.scopeSpans.head.spans
                    val parentSpan = spans.find(_.name == "parent-op").get
                    val childSpan  = spans.find(_.name == "child-op").get
                    assert(childSpan.traceId == parentSpan.traceId, "child should inherit parent's traceId")
                    assert(childSpan.parentSpanId == parentSpan.spanId, "child's parentSpanId should be parent's spanId")
                    assert(parentSpan.parentSpanId.isEmpty, "parent should have empty parentSpanId")
            }
        }

        "non-Propagatable parent generates new traceId" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, batchSize = 1)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    nonPropParent = UnsafeTraceSpan.noop
                    _             = exporter.startSpan(List("test"), "orphan-op", now(), parent = Some(nonPropParent)).end(now())
                    received <- traceCh.take
                yield
                    val span = received.resourceSpans.head.scopeSpans.head.spans.head
                    assert(span.traceId.length == 32, "should generate fresh traceId for non-Propagatable parent")
                    assert(span.parentSpanId.isEmpty, "should have empty parentSpanId for non-Propagatable parent")
            }
        }
    }

    "end" - {

        "exports the span once when called twice" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, batchSize = 50)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    _ =
                        val span = exporter.startSpan(List("test"), "ended-twice", now())
                        span.end(now())
                        span.end(now())
                    _        <- exporter.flush(config)
                    received <- traceCh.take
                yield
                    val names = received.resourceSpans.head.scopeSpans.head.spans.map(_.name)
                    assert(names == Seq("ended-twice"), s"a span ended twice should be exported once, got $names")
            }
        }
    }

    "setAttributes" - {

        def exportOne(build: OTLPTraceExporter => Unit)(using
            Frame
        ): OTLPSpan < (Async & Abort[Closed | HttpBindException | HttpRouteException] & Scope) =
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    exporter = OTLPTraceExporter.init(exporterTestConfig(server.port, batchSize = 1))
                    _ <- control.advance(100.millis)
                    _ = build(exporter)
                    received <- traceCh.take
                yield received.resourceSpans.head.scopeSpans.head.spans.head
            }

        "exports attributes set after the start with the initial ones" in {
            exportOne { exporter =>
                val span = exporter.startSpan(List("http"), "GET /users", now(), attributes = Attributes.add("http.request.method", "GET"))
                span.setAttributes(Attributes.add("http.response.status_code", 404))
                span.end(now())
            }.map { span =>
                assert(span.attributes == Seq(
                    KeyValue("http.request.method", AnyValue.string("GET")),
                    KeyValue("http.response.status_code", AnyValue.int(404))
                ))
            }
        }

        "a later value replaces an earlier one" in {
            exportOne { exporter =>
                val span = exporter.startSpan(List("cache"), "lookup", now(), attributes = Attributes.add("outcome", "pending"))
                span.setAttributes(Attributes.add("outcome", "miss").add("items", 1))
                span.setAttributes(Attributes.add("outcome", "hit"))
                span.end(now())
            }.map { span =>
                assert(span.attributes == Seq(
                    KeyValue("items", AnyValue.int(1)),
                    KeyValue("outcome", AnyValue.string("hit"))
                ))
            }
        }

        "deduplicates repeated updates to the same key" in {
            exportOne { exporter =>
                val span = exporter.startSpan(
                    List("http"),
                    "GET /stream",
                    now(),
                    attributes = Attributes.add("step", 0).add("step", 1)
                )
                var i = 2
                while i <= 4000 do
                    span.setAttributes(Attributes.add("step", i))
                    i += 1
                span.setAttributes(Attributes.add("step", "done").add("final", true))
                span.end(now())
            }.map { span =>
                assert(span.attributes == Seq(
                    KeyValue("final", AnyValue.boolean(true)),
                    KeyValue("step", AnyValue.string("done"))
                ))
            }
        }

        "is ignored after the span has ended" in {
            exportOne { exporter =>
                val span = exporter.startSpan(List("http"), "GET /users", now(), attributes = Attributes.add("http.request.method", "GET"))
                span.end(now())
                span.setAttributes(Attributes.add("http.response.status_code", 500))
            }.map { span =>
                assert(span.attributes == Seq(KeyValue("http.request.method", AnyValue.string("GET"))))
            }
        }

        "does not export attributes set after a concurrent end" in {
            val count = 2000
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](count)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, queueSize = count + 16, batchSize = 200)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    created = Chunk.tabulate(count)(i =>
                        exporter.startSpan(List("http"), s"race-$i", now(), attributes = Attributes.add("initial", i))
                    )
                    endTime = now()
                    late    = Attributes.add("after_end", true)
                    ready <- Latch.init(2)
                    go    <- Latch.init(1)
                    runWorker = ready.release.andThen(go.await).andThen {
                        Sync.defer {
                            var i = 0
                            while i < count do
                                val span = created(i)
                                span.end(endTime)
                                span.setAttributes(late)
                                i += 1
                            end while
                        }
                    }
                    f1    <- Fiber.init(runWorker)
                    f2    <- Fiber.init(runWorker)
                    _     <- ready.await
                    _     <- go.release
                    _     <- f1.get
                    _     <- f2.get
                    _     <- exporter.flush(config)
                    spans <- Loop[Chunk[OTLPSpan], Chunk[OTLPSpan], Async & Abort[Closed]](Chunk.empty) { acc =>
                        if acc.size >= count then Loop.done(acc)
                        else
                            traceCh.take.map { req =>
                                val batch = req.resourceSpans.head.scopeSpans.head.spans
                                Loop.continue(acc.concat(Chunk.from(batch)))
                            }
                    }
                yield
                    assert(spans.size == count, s"Expected $count exported spans, got ${spans.size}")
                    val leaked = spans.filter(_.attributes.exists(_.key == "after_end"))
                    assert(
                        leaked.isEmpty,
                        s"Expected no span to export post-end attributes, but ${leaked.size} of $count did"
                    )
                    assert(
                        spans.forall(s => s.attributes == Seq(KeyValue("initial", AnyValue.int(s.name.stripPrefix("race-").toLong)))),
                        "Expected every span to keep only its initial attribute"
                    )
            }
        }

        "preserves concurrent updates before end" in {
            val count = 200
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](count)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, queueSize = count + 16, batchSize = 50)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    created = Chunk.tabulate(count)(i =>
                        exporter.startSpan(List("http"), s"concurrent-$i", now())
                    )
                    attrA = Attributes.add("a", 1)
                    attrB = Attributes.add("b", 2)
                    ready <- Latch.init(2)
                    go    <- Latch.init(1)
                    writeAll = (attr: Attributes) =>
                        ready.release.andThen(go.await).andThen {
                            Sync.defer {
                                var i = 0
                                while i < count do
                                    created(i).setAttributes(attr)
                                    i += 1
                                end while
                            }
                        }
                    f1 <- Fiber.init(writeAll(attrA))
                    f2 <- Fiber.init(writeAll(attrB))
                    _  <- ready.await
                    _  <- go.release
                    _  <- f1.get
                    _  <- f2.get
                    endTime = now()
                    _       = created.foreach(_.end(endTime))
                    _     <- exporter.flush(config)
                    spans <- Loop[Chunk[OTLPSpan], Chunk[OTLPSpan], Async & Abort[Closed]](Chunk.empty) { acc =>
                        if acc.size >= count then Loop.done(acc)
                        else
                            traceCh.take.map { req =>
                                val batch = req.resourceSpans.head.scopeSpans.head.spans
                                Loop.continue(acc.concat(Chunk.from(batch)))
                            }
                    }
                yield
                    val expected = Seq(KeyValue("a", AnyValue.int(1)), KeyValue("b", AnyValue.int(2)))
                    assert(spans.size == count, s"Expected $count exported spans, got ${spans.size}")
                    assert(
                        spans.forall(_.attributes == expected),
                        s"Expected every span to export both concurrent attributes"
                    )
            }
        }

        "reaches the exported span through TraceSpan.current" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    exporter = OTLPTraceExporter.init(exporterTestConfig(server.port, batchSize = 1))
                    _          <- control.advance(100.millis)
                    hadCurrent <- TraceSpan.trace(exporter, List("http"), "GET /users") {
                        TraceSpan.current.map {
                            case Present(span) => span.setAttributes(Attributes.add("http.response.status_code", 200)).andThen(true)
                            case Absent        => false
                        }
                    }
                    received <- traceCh.take
                yield
                    assert(hadCurrent, "Expected current span inside trace block")
                    val span = received.resourceSpans.head.scopeSpans.head.spans.head
                    assert(span.attributes == Seq(KeyValue("http.response.status_code", AnyValue.int(200))))
            }
        }
    }

    "flush" - {

        // The eager batch-size trigger wakes the background export loop while spans are still being queued, so the direct
        // flush below runs concurrently with the loop. The guaranteed invariant is delivery, not a fixed request split:
        // every queued span is exported exactly once in requests no larger than the batch size. Asserting an exact 3+3
        // split is racy because the loop can drain a partial batch mid-enqueue.
        "recursive flush drains every queued span exactly once" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, queueSize = 100, batchSize = 3)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    _ = (1 to 6).foreach { i =>
                        exporter.startSpan(List("test"), s"batch-span-$i", now()).end(now())
                    }
                    _        <- exporter.flush(config)
                    requests <- Loop[Chunk[ExportTraceRequest], Chunk[ExportTraceRequest], Async & Abort[Closed]](Chunk.empty) { acc =>
                        val seen = acc.foldLeft(0)(_ + _.resourceSpans.head.scopeSpans.head.spans.size)
                        if seen >= 6 then Loop.done(acc)
                        else traceCh.take.map(req => Loop.continue(acc.appended(req)))
                    }
                yield
                    val batches = requests.map(_.resourceSpans.head.scopeSpans.head.spans)
                    val names   = batches.flatMap(_.map(_.name)).toList.sorted
                    assert(
                        batches.forall(_.size <= 3),
                        s"each export request should hold at most batchSize=3 spans, got sizes ${batches.map(_.size).toList}"
                    )
                    assert(
                        names == (1 to 6).map(i => s"batch-span-$i").toList.sorted,
                        s"all 6 spans should be exported exactly once, got $names"
                    )
            }
        }
    }

    "queue overflow" - {

        "drops spans when queue is full" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, queueSize = 2, batchSize = 100)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    _ = (1 to 10).foreach { i =>
                        val span = exporter.startSpan(List("test"), s"span-$i", now())
                        span.end(now())
                    }
                    _        <- exporter.flush(config)
                    received <- traceCh.take
                yield
                    val spans = received.resourceSpans.head.scopeSpans.head.spans
                    assert(spans.size <= 2, s"Expected at most 2 spans (queue capacity), got ${spans.size}")
                    assert(spans.nonEmpty, "Expected at least 1 span")
            }
        }
    }

    "flush signal" - {

        "triggers eager flush on batch size threshold" in {
            Clock.withTimeControl { control =>
                for
                    traceCh <- Channel.init[ExportTraceRequest](10)
                    traceHandler = mkTraceRoute.handler { req =>
                        traceCh.put(req.fields.body).andThen {
                            HttpResponse.ok.addField("body", ExportTraceResponse())
                        }
                    }
                    (_, metricHandler) = defaultHandlers
                    server <- HttpServer.init(0, "127.0.0.1")(traceHandler, metricHandler)
                    config   = exporterTestConfig(server.port, queueSize = 100, batchSize = 3)
                    exporter = OTLPTraceExporter.init(config)
                    _ <- control.advance(100.millis)
                    _ = (1 to 3).foreach { i =>
                        val span = exporter.startSpan(List("test"), s"signal-span-$i", now())
                        span.end(now())
                    }
                    received <- traceCh.take
                yield
                    val spans = received.resourceSpans.head.scopeSpans.head.spans
                    assert(spans.size == 3, s"Expected 3 spans from signal flush, got ${spans.size}")
            }
        }
    }

end OTLPTraceExporterTest
