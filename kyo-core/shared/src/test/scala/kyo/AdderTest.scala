package kyo

class AdderTest extends kyo.test.Test[Any]:

    "long" - {
        "should initialize to 0" in {
            for
                ref <- LongAdder.init
                v   <- ref.get
            yield assert(v == 0)
        }
        "should add value" in {
            for
                ref <- LongAdder.init
                _   <- ref.add(5)
                v   <- ref.get
            yield assert(v == 5)
        }
        "should increment the value" in {
            for
                ref <- LongAdder.init
                _   <- ref.add(5)
                _   <- ref.increment
                v   <- ref.get
            yield assert(v == 6)
        }
        "should decrement the value" in {
            for
                ref <- LongAdder.init
                _   <- ref.add(5)
                _   <- ref.decrement
                v   <- ref.get
            yield assert(v == 4)
        }
        "should reset the value" in {
            for
                ref <- LongAdder.init
                _   <- ref.add(5)
                _   <- ref.reset
                v   <- ref.get
            yield assert(v == 0)
        }
        "should sum and reset the value" in {
            for
                ref <- LongAdder.init
                _   <- ref.add(5)
                v1  <- ref.sumThenReset
                v2  <- ref.get
            yield assert(v1 == 5 && v2 == 0)
        }
        "LongAdder.initWith" in {
            LongAdder.initWith(_.get).map(r => assert(r == 0))
        }
    }

    "double" - {
        "should initialize to 0" in {
            for
                ref <- DoubleAdder.init
                v   <- ref.get
            yield assert(v == 0.0)
        }
        "should add value" in {
            for
                ref <- DoubleAdder.init
                _   <- ref.add(5.0)
                v   <- ref.get
            yield assert(v == 5.0)
        }
        "should reset the value" in {
            for
                ref <- DoubleAdder.init
                _   <- ref.add(5.0)
                _   <- ref.reset
                v   <- ref.get
            yield assert(v == 0.0)
        }
        "should sum and reset the value" in {
            for
                ref <- DoubleAdder.init
                _   <- ref.add(5)
                v1  <- ref.sumThenReset
                v2  <- ref.get
            yield assert(v1 == 5 && v2 == 0)
        }
        "DoubleAdder.initWith" in {
            DoubleAdder.initWith(_.get).map(r => assert(r == 0))
        }
    }

    "unsafe" - {
        import AllowUnsafe.embrace.danger

        "long" - {
            "should initialize to 0" in {
                val ref = LongAdder.Unsafe.init()
                assert(ref.get() == 0)
            }
            "should add value" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                assert(ref.get() == 5)
            }
            "should increment the value" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                ref.increment()
                assert(ref.get() == 6)
            }
            "should decrement the value" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                ref.decrement()
                assert(ref.get() == 4)
            }
            "should reset the value" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                ref.reset()
                assert(ref.get() == 0)
            }
            "should sum and reset the value" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                val v1 = ref.sumThenReset()
                val v2 = ref.get()
                assert(v1 == 5 && v2 == 0)
            }
            "toString is the sum" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                assert(ref.toString == "5")
            }
            "is a Number whose value is the sum" in {
                val ref = LongAdder.Unsafe.init()
                ref.add(5)
                (ref: Any) match
                    case n: Number =>
                        assert(n.intValue() == 5 && n.longValue() == 5L && n.floatValue() == 5.0f && n.doubleValue() == 5.0)
                    case other =>
                        fail(s"not a Number: ${other.getClass.getName}")
                end match
            }
        }

        "double" - {
            "should initialize to 0" in {
                val ref = DoubleAdder.Unsafe.init()
                assert(ref.get() == 0.0)
            }
            "should add value" in {
                val ref = DoubleAdder.Unsafe.init()
                ref.add(5.0)
                assert(ref.get() == 5.0)
            }
            "should reset the value" in {
                val ref = DoubleAdder.Unsafe.init()
                ref.add(5.0)
                ref.reset()
                assert(ref.get() == 0.0)
            }
            "should sum and reset the value" in {
                val ref = DoubleAdder.Unsafe.init()
                ref.add(5.0)
                val v1 = ref.sumThenReset()
                val v2 = ref.get()
                assert(v1 == 5.0 && v2 == 0.0)
            }
            "toString is the sum" in {
                val ref = DoubleAdder.Unsafe.init()
                ref.add(2.5)
                assert(ref.toString == "2.5")
            }
            "is a Number whose value is the sum" in {
                val ref = DoubleAdder.Unsafe.init()
                ref.add(2.5)
                (ref: Any) match
                    case n: Number =>
                        assert(n.intValue() == 2 && n.longValue() == 2L && n.floatValue() == 2.5f && n.doubleValue() == 2.5)
                    case other =>
                        fail(s"not a Number: ${other.getClass.getName}")
                end match
            }
        }
    }
end AdderTest
