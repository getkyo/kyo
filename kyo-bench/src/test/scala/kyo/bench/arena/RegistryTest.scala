package kyo.bench.arena

import org.scalatest.freespec.AnyFreeSpec

class RegistryTest extends AnyFreeSpec:

    "classes discovers concrete arena benchmarks from either a classes directory or an exported jar" in {
        val discovered = Registry.classes()
        val names      = discovered.map(_.getSimpleName)
        assert(discovered.nonEmpty, "expected Registry.classes() to discover arena benchmarks")
        assert(names.contains("BatchBench"), s"expected BatchBench in $names")
        assert(!names.contains("ArenaBench"), s"expected abstract ArenaBench to be excluded from $names")
        assert(names == names.sorted, s"expected classes sorted by simple name, got $names")
    }

    "instantiate constructs a concrete benchmark class" in {
        Registry.instantiate(classOf[BatchBench]) match
            case bench: BatchBench =>
                assert(bench.expectedResult == 5050)
            case other =>
                fail(s"expected BatchBench, got ${other.getClass.getName}")
    }

end RegistryTest
