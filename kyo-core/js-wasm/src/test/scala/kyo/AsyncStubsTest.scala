package kyo

import java.util.concurrent.locks.LockSupport

/** Checks that the JS and WebAssembly `LockSupport` shim links against callers compiled with the JDK's view of the class, and that it
  * refuses to block.
  *
  * The compiler resolves `java.*` against the JDK platform API before the classpath (`-release`), so any caller compiled in a run that does
  * not also compile the shim binds to the JDK signature `static void parkNanos(Object, long)`. Test sources always compile in their own run,
  * which makes this suite such a caller on every build: a shim whose return type differs from `void` fails to link here, the same error an
  * incremental build of `IOPromise.scala` used to hit. Blocking a thread is impossible on these platforms, so every call must throw.
  */
class AsyncStubsTest extends kyo.test.Test[Any]:

    "park throws UnsupportedOperationException" in {
        Sync.defer {
            val result = Result.catching[UnsupportedOperationException](LockSupport.park(new Object))
            assert(result.isFailure)
        }
    }

    "parkNanos throws UnsupportedOperationException" in {
        Sync.defer {
            val result = Result.catching[UnsupportedOperationException](LockSupport.parkNanos(new Object, 0L))
            assert(result.isFailure)
        }
    }

    "unpark throws UnsupportedOperationException" in {
        Sync.defer {
            val result = Result.catching[UnsupportedOperationException](LockSupport.unpark(Thread.currentThread()))
            assert(result.isFailure)
        }
    }

end AsyncStubsTest
