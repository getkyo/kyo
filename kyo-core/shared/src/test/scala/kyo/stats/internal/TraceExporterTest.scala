package kyo.stats.internal

import java.time.Instant
import kyo.*
import kyo.stats.*

class TraceExporterTest extends kyo.test.Test[Any]:

    given AllowUnsafe = AllowUnsafe.embrace.danger

    // Attributes is a kyo-stats-registry case class, cross-built for Scala 2, so it carries no CanEqual of its own.
    given CanEqual[Attributes, Attributes] = CanEqual.derived

    "TraceExporter.noop" in {
        val noopExporter = TraceExporter.noop
        val span         = noopExporter.startSpan(Nil, "noopSpan", Instant.now())
        assert(span eq UnsafeTraceSpan.noop)
    }

    "TraceExporter.all" in {
        val mockExporter1    = new TestTraceExporter
        val mockExporter2    = new TestTraceExporter
        val combinedExporter = TraceExporter.all(List(mockExporter1, mockExporter2))

        combinedExporter.startSpan(Nil, "combinedSpan", Instant.now())
        assert(mockExporter1.spanStarted && mockExporter2.spanStarted)
    }

    "TraceExporter.all forwards setAttributes" - {
        val attributes = Attributes.add("http.response.status_code", 503)

        "to every span when one is propagatable" in {
            val plain        = new RecordingExporter(propagatable = false)
            val propagatable = new RecordingExporter(propagatable = true)
            val span         = TraceExporter.all(List(plain, propagatable)).startSpan(Nil, "combinedSpan", Instant.now())
            span.setAttributes(attributes)
            assert(span.isInstanceOf[UnsafeTraceSpan.Propagatable])
            assert(plain.span.attributes == List(attributes))
            assert(propagatable.span.attributes == List(attributes))
        }

        "to every span when none is propagatable" in {
            val first  = new RecordingExporter(propagatable = false)
            val second = new RecordingExporter(propagatable = false)
            val span   = TraceExporter.all(List(first, second)).startSpan(Nil, "combinedSpan", Instant.now())
            span.setAttributes(attributes)
            assert(!span.isInstanceOf[UnsafeTraceSpan.Propagatable])
            assert(first.span.attributes == List(attributes))
            assert(second.span.attributes == List(attributes))
        }
    }

    class RecordingSpan extends UnsafeTraceSpan:
        var attributes: List[Attributes]                                        = Nil
        def end(now: Instant)(using AllowUnsafe)                                = ()
        def event(name: String, a: Attributes, now: Instant)(using AllowUnsafe) = ()
        def setStatus(status: UnsafeTraceSpan.Status)(using AllowUnsafe)        = ()
        override def setAttributes(a: Attributes)(using AllowUnsafe)            = attributes = attributes :+ a
    end RecordingSpan

    class RecordingExporter(propagatable: Boolean) extends TraceExporter:
        val span: RecordingSpan =
            if propagatable then
                new RecordingSpan with UnsafeTraceSpan.Propagatable:
                    def traceId = "0af7651916cd43dd8448eb211c80319c"
                    def spanId  = "b7ad6b7169203331"
            else new RecordingSpan

        def startSpan(
            scope: List[String],
            name: String,
            now: Instant,
            parent: Option[UnsafeTraceSpan],
            attributes: Attributes
        )(using AllowUnsafe): UnsafeTraceSpan = span
    end RecordingExporter

    class TestTraceExporter extends TraceExporter:
        var spanStarted = false

        def startSpan(
            scope: List[String],
            name: String,
            now: Instant,
            parent: Option[UnsafeTraceSpan],
            attributes: Attributes
        )(using AllowUnsafe): UnsafeTraceSpan =
            spanStarted = true
            UnsafeTraceSpan.noop
        end startSpan
    end TestTraceExporter
end TraceExporterTest
