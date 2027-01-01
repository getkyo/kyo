package kyo

import java.lang.invoke.VarHandle

/** Checks that the JS and WebAssembly `VarHandle` shim links against callers compiled with the JDK's view of the class.
  *
  * The compiler resolves `java.*` against the JDK platform API before the classpath (`-release`), so any caller compiled in a run that does
  * not also compile the shim binds to the JDK signature `static void storeStoreFence()`. Test sources always compile in their own run, which
  * makes this suite such a caller on every build: if the shim's return type ever drifts from `void` again, linking the tests fails with
  * "Referring to non-existent method", the same error an incremental build of `Fiber.scala` used to hit.
  */
class VarHandleTest extends kyo.test.Test[Any]:

    "loadLoadFence links and completes" in {
        Sync.defer {
            val result: Unit = VarHandle.loadLoadFence()
            assert(result == ())
        }
    }

    "storeStoreFence links and completes" in {
        Sync.defer {
            val result: Unit = VarHandle.storeStoreFence()
            assert(result == ())
        }
    }

end VarHandleTest
