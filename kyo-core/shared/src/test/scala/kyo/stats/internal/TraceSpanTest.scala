package kyo.stats.internal

import kyo.*
import kyo.stats.*

class TraceSpanTest extends kyo.test.Test[Any]:

    // Attributes is a kyo-stats-registry case class, cross-built for Scala 2, so it carries no CanEqual of its own.
    given CanEqual[Attributes, Attributes] = CanEqual.derived

    "end" in {
        val unsafe = new TestSpan
        val span   = TraceSpan(unsafe)
        for
            _ <- span.end
        yield assert(unsafe.isEnded)
    }

    "event" in {
        val unsafe = new TestSpan
        val span   = TraceSpan(unsafe)
        for
            _ <- span.event("testEvent", Attributes.empty)
        yield assert(unsafe.lastEvent == "testEvent")
    }

    "setAttributes" in {
        val unsafe = new TestSpan
        val span   = TraceSpan(unsafe)
        val first  = Attributes.add("http.response.status_code", 200)
        val second = Attributes.add("outcome", "hit")
        for
            _ <- span.setAttributes(first)
            _ <- span.setAttributes(second)
        yield assert(unsafe.attributes == List(first, second))
        end for
    }

    "noop" in {
        val noopSpan = TraceSpan.noop
        noopSpan.end
        noopSpan.event("noopEvent", Attributes.empty)
        succeed("noop span methods complete without error")
    }

    "all" - {
        "empty" in {
            assert(TraceSpan.all(Nil).unsafe eq TraceSpan.noop.unsafe)
        }
        "one" in {
            val span = TraceSpan(new TestSpan)
            assert(TraceSpan.all(List(span)).unsafe eq span.unsafe)
        }
        "multiple" in {
            val unsafe1       = new TestSpan
            val unsafe2       = new TestSpan
            val compositeSpan = TraceSpan.all(List(TraceSpan(unsafe1), TraceSpan(unsafe2)))
            for
                _ <- compositeSpan.end
            yield assert(unsafe1.isEnded && unsafe2.isEnded)
        }
        "multiple forwards setAttributes to every span" in {
            val unsafe1       = new TestSpan
            val unsafe2       = new TestSpan
            val compositeSpan = TraceSpan.all(List(TraceSpan(unsafe1), TraceSpan(unsafe2)))
            val attributes    = Attributes.add("http.response.status_code", 404)
            for
                _ <- compositeSpan.setAttributes(attributes)
            yield
                assert(unsafe1.attributes == List(attributes))
                assert(unsafe2.attributes == List(attributes))
            end for
        }
    }

    class TestSpan extends UnsafeTraceSpan:
        var isEnded                      = false
        var lastEvent: String            = ""
        var attributes: List[Attributes] = Nil

        def end(now: java.time.Instant)(using AllowUnsafe) =
            isEnded = true
        def event(name: String, a: Attributes, now: java.time.Instant)(using AllowUnsafe) =
            lastEvent = name
        def setStatus(status: UnsafeTraceSpan.Status)(using AllowUnsafe) = ()
        override def setAttributes(a: Attributes)(using AllowUnsafe)     =
            attributes = attributes :+ a
    end TestSpan
end TraceSpanTest
