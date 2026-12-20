package java.util.concurrent.atomic

// The Scala.js javalib ships LongAdder but no DoubleAdder. This one mirrors the javalib LongAdder.
class DoubleAdder() extends Number with java.io.Serializable:
    private var curr: Double = 0

    def add(v: Double): Unit   = curr += v
    def sum(): Double          = curr
    def reset(): Unit          = curr = 0
    def sumThenReset(): Double =
        val res = curr
        curr = 0
        res
    end sumThenReset

    override def toString(): String = java.lang.Double.toString(sum())
    def intValue(): Int             = sum().toInt
    def longValue(): Long           = sum().toLong
    def floatValue(): Float         = sum().toFloat
    def doubleValue(): Double       = sum()
end DoubleAdder
