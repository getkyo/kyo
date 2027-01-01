package kyo

import java.time.Duration as JavaDuration
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.Duration as ScalaDuration

class DurationTest extends kyo.test.Test[Any]:

    given CanEqual[ScalaDuration, ScalaDuration] = CanEqual.derived
    given CanEqual[JavaDuration, JavaDuration]   = CanEqual.derived

    def genLong(min: Long, max: Long): List[Long] =
        val rand = new scala.util.Random(42)
        min :: max :: List.fill(30)(min + math.abs(rand.nextLong()) % (max - min + 1))

    "Long Extension" - {
        "as.to" in {
            genLong(0, 1_000_000L).foreach { i =>
                assert(i.nanos.toNanos == i)
                assert(i.micros.toMicros == i)
                assert(i.millis.toMillis == i)
                assert(i.seconds.toSeconds == i)
                assert(i.minutes.toMinutes == i)
                assert(i.hours.toHours == i)
            }
            ()
        }

        "conversion for value 1" in {
            assert(1.nano.toNanos == 1)
            assert(1.micro.toMicros == 1)
            assert(1.milli.toMillis == 1)
            assert(1.second.toSeconds == 1)
            assert(1.minute.toMinutes == 1)
            assert(1.hour.toHours == 1)
            assert(1.day.toDays == 1)
            assert(1.week.toWeeks == 1)
            assert(1.month.toMonths == 1)
            assert(1.year.toYears == 1)
        }

        "invalid conversion shouldn't compile" in {
            typeCheckFailure("2.nano")("please use `.nanos`")
            typeCheckFailure("2.micro")("please use `.micros`")
            typeCheckFailure("2.milli")("please use `.millis`")
            typeCheckFailure("2.second")("please use `.seconds`")
            typeCheckFailure("2.minute")("please use `.minutes`")
            typeCheckFailure("2.hour")("please use `.hours`")
            typeCheckFailure("2.day")("please use `.days`")
            typeCheckFailure("2.week")("please use `.weeks`")
            typeCheckFailure("2.month")("please use `.months`")
            typeCheckFailure("2.year")("please use `.years`")
        }

        "equality" in {
            val zero = 0.nanos
            assert(Duration.Zero == zero)
            assert(Duration.Zero >= zero)
            assert(Duration.Zero <= zero)
            assert(Duration.Zero != Duration.Infinity)
        }

        "toJava" in {
            genLong(0, maxNanos).foreach { i =>
                assert(i.nanos.toJava == java.time.Duration.ofNanos(i))
            }
            ()
        }

        "toScala" in {
            genLong(0, maxNanos).foreach { i =>
                assert(i.nanos.toScala == scala.concurrent.duration.Duration.fromNanos(i))
            }
            ()
        }

        "math" in {
            val values = genLong(0, maxNanos)
            values.zip(values).foreach { case (i, j) =>
                val added        = i.nanos + j.nanos
                val mult         = i.nanos * j.toDouble
                val expectedAdd  = java.time.Duration.ofNanos(i).plus(java.time.Duration.ofNanos(j))
                val expectedMult = java.time.Duration.ofNanos(i).multipliedBy(j)

                assert(added.toJava == expectedAdd)
                assert(mult.toJava == expectedMult)
            }
            ()
        }

        "overflow" in {
            val multiplied = Duration.Infinity * 1.1
            val added      = Duration.Infinity + 1.nano
            val hours      = Long.MaxValue.nanos

            assert(multiplied == Duration.Infinity)
            assert(added == Duration.Infinity)
            assert(hours == Duration.Infinity)
        }

        "negative values are Duration.Zero in every unit" in {
            genLong(1, Long.MaxValue).foreach { i =>
                val n = -i
                assert(n.nanos == Duration.Zero)
                assert(n.micros == Duration.Zero)
                assert(n.millis == Duration.Zero)
                assert(n.seconds == Duration.Zero)
                assert(n.minutes == Duration.Zero)
                assert(n.hours == Duration.Zero)
                assert(n.days == Duration.Zero)
                assert(n.weeks == Duration.Zero)
                assert(n.months == Duration.Zero)
                assert(n.years == Duration.Zero)
            }
            assert(Long.MinValue.seconds == Duration.Zero)
            assert((-1).seconds == Duration.Zero)
        }

        "Long.to* shouldn't compile" in {
            typeCheckFailure("Long.MaxValue.toNanos")("value toNanos is not a member of Long")
        }
    }

    "Duration.parse" - {
        "valid durations" in {
            val testCases = List(
                "1ns"       -> 1.nano,
                "1 ns"      -> 1.nano,
                "500ms"     -> 500.millis,
                "2s"        -> 2.seconds,
                "3 minutes" -> 3.minutes,
                "4h"        -> 4.hours,
                "1 day"     -> 1.day,
                "2 weeks"   -> 2.weeks,
                "6 months"  -> 6.months,
                "1 year"    -> 1.year,
                "infinity"  -> Duration.Infinity,
                "INF"       -> Duration.Infinity
            )

            testCases.foreach { case (input, expected) =>
                assert(Duration.parse(input) == Result.succeed(expected))
            }
            ()
        }

        "invalid durations" in {
            val testCases = List(
                "invalid",
                "1x",
                "1 lightyear",
                "-1s",
                "2.5h"
            )

            testCases.foreach { input =>
                assert(Duration.parse(input).isFailure)
            }
            ()
        }

        "case insensitivity" in {
            assert(Duration.parse("1MS") == Result.succeed(1.millis))
            assert(Duration.parse("2H") == Result.succeed(2.hours))
            assert(Duration.parse("3D") == Result.succeed(3.days))
        }

        "whitespace handling" in {
            assert(Duration.parse("  1  second  ") == Result.succeed(1.second))
            assert(Duration.parse("5\tminutes") == Result.succeed(5.minutes))
        }

        "5m parses as minutes" in {
            assert(Duration.parse("5m") == Result.succeed(5.minutes))
            assert(Duration.parse("5M") == Result.succeed(5.minutes))
            assert(Duration.parse("5 m") == Result.succeed(5.minutes))
            assert(Duration.parse("5min") == Result.succeed(5.minutes))
            assert(Duration.parse("5micros") == Result.succeed(5.micros))
            assert(Duration.parse("5ms") == Result.succeed(5.millis))
            assert(Duration.parse("5mo") == Result.succeed(5.months))
        }

        "agrees with Flag.Reader across valid and invalid inputs" in {
            val reader = summon[Flag.Reader[Duration]]
            val inputs = List(
                "0s",
                "1ns",
                "5micros",
                "100ms",
                "2s",
                "5m",
                "5min",
                "5minutes",
                "4h",
                "3d",
                "2w",
                "5mo",
                "6months",
                "1y",
                "infinity",
                "INF",
                "99999999999999999999999s",
                "5xyz",
                "invalid",
                "0"
            )
            inputs.foreach { input =>
                (Duration.parse(input), reader(input)) match
                    case (Result.Success(parsed), Right(flag)) => assert(parsed == flag)
                    case (Result.Failure(_), Left(_))          => ()
                    case other                                 => fail(s"Duration.parse and Flag.Reader disagreed on '$input': $other")
            }
            ()
        }
    }

    private val maxNanos = 1_000_000L

    "Duration.fromNanos" - {
        "negative value" in {
            assert(Duration.fromNanos(-1) == Duration.Zero)
        }
    }

    "Duration.show" - {
        "zero duration" in {
            assert(Duration.Zero.show == "Duration.Zero")
        }

        "infinity duration" in {
            assert(Duration.Infinity.show == "Duration.Infinity")
        }

        "time units" - {
            "nanoseconds" in {
                assert(1.nano.show == "1.nanos")
                assert(999.nanos.show == "999.nanos")
            }

            "microseconds" in {
                assert(1.micro.show == "1.micros")
                assert(999.micros.show == "999.micros")
            }

            "milliseconds" in {
                assert(1.milli.show == "1.millis")
                assert(999.millis.show == "999.millis")
            }

            "seconds" in {
                assert(1.second.show == "1.seconds")
                assert(59.seconds.show == "59.seconds")
            }

            "minutes" in {
                assert(1.minute.show == "1.minutes")
                assert(59.minutes.show == "59.minutes")
            }

            "hours" in {
                assert(1.hour.show == "1.hours")
                assert(23.hours.show == "23.hours")
            }

            "days" in {
                assert(1.day.show == "1.days")
                assert(6.days.show == "6.days")
            }

            "weeks" in {
                assert(1.week.show == "1.weeks")
                assert(3.weeks.show == "3.weeks")
            }

            "months" in {
                assert(1.month.show == "1.months")
                assert(11.months.show == "11.months")
            }

            "years" in {
                assert(1.year.show == "1.years")
                assert(5.years.show == "5.years")
            }
        }

        "coarse resolution" in {
            assert((1.day + 2.hours).show == "26.hours")
            assert((1.year + 6.months).show == "18.months")
            assert((1.minute + 30.seconds).show == "90.seconds")
            assert((1000.millis).show == "1.seconds")
            assert((1000.micros).show == "1.millis")
            assert((1000.nanos).show == "1.micros")
        }

        // show exists to be read, and an exact unit stops being readable once its number runs to eight digits. 14 seconds and change
        // divides evenly only at microseconds, so it used to render as "14031085.micros": correct, and not the number anyone wanted.
        "scales when no exact unit reads well" in {
            assert(14031085.micros.show == "14.03.seconds")
            assert(1234567.nanos.show == "1.23.millis")
            assert(123456789.nanos.show == "123.46.millis")
            // Exactness still wins where it reads: 54 is a fine way to say two and a quarter days.
            assert((2.days + 6.hours).show == "54.hours")
        }

        // Scaling rounds, and a value that rounds to a whole number is written as one: "2.seconds", never "2.0.seconds".
        "drops a zero fraction after rounding" in {
            assert((2.seconds + 1.nano).show == "2.seconds")
            assert((5.hours + 1.micro).show == "5.hours")
        }

        // The boundary between the two renderings, from either side.
        "renders exactly up to four digits and scales past them" in {
            assert(9999.millis.show == "9999.millis")
            assert(10000.millis.show == "10.seconds")
            assert(9999.micros.show == "9999.micros")
            assert(10001.micros.show == "10.millis")
        }
    }

    "Duration.minus" - {
        "present when the subtrahend is not longer" in {
            assert(5.seconds.minus(2.seconds) == Present(3.seconds))
            assert(3.minutes.minus(3.minutes) == Present(Duration.Zero))
            assert(10.hours.minus(Duration.Zero) == Present(10.hours))
        }

        "absent when the subtrahend is longer" in {
            assert(2.seconds.minus(5.seconds) == Absent)
            assert(Duration.Zero.minus(1.nano) == Absent)
            assert(1.day.minus(Duration.Infinity) == Absent)
        }

        "Infinity less a finite duration stays Infinity" in {
            assert(Duration.Infinity.minus(1.second) == Present(Duration.Infinity))
            assert(Duration.Infinity.minus(Duration.Infinity) == Present(Duration.Zero))
        }
    }

    "Duration.minusOrZero" - {
        "the difference when the subtrahend is not longer" in {
            assert(5.seconds.minusOrZero(2.seconds) == 3.seconds)
            assert(10.hours.minusOrZero(Duration.Zero) == 10.hours)
        }

        "Zero when the subtrahend is longer" in {
            assert(2.seconds.minusOrZero(5.seconds) == Duration.Zero)
            assert(Duration.Zero.minusOrZero(1.second) == Duration.Zero)
        }

        "agrees with minus whenever minus is present" in {
            val durations = Chunk(Duration.Zero, 1.nano, 999.millis, 1.second, 3.hours, Duration.Infinity)
            for
                a <- durations
                b <- durations
            do assert(a.minusOrZero(b) == a.minus(b).getOrElse(Duration.Zero))
            end for
        }
    }

    "Duration conversion operations" - {
        "TimeUnit conversions" in {
            val duration = 1000.millis
            assert(duration.to(TimeUnit.NANOSECONDS) == 1_000_000_000L)
            assert(duration.to(TimeUnit.MICROSECONDS) == 1_000_000L)
            assert(duration.to(TimeUnit.MILLISECONDS) == 1000L)
            assert(duration.to(TimeUnit.SECONDS) == 1L)
            assert(duration.to(TimeUnit.MINUTES) == 0L)
            assert(duration.to(TimeUnit.HOURS) == 0L)
            assert(duration.to(TimeUnit.DAYS) == 0L)
        }

        "ChronoUnit conversions" in {
            val duration = 24.hours
            assert(duration.to(ChronoUnit.NANOS) == 24L * 60 * 60 * 1_000_000_000L)
            assert(duration.to(ChronoUnit.MICROS) == 24L * 60 * 60 * 1_000_000L)
            assert(duration.to(ChronoUnit.MILLIS) == 24L * 60 * 60 * 1000L)
            assert(duration.to(ChronoUnit.SECONDS) == 24L * 60 * 60)
            assert(duration.to(ChronoUnit.MINUTES) == 24L * 60)
            assert(duration.to(ChronoUnit.HOURS) == 24L)
            assert(duration.to(ChronoUnit.DAYS) == 1L)
        }

        "unsupported ChronoUnit throws exception" in {
            val result = Result.catching[UnsupportedOperationException](1.second.to(ChronoUnit.FOREVER))
            assert(result.isFailure)
        }
    }
    "Flag.Reader" - {
        val reader = summon[Flag.Reader[Duration]]

        "typeName" in {
            assert(reader.typeName == "Duration")
        }

        "seconds" in {
            assert(reader("5s") == Right(5.seconds))
        }

        "milliseconds" in {
            assert(reader("100ms") == Right(100.millis))
        }

        "nanoseconds" in {
            assert(reader("500ns") == Right(500.nanos))
        }

        "minutes" in {
            assert(reader("2minutes") == Right(2.minutes))
        }

        "hours" in {
            assert(reader("1hours") == Right(1.hour))
        }

        "days" in {
            assert(reader("3d") == Right(3.days))
        }

        "with whitespace between value and unit" in {
            assert(reader("10 seconds") == Right(10.seconds))
        }

        "infinity" in {
            assert(reader("infinity") == Right(Duration.Infinity))
        }

        "inf" in {
            assert(reader("inf") == Right(Duration.Infinity))
        }

        "invalid format" in {
            assert(reader("not-a-duration").isLeft)
        }

        "invalid unit" in {
            assert(reader("5xyz").isLeft)
        }

        "5m parses as minutes" in {
            assert(reader("5m") == Right(5.minutes))
        }

        "5mo parses as months (not minutes)" in {
            // "mo" should not accidentally match "minutes" via prefix
            assert(reader("5mo") == Right(Duration.fromUnits(5, Duration.Units.Months)))
            assert(reader("5months") == Right(Duration.fromUnits(5, Duration.Units.Months)))
        }

        "0s parses as zero duration" in {
            assert(reader("0s") == Right(Duration.Zero))
        }

        "0 without unit is invalid" in {
            assert(reader("0").isLeft)
        }

        "single-letter abbreviation s" in {
            assert(reader("1s") == Right(1.second))
        }

        "single-letter abbreviation h" in {
            assert(reader("1h") == Right(1.hour))
        }

        "single-letter abbreviation d" in {
            assert(reader("1d") == Right(1.day))
        }

        "single-letter abbreviation w" in {
            assert(reader("1w") == Right(Duration.fromUnits(1, Duration.Units.Weeks)))
        }

        "single-letter abbreviation y" in {
            assert(reader("1y") == Right(Duration.fromUnits(1, Duration.Units.Years)))
        }
    }

end DurationTest
