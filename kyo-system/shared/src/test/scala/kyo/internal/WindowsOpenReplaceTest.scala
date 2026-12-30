package kyo.internal

import kyo.*

class WindowsOpenReplaceTest extends kyo.test.Test[Any]:

    private def held[A](use: (Path, Path, Path.ReadChannel[Sync]) => A < (Sync & Async & Scope & Abort[FileSystemException]))(using
        Frame
    ): A < (Async & Scope & Abort[FileSystemException]) =
        Path.run(Path.tempDir("kyo-open-replace")).map { root =>
            val source = root / "source.txt"
            val target = root / "target.txt"
            Path.run(source.write("new")).andThen(Path.run(target.write("old"))).andThen {
                FileSystem.host.openReadChannel(target).map(use(source, target, _))
            }
        }

    private def text(bytes: Span[Byte]): String = new String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8)

    "replaces a file a channel holds open on Windows and changes nothing elsewhere" in {
        held { (source, target, channel) =>
            for
                // Unsafe: calls the host helper directly, outside the move that normally reaches it.
                replaced   <- Sync.Unsafe.defer(WindowsOpenReplace.replace(source.toString, target.toString))
                content    <- Path.run(target.read)
                sourceLeft <- Path.run(source.exists)
                opened     <- channel.readAt(0L, 16)
            yield
                assert(replaced == Platform.isWindows)
                assert(content == (if Platform.isWindows then "new" else "old"))
                assert(sourceLeft == !Platform.isWindows)
                assert(text(opened) == "old", "the open channel did not keep the file it opened")
        }
    }

    "tries a refused rename again, but not forever, and no other failure" in {
        def outcome(errors: Int*): (Boolean, Int) =
            var calls    = 0
            val accepted = WindowsOpenReplace.untilAccepted { () =>
                calls += 1
                errors(math.min(calls, errors.size) - 1)
            }
            (accepted, calls)
        end outcome
        assert(outcome(0) == (true, 1))
        assert(outcome(5, 5, 0) == (true, 3))
        assert(outcome(5) == (false, 10))
        assert(outcome(32) == (false, 1))
        assert(outcome(5, 2) == (false, 2))
    }

    "a replacing move replaces a file a channel holds open" in {
        Kyo.foreachDiscard(Chunk(Path.Atomicity.Required, Path.Atomicity.Allowed)) { atomicity =>
            Scope.run {
                held { (source, target, channel) =>
                    for
                        _       <- Path.run(source.move(target, Path.MoveOptions(replace = Path.Replace.Existing, atomicity = atomicity)))
                        content <- Path.run(target.read)
                        opened  <- channel.readAt(0L, 16)
                    yield
                        assert(content == "new", s"$atomicity move left the old content")
                        assert(text(opened) == "old", s"$atomicity move changed the open channel's file")
                }
            }
        }
    }

    "a name that is not valid text is never passed to the system" in {
        // Unsafe: calls the host helper directly.
        Sync.Unsafe.defer(assert(!WindowsOpenReplace.replace("source\ud800", "target")))
    }

end WindowsOpenReplaceTest
