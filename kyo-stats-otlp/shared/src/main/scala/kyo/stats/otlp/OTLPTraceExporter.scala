package kyo.stats.otlp

import java.util.concurrent.ConcurrentLinkedQueue
import kyo.*
import kyo.stats.*
import kyo.stats.Attributes
import kyo.stats.internal.TraceExporter
import kyo.stats.internal.UnsafeTraceSpan
import scala.annotation.tailrec

/** Trace exporter that buffers completed spans and flushes them to an OTLP collector over HTTP/JSON.
  *
  * Spans are queued in a bounded channel and exported in configurable batches. When the queue reaches the batch-size threshold a flush is
  * triggered eagerly via a signal channel; a periodic timer also flushes on a fixed schedule. Spans that arrive when the queue is full are
  * dropped and counted.
  *
  * On JVM/Native the background fibers are started automatically during construction via `OTLPInitPlatform`. On JS, initialization is
  * deferred to the first span activity.
  *
  * @param config
  *   OTLP exporter configuration controlling endpoints, batch sizes, and timeouts
  */
class OTLPTraceExporter private (val config: OTLPConfig, autoStart: Boolean)(using AllowUnsafe) extends TraceExporter:

    private[otlp] val started = AtomicBoolean.Unsafe.init

    private val droppedSpansCounter =
        Stat.initScope("kyo", "stats", "otel").initCounter("spans.dropped", "Spans dropped due to full export queue")

    private val maxExportBatchSize = config.bspMaxExportBatchSize

    // ExporterFactory (kyo-stats-registry) can't have Frame
    private val spanChannel =
        given Frame = Frame.internal
        Channel.Unsafe.init[OTLPSpan](
            config.bspMaxQueueSize,
            Access.MultiProducerSingleConsumer
        )
    end spanChannel

    private[otlp] val trigger =
        given Frame = Frame.internal
        Channel.Unsafe.init[Unit](1, Access.MultiProducerSingleConsumer)

    // Coalesces flush requests through a single work counter so the single-consumer span channel is never drained by
    // two fibers at once (which would corrupt the MPSC queue). Each flush increments the counter; the caller that
    // increments it from zero owns the drain and keeps draining, decrementing once per request, until the counter
    // returns to zero. Concurrent requests just increment and return; the owner picks them up on its next decrement.
    private val flushCount = AtomicLong.Unsafe.init(0)

    if autoStart then OTLPInitPlatform.triggerStart(this)

    private[otlp] def startTraceLoop()(using Frame): Unit < (Sync & Scope) =
        OTLPClient.startExportLoop(
            config.bspScheduleDelay,
            config.bspExportTimeout,
            "traces",
            trigger
        )(flush(config))

    /** Creates a new span and returns an unsafe handle for recording events, setting status, adding attributes, and ending the span.
      *
      * If a `Propagatable` parent is provided the child inherits the parent's trace ID and links via `parentSpanId`. Otherwise a fresh
      * trace ID is generated. The span is enqueued for export when `end()` is called on the returned handle.
      *
      * @param scope
      *   Hierarchical scope path (e.g. `List("http", "server")`)
      * @param name
      *   Operation name for this span
      * @param parent
      *   Optional parent span for trace propagation
      * @param attributes
      *   Initial span attributes; `setAttributes` on the returned handle adds to them until `end()`
      * @return
      *   An `UnsafeTraceSpan` handle: call `end()` to finalize and enqueue for export
      */
    def startSpan(
        scope: List[String],
        name: String,
        now: java.time.Instant,
        parent: Option[UnsafeTraceSpan] = None,
        attributes: Attributes = Attributes.empty
    )(using AllowUnsafe): UnsafeTraceSpan =
        val traceId = parent match
            case Some(p: UnsafeTraceSpan.Propagatable) => p.traceId
            case _                                     => randomHex(16)
        val spanId       = randomHex(8)
        val parentSpanId = parent match
            case Some(p: UnsafeTraceSpan.Propagatable) => p.spanId
            case _                                     => ""
        val startNanos = Instant.fromJava(now).toDuration.toNanos
        new SpanUnsafe(
            traceId,
            spanId,
            parentSpanId,
            scope,
            name,
            startNanos,
            attributes
        )
    end startSpan

    private class SpanUnsafe(
        val traceId: String,
        val spanId: String,
        val parentSpanId: String,
        scope: List[String],
        name: String,
        startNanos: Long,
        initialAttributes: Attributes
    ) extends UnsafeTraceSpan with UnsafeTraceSpan.Propagatable:
        private val events                                       = new ConcurrentLinkedQueue[SpanEvent]()
        @volatile private var spanStatus: UnsafeTraceSpan.Status = UnsafeTraceSpan.Status.Unset
        // Present while the span is open, Absent once the first end() claims it.
        // Holding attributes and lifecycle in a single atomic guarantees only the first end() exports the span,
        // captures a consistent snapshot, and ignores any setAttributes call once ended.
        // Keying by attribute name deduplicates repeated keys on write instead of growing a list.
        private val attributes = AtomicRef.Unsafe.init[Maybe[Map[String, Attributes.Attribute]]](
            Present(OTLPTraceExporter.mergeAttributes(Map.empty, initialAttributes))
        )

        def setStatus(status: UnsafeTraceSpan.Status)(using AllowUnsafe): Unit =
            spanStatus = status

        override def setAttributes(a: Attributes)(using AllowUnsafe): Unit =
            if a.get.nonEmpty then
                @tailrec def loop(): Unit =
                    val curr = attributes.get()
                    curr match
                        case Present(existing) =>
                            val updated = OTLPTraceExporter.mergeAttributes(existing, a)
                            if !attributes.compareAndSet(curr, Present(updated)) then
                                loop()
                        case Absent => ()
                    end match
                end loop
                loop()

        // UnsafeTraceSpan (kyo-stats-registry) can't have Frame
        def end(now: java.time.Instant)(using AllowUnsafe): Unit =
            attributes.getAndSet(Absent) match
                case Present(attrs) => enqueue(now, attrs)
                case Absent         => ()

        private def enqueue(now: java.time.Instant, attrs: Map[String, Attributes.Attribute])(using AllowUnsafe): Unit =
            given Frame  = Frame.internal
            val endNanos = Instant.fromJava(now).toDuration.toNanos
            val status   = (spanStatus: UnsafeTraceSpan.Status) match
                case _: UnsafeTraceSpan.Status.Unset.type => SpanStatus(code = OTLPModel.StatusUnset)
                case _: UnsafeTraceSpan.Status.Ok.type    => SpanStatus(code = OTLPModel.StatusOk)
                case e: UnsafeTraceSpan.Status.Error      => SpanStatus(code = OTLPModel.StatusError, message = e.message)
            val span = OTLPSpan(
                traceId = traceId,
                spanId = spanId,
                parentSpanId = parentSpanId,
                name = name,
                kind = OTLPModel.SpanKindInternal,
                startTimeUnixNano = startNanos.toString,
                endTimeUnixNano = endNanos.toString,
                attributes = KeyValue.of(attrs),
                events = drainEvents(),
                status = status
            )
            spanChannel.offer(span) match
                case Result.Success(true) =>
                    spanChannel.size() match
                        case Result.Success(s) if s >= maxExportBatchSize =>
                            val _ = trigger.offer(())
                        case _ => ()
                case _ => droppedSpansCounter.unsafe.inc()
            end match
        end enqueue

        def event(name: String, a: Attributes, now: java.time.Instant)(using AllowUnsafe): Unit =
            val eventNanos = Instant.fromJava(now).toDuration.toNanos
            val _          = events.add(SpanEvent(
                name = name,
                timeUnixNano = eventNanos.toString,
                attributes = KeyValue.of(a)
            ))
        end event

        private def drainEvents(): Seq[SpanEvent] =
            val buf                   = ChunkBuilder.init[SpanEvent]
            @tailrec def loop(): Unit =
                val item = events.poll()
                if item ne null then
                    buf.addOne(item)
                    loop()
            end loop
            loop()
            buf.result()
        end drainEvents
    end SpanUnsafe

    /** Requests a drain of buffered spans to the collector.
      *
      * Non-blocking and coalescing: the span channel is single-consumer, so two fibers draining at once would corrupt the MPSC queue. The
      * caller that increments `flushCount` from zero owns the drain; a request that arrives while a drain is running just increments the
      * counter and returns, and the owner observes it on its next decrement. No fiber waits to acquire a lock.
      */
    private[otlp] def flush(config: OTLPConfig)(using Frame): Unit < Async =
        Sync.Unsafe.defer {
            if flushCount.getAndIncrement() == 0L then drainLoop(config)
            else ()
        }

    /** Owner-only drain loop: drains everything queued, then decrements one request. Repeats while the counter stays above zero, so any
      * request that arrived during a drain triggers another pass. Only the fiber that incremented from zero runs this, so `drainAndSend`
      * never has a concurrent consumer.
      */
    private def drainLoop(config: OTLPConfig)(using Frame): Unit < Async =
        drainAndSend(config).andThen {
            Sync.Unsafe.defer {
                if flushCount.decrementAndGet() == 0L then ()
                else drainLoop(config)
            }
        }

    private def drainAndSend(config: OTLPConfig)(using Frame): Unit < Async =
        Sync.Unsafe.defer {
            spanChannel.drainUpTo(config.bspMaxExportBatchSize) match
                case Result.Success(spans) if spans.nonEmpty =>
                    val request = ExportTraceRequest(
                        resourceSpans = Seq(ResourceSpans(
                            resource = OTLPClient.buildResource(config),
                            scopeSpans = Seq(ScopeSpans(
                                scope = OTLPClient.instrumentationScope,
                                spans = spans.toSeq
                            ))
                        ))
                    )
                    OTLPClient.sendTraces(config, request).map { _ =>
                        if spans.size == config.bspMaxExportBatchSize then
                            drainAndSend(config)
                        else ()
                    }
                case _ => ()
        }

    /** Flushes remaining spans within the given timeout, logging a warning if it expires. */
    private[otlp] def shutdown(timeout: Duration)(using Frame): Unit < Async =
        Abort.run[Timeout] {
            Async.timeout(timeout) {
                flush(config)
            }
        }.map {
            case Result.Success(_) => ()
            case Result.Failure(_) => Log.warn("OTLP shutdown flush timed out")
        }

    // Two lowercase hex digits per byte, read from the byte's unsigned value. Formatting a Byte with "%02x" is not portable:
    // Scala.js widens a negative byte to a 32-bit int and prints eight digits, which produced invalid trace and span IDs there.
    private def randomHex(bytes: Int): String =
        val buf = new Array[Byte](bytes)
        java.util.concurrent.ThreadLocalRandom.current().nextBytes(buf)
        val out = new Array[Char](bytes * 2)
        @tailrec
        def loop(i: Int): Unit =
            if i < bytes then
                val b = buf(i) & 0xff
                out(i * 2) = OTLPTraceExporter.hexDigits(b >>> 4)
                out(i * 2 + 1) = OTLPTraceExporter.hexDigits(b & 0xf)
                loop(i + 1)
        loop(0)
        new String(out)
    end randomHex
end OTLPTraceExporter

object OTLPTraceExporter:
    private val hexDigits: Array[Char] = "0123456789abcdef".toCharArray

    private def mergeAttributes(
        existing: Map[String, Attributes.Attribute],
        added: Attributes
    ): Map[String, Attributes.Attribute] =
        added.get.foldLeft(existing)((acc, attr) => acc.updated(attr.name, attr))

    /** Creates a new OTLP trace exporter with the given configuration. Initializes internal channels and starts background fibers. */
    def init(config: OTLPConfig)(using AllowUnsafe): OTLPTraceExporter =
        new OTLPTraceExporter(config, autoStart = true)

    /** Creates a new OTLP trace exporter whose background trace export loop is tied to the enclosing `Scope`. */
    private[otlp] def initScoped(config: OTLPConfig)(using Frame): OTLPTraceExporter < (Sync & Scope) =
        Sync.Unsafe.defer {
            val exporter = new OTLPTraceExporter(config, autoStart = false)
            exporter.started.set(true)
            exporter.startTraceLoop().andThen(exporter)
        }
end OTLPTraceExporter
