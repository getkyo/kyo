package kyo.internal

import kyo.*

/** Verifies the TestClasspaths helper itself: jar discovery, soft-fail mode, and classpath loading. */
class TestClasspathsTest extends kyo.test.Test[Any]:

    import AllowUnsafe.embrace.danger

    "scala-library jar is discoverable from java.class.path" in {
        val jar = TestClasspaths.scala3LibraryJar
        assert(jar.nonEmpty, "scala3LibraryJar was empty")
        assert(jar.endsWith(".jar"), s"Expected .jar suffix, got: $jar")
        val name    = java.nio.file.Paths.get(jar).getFileName.toString
        val version = TestClasspaths.jarImplementationVersion(jar)
        assert(
            name.startsWith("scala-library-3") || name.startsWith("scala-library_3") || name == "scala-library.jar",
            s"Expected scala-library jar filename, got: $name"
        )
        assert(version.startsWith("3."), s"Expected Scala 3 library version, got: $version ($jar)")
        assert(java.nio.file.Files.exists(java.nio.file.Paths.get(jar)), s"Jar does not exist at: $jar")
        succeed
    }

    "project module subsets are discoverable from java.class.path without test jars" in {
        assert(TestClasspaths.kyoTasty.nonEmpty, "expected kyoTasty classpath subset to be non-empty")
        assert(TestClasspaths.kyoData.nonEmpty, "expected kyoData classpath subset to be non-empty")
        assert(TestClasspaths.kyoTastyFixtures.nonEmpty, "expected kyoTastyFixtures classpath subset to be non-empty")
        assert(
            (TestClasspaths.kyoTasty ++ TestClasspaths.kyoData ++ TestClasspaths.kyoTastyFixtures).forall(!_.endsWith("-tests.jar")),
            s"expected main artifacts only, got: ${TestClasspaths.standard}"
        )
        succeed
    }

    "soft-fail mode surfaces a diagnostic error for non-existent paths" in {
        val nonExistent = Seq("/no/such/path/does-not-exist.jar")
        Abort.run[TastyError](TestClasspaths.withClasspath(nonExistent)(Tasty.classpath)).map {
            case Result.Success(classpath) =>
                // Some implementations accumulate the error in classpath.errors rather than aborting.
                assert(
                    classpath.errors.nonEmpty,
                    "Expected either an Abort or classpath.errors to be non-empty for a non-existent path"
                )
            case Result.Failure(e) =>
                // Other implementations (the current one) abort immediately with FileNotFound.
                assert(
                    e.toString.toLowerCase.contains("not found") || e.toString.toLowerCase.contains("notfound"),
                    s"Expected 'not found' in error message, got: $e"
                )
            case Result.Panic(t) =>
                fail(s"Unexpected panic: ${t.getMessage}")
        }
    }

    "withClasspath loads successfully on two consecutive invocations" in {
        val roots = TestClasspaths.standard
        TestClasspaths.withClasspath(roots)(Tasty.classpath).map { classpath1 =>
            assert(classpath1.symbols.length > 0, "first load should produce symbols")
            TestClasspaths.withClasspath(roots)(Tasty.classpath).map { classpath2 =>
                assert(classpath2.symbols.length > 0, "second load should produce symbols")
                succeed
            }
        }
    }

end TestClasspathsTest
