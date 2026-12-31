package kyo.internal

import java.nio.file.Files
import java.nio.file.Path as JPath
import kyo.*

/** No system shows the absence on demand, so each lookup here is told when to miss and the tests hold on every system. */
class ReplacesInFlightTest extends kyo.test.Test[Any]:

    // Unsafe: the tracker and the host operations under test belong to the unsafe tier.
    import AllowUnsafe.embrace.danger
    private val missed: Boolean => Boolean = found => !found

    private def withDirectory[A, S](f: JPath => A < S)(using Frame): A < (S & Sync & Scope & Abort[FileSystemException]) =
        Path.run(Path.tempDir("kyo-replaces")).map(dir => f(java.nio.file.Paths.get(dir.unsafe.show).toRealPath()))

    /** Looks up `path` while `target` is replaced. The first attempt misses, any later one finds the file.
      * Answers the result and the number of attempts.
      */
    private def lookupDuring(path: JPath, target: JPath)(using AllowUnsafe): (Boolean, Int) =
        val replaces = ReplacesInFlight.init()
        var attempts = 0
        val found    = replaces.lookup(path) {
            attempts += 1
            if attempts == 1 then discard(replaces.replace(target.resolveSibling("source"), target)(true)(missed))
            attempts > 1
        }(missed)
        (found, attempts)
    end lookupDuring

    "a miss while no replacement runs is returned at once" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val replaces = ReplacesInFlight.init()
                discard(replaces.replace(dir.resolve("source"), dir.resolve("target"))(true)(missed))
                var attempts = 0
                val found    = replaces.lookup(dir.resolve("target")) {
                    attempts += 1
                    false
                }(missed)
                assert(!found)
                assert(attempts == 1)
            }
        }
    }

    "a miss that a finished replacement overlapped is looked up again" in {
        withDirectory { dir =>
            Sync.Unsafe.defer(assert(lookupDuring(dir.resolve("target"), dir.resolve("target")) == (true, 2)))
        }
    }

    "a miss during a replacement of another file is returned at once" in {
        withDirectory { dir =>
            Sync.Unsafe.defer(assert(lookupDuring(dir.resolve("absent"), dir.resolve("target")) == (false, 1)))
        }
    }

    "a miss does not follow replacements that begin after it" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val replaces     = ReplacesInFlight.init()
                def replaceOther = discard(replaces.replace(dir.resolve("source"), dir.resolve("other"))(true)(missed))
                var attempts     = 0
                var examined     = 0
                val found        = replaces.settle { () =>
                    attempts += 1
                    replaceOther
                    (false, Absent)
                } { (_, _) =>
                    // One more begins whenever one is examined, as under a constant stream of them.
                    examined += 1
                    if examined > 100 then throw IllegalStateException("followed later replacements")
                    replaceOther
                    false
                }
                assert(!found)
                assert(attempts == 1)
                assert(examined == 1)
            }
        }
    }

    "a lookup that keeps missing while its file is replaced over and over gives up" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val replaces = ReplacesInFlight.init()
                var attempts = 0
                val found    = replaces.lookup(dir.resolve("target")) {
                    attempts += 1
                    if attempts > 100 then throw IllegalStateException("never gave up")
                    discard(replaces.replace(dir.resolve("source"), dir.resolve("target"))(true)(missed))
                    false
                }(missed)
                assert(!found)
                assert(attempts == 11)
            }
        }
    }

    "a move that fails during another replacement of its source or target is made again" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {

                /** Moves "source" to "target". The first attempt fails while `replaced` is replaced. */
                def move(replaced: String): (Boolean, Int) =
                    val replaces = ReplacesInFlight.init()
                    var attempts = 0
                    val moved    = replaces.replace(dir.resolve("source"), dir.resolve("target")) {
                        attempts += 1
                        if attempts == 1 then
                            discard(replaces.replace(dir.resolve("another"), dir.resolve(replaced))(true)(missed))
                        attempts > 1
                    }(missed)
                    (moved, attempts)
                end move
                assert(move("source") == (true, 2))
                assert(move("target") == (true, 2))
                assert(move("other") == (false, 1))
            }
        }
    }

    "a miss waits for the replacement that is still running" in {
        withDirectory { dir =>
            for
                replaces <- Sync.Unsafe.defer(ReplacesInFlight.init())
                running  <- Latch.init(1)
                looked   <- Latch.init(1)
                replaced <- AtomicBoolean.init(false)
                mover    <- Fiber.init {
                    Sync.Unsafe.defer {
                        replaces.replace(dir.resolve("source"), dir.resolve("target")) {
                            running.unsafe.release()
                            while looked.unsafe.pending() > 0 do Thread.`yield`()
                            replaced.unsafe.set(true)
                            true
                        }(missed)
                    }
                }
                _     <- running.await
                found <- Sync.Unsafe.defer {
                    replaces.lookup(dir.resolve("target")) {
                        val present = replaced.unsafe.get()
                        looked.unsafe.release()
                        present
                    }(missed)
                }
                _ <- mover.get
            yield assert(found)
        }
    }

    "an older replacement that still runs does not hide a later one that ended" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val replaces             = ReplacesInFlight.init()
                var attempts             = 0
                def lookup(name: String) =
                    replaces.lookup(dir.resolve(name)) {
                        attempts += 1
                        if attempts == 1 then discard(replaces.replace(dir.resolve("b"), dir.resolve("second"))(true)(missed))
                        attempts > 1 && name == "second"
                    }(missed)
                val found = replaces.replace(dir.resolve("a"), dir.resolve("first")) {
                    val second = lookup("second")
                    // It ended before this lookup began, so this miss is genuine although "first" still runs.
                    val before = attempts
                    val again  = replaces.lookup(dir.resolve("second")) {
                        attempts += 1
                        false
                    }(missed)
                    second && !again && attempts == before + 1
                }(missed)
                assert(found)
                assert(attempts == 3)
            }
        }
    }

    "a replacement whose own source is missing does not wait for itself" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                var attempts = 0
                val moved    = ReplacesInFlight.init().replace(dir.resolve("same"), dir.resolve("same")) {
                    attempts += 1
                    false
                }(missed)
                assert(!moved)
                assert(attempts == 1)
            }
        }
    }

    "a replacement that throws still ends" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val replaces = ReplacesInFlight.init()
                val failed   = Result.catching[IllegalStateException] {
                    replaces.replace(dir.resolve("source"), dir.resolve("target"))(throw IllegalStateException("refused"))(missed)
                }
                assert(failed.isFailure)
                // Were it still running, this lookup would never return.
                assert(!replaces.lookup(dir.resolve("target"))(false)(missed))
            }
        }
    }

    "a listing that leaves out a file being replaced is taken again" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {

                /** Lists `directory` while `target` is replaced. Only the second listing shows it. */
                def listed(directory: JPath, target: JPath): (Chunk[String], Int) =
                    val replaces = ReplacesInFlight.init()
                    var attempts = 0
                    val entries  = replaces.list(directory) {
                        attempts += 1
                        if attempts == 1 then
                            discard(replaces.replace(dir.resolve("source"), target)(true)(missed))
                            Chunk(directory.resolve("other"))
                        else Chunk(directory.resolve("other"), target)
                        end if
                    }
                    (entries.map(_.getFileName.toString), attempts)
                end listed
                val below = Files.createDirectory(dir.resolve("below"))
                assert(listed(dir, dir.resolve("target")) == (Chunk("other", "target"), 2))
                assert(listed(dir, dir.resolve("other")) == (Chunk("other"), 1))
                assert(listed(dir, below.resolve("target")) == (Chunk("other"), 1))
            }
        }
    }

    "a lookup is matched by the file it names, not by its spelling" in {
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val real   = Files.createDirectory(dir.resolve("real"))
                val target = real.resolve("target")
                assert(ReplacesInFlight.reaches(real.resolve("TARGET"), target))
                assert(ReplacesInFlight.reaches(real.resolve("..").resolve("real").resolve("target"), target))
                assert(!ReplacesInFlight.reaches(dir.resolve("target"), target))
                assert(!ReplacesInFlight.reaches(real, target))
                val working = java.nio.file.Paths.get("").toAbsolutePath
                assert(ReplacesInFlight.reaches(java.nio.file.Paths.get("target"), working.resolve("target")))
            }
        }
    }

    "a lookup through links is matched by the file they lead to" in {
        assume(!Platform.isWindows, "creating a symbolic link needs a privilege on Windows")
        withDirectory { dir =>
            Sync.Unsafe.defer {
                val real   = Files.createDirectory(dir.resolve("real"))
                val target = real.resolve("target")
                val folder = Files.createSymbolicLink(dir.resolve("folder"), java.nio.file.Paths.get("real"))
                val file   = Files.createSymbolicLink(dir.resolve("file"), java.nio.file.Paths.get("folder/target"))
                assert(ReplacesInFlight.reaches(folder.resolve("target"), target))
                assert(ReplacesInFlight.reaches(target, folder.resolve("target")))
                // The replaced name is missing, so the link to it dangles.
                assert(ReplacesInFlight.reaches(file, target))
                // Replacing the link itself also interrupts a lookup that goes through it.
                assert(ReplacesInFlight.reaches(folder.resolve("target"), folder))
                val loop = Files.createSymbolicLink(dir.resolve("loop"), java.nio.file.Paths.get("loop"))
                assert(!ReplacesInFlight.reaches(loop, target))
            }
        }
    }

    "no host lookup sees the target of a running replacement as absent" in {
        assume(Platform.isWindows, "other systems replace a file in one step, so their lookups do not wait")
        withDirectory { dir =>
            val target  = dir.resolve("target")
            val copied  = new NioPathUnsafe(dir.resolve("copy")).safe
            val lookups = Chunk[(String, Path.Unsafe => Result[Any, Boolean])](
                "exists"        -> (_.exists()),
                "isRegularFile" -> (path => Result.succeed(path.isRegularFile())),
                "read"          -> (_.read().map(_ == "content")),
                "readBytes"     -> (_.readBytes().map(_.size == 7)),
                "size"          -> (_.size().map(_ == 7L)),
                "realPath"      -> (_.realPath().map(_ => true)),
                "list"          -> (_ => new NioPathUnsafe(dir).list().map(_.exists(_ == new NioPathUnsafe(target).safe))),
                "copy"          -> (_.copy(copied, Path.CopyOptions(replace = Path.Replace.Existing)).map(_ => true))
            )
            Kyo.foreachDiscard(lookups) { (name, lookup) =>
                for
                    _ <- Sync.Unsafe.defer {
                        discard(Files.writeString(target, "content"))
                        discard(Files.writeString(dir.resolve("source"), "content"))
                    }
                    absent  <- Latch.init(1)
                    started <- Latch.init(1)
                    mover   <- Fiber.init {
                        Sync.Unsafe.defer {
                            ReplacesInFlight.host.replace(dir.resolve("source"), target) {
                                Files.delete(target)
                                absent.unsafe.release()
                                while started.unsafe.pending() > 0 do Thread.`yield`()
                                // Only gives the lookup time to miss, which takes a copy longest. One that is slower finds
                                // the file, and passes too.
                                (1 to 1000000).foreach(_ => Thread.`yield`())
                                discard(Files.move(dir.resolve("source"), target))
                                true
                            }(missed)
                        }
                    }
                    _     <- absent.await
                    _     <- started.release
                    found <- Sync.Unsafe.defer(lookup(new NioPathUnsafe(target)))
                    _     <- mover.get
                yield assert(found == Result.succeed(true), name)
            }
        }
    }

end ReplacesInFlightTest
