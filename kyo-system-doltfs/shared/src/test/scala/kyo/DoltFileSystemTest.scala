package kyo

import kyo.internal.doltlite.DoltLiteEngineProbe

/** The version-control behaviour of the filesystem: branching, committing, diffing and merging through ordinary `Path`
  * code. Filesystem correctness itself is settled by `DoltFileSystemConformanceTest`, so nothing here re-checks that a
  * write can be read back.
  *
  * Every leaf drives a single connection over `:memory:`, without which that name means one database per connection.
  */
class DoltFileSystemTest extends Test:

    private def withFiles[A](f: (Dolt, DoltFileSystem) => A < (Async & Abort[SqlException | FileSystemException] & Scope & DB))(
        using Frame
    ): A < (Async & Abort[SqlException | FileSystemException]) =
        // Cancelled where the engine is not published, rather than reporting a declared absence as a defect.
        assume(DoltLiteEngineProbe.available, "the DoltLite engine is not published for this platform")
        Scope.run {
            SqlClient.init("doltlite://:memory:", SqlConfig(maxConnections = 1)).map { client =>
                DB.run(client) {
                    Dolt.use(dolt => DoltFileSystem.init(dolt).map(files => f(dolt, files)))
                }
            }
        }
    end withFiles

    private val options = Path.WriteOptions()

    "a file written through Path is a row the tree can commit" in {
        withFiles { (dolt, files) =>
            val conf = Path("etc", "app.conf")
            for
                _      <- files.write(conf, "mode = live", options)
                commit <- dolt.commit("add app.conf")
                log    <- dolt.log()
            yield
                assert(log.nonEmpty && log.head.hash == commit.hash, s"the commit is not at the head: $log")
                assert(commit.message == "add app.conf", s"got ${commit.message}")
            end for
        }
    }

    "a branch gives the same path two different contents" in {
        withFiles { (dolt, files) =>
            val conf = Path("etc", "app.conf")
            for
                _       <- files.write(conf, "mode = live", options)
                _       <- dolt.commit("baseline")
                _       <- dolt.createBranch("draft")
                onDraft <- dolt.onBranch("draft") {
                    files.write(conf, "mode = draft", options)
                        .andThen(dolt.commit("switch to draft"))
                        .andThen(files.read(conf))
                }
                onMain <- files.read(conf)
            yield
                assert(onDraft == "mode = draft", s"on the branch, got $onDraft")
                assert(onMain == "mode = live", s"back on main, got $onMain")
            end for
        }
    }

    "a diff reports which files a branch changed, and how" in {
        withFiles { (dolt, files) =>
            for
                _ <- files.write(Path("etc", "kept.conf"), "same", options)
                _ <- files.write(Path("etc", "edited.conf"), "before", options)
                _ <- dolt.commit("baseline")
                _ <- dolt.createBranch("work")
                _ <- dolt.onBranch("work") {
                    files.write(Path("etc", "edited.conf"), "after", options)
                        .andThen(files.write(Path("etc", "added.conf"), "new", options))
                        .andThen(dolt.commit("edit and add"))
                }
                changed <- dolt.diff(Dolt.Ref.Branch("main"), Dolt.Ref.Branch("work"), "vfs_node")
                // A diff row carries the changed row itself; `to_path` is absent only for a removal.
                landed <- Kyo.foreach(changed)(_.row.decode[Maybe[String]]("to_path"))
            yield
                val paths = landed.flatMap(p => p.fold(Chunk.empty[String])(Chunk(_)))
                assert(
                    paths.exists(_.contains("edited.conf")),
                    s"edited file missing from the diff: $paths"
                )
                assert(paths.exists(_.contains("added.conf")), s"added file missing from the diff: $paths")
                assert(!paths.exists(_.contains("kept.conf")), s"unchanged file present in the diff: $paths")
        }
    }

    "a merge brings another branch's files onto this one" in {
        withFiles { (dolt, files) =>
            val added = Path("etc", "from-branch.conf")
            for
                _      <- files.write(Path("etc", "base.conf"), "base", options)
                _      <- dolt.commit("baseline")
                _      <- dolt.createBranch("feature")
                _      <- dolt.onBranch("feature")(files.write(added, "feature value", options).andThen(dolt.commit("add a file")))
                before <- files.exists(added)
                _      <- dolt.merge(Dolt.Ref.Branch("feature"))
                after  <- files.exists(added)
                value  <- files.read(added)
            yield
                assert(!before, "the branch's file was visible on main before the merge")
                assert(after, "the branch's file is missing from main after the merge")
                assert(value == "feature value", s"got $value")
            end for
        }
    }

    "a directory tree round-trips through a commit with its structure intact" in {
        withFiles { (dolt, files) =>
            for
                _       <- files.write(Path("src", "main", "a.txt"), "a", options)
                _       <- files.write(Path("src", "main", "b.txt"), "b", options)
                _       <- files.write(Path("src", "test", "c.txt"), "c", options)
                _       <- dolt.commit("a tree")
                listing <- files.list(Path("src"))
                mainDir <- files.list(Path("src", "main"))
                isDir   <- files.isDirectory(Path("src", "main"))
            yield
                assert(listing.map(_.toString).size == 2, s"expected two subdirectories, got $listing")
                assert(mainDir.size == 2, s"expected two files, got $mainDir")
                assert(isDir, "an intermediate directory did not report as one")
        }
    }

    "a large file reads back byte for byte, including a positioned read at its end" in {
        withFiles { (_, files) =>
            // Comfortably past any buffer the hex slicing path might round to, and not a round number.
            val size    = 132306
            val content = Span.fromUnsafe(Array.tabulate(size)(i => (i % 251).toByte))
            val path    = Path("data", "large.bin")
            for
                _      <- files.writeBytes(path, content, options)
                back   <- files.readBytes(path)
                tail   <- Scope.run(files.openReadChannel(path).map(_.readAt(size - 10L, 10)))
                length <- files.size(path)
            yield
                assert(length == size.toLong, s"recorded size is $length, wrote $size")
                assert(back.is(content), "content did not survive the round trip")
                assert(tail.is(content.slice(size - 10, size)), "a positioned read at the end returned the wrong bytes")
            end for
        }
    }

    "content that is not valid UTF-8 survives writing, reading and a positioned read" in {
        withFiles { (_, files) =>
            // The case a text-flavoured path corrupts rather than refuses: an embedded NUL, a lone 0xFF and
            // 0xFE, and a truncated multi-byte sequence. Slicing goes through hex precisely so these survive.
            val content = Span.fromUnsafe(
                Array[Byte](0x41, 0x00, 0xff.toByte, 0xfe.toByte, 0x42, 0x80.toByte, 0x43, 0x00, 0x44, 0xc3.toByte)
            )
            val path = Path("data", "binary.bin")
            for
                _     <- files.writeBytes(path, content, options)
                back  <- files.readBytes(path)
                slice <- Scope.run(files.openReadChannel(path).map(_.readAt(2L, 4)))
                _     <- Scope.run(files.openWrite(path, append = false, options).map { h =>
                    Sync.Unsafe.defer(h.close())
                })
            yield
                assert(back.is(content), "binary content did not survive the round trip")
                assert(slice.is(content.slice(2, 6)), "a positioned read into binary returned the wrong bytes")
            end for
        }
    }

    "an abandoned write handle leaves no entry behind" in {
        withFiles { (_, files) =>
            val path = Path("tmp", "abandoned.bin")
            for
                handle <- files.openWrite(path, append = false, options)
                _      <- Sync.Unsafe.defer(handle.close()) // closed without finish, so the partial entry is forfeit
                // The removal is queued rather than immediate, so this read is the operation that drains it.
                exists <- files.exists(path)
            yield assert(!exists, "a write handle closed without finishing left its entry behind")
            end for
        }
    }

    "a write through a linked directory lands in the directory the link names" in {
        withFiles { (_, files) =>
            val real = Path("data", "real")
            val link = Path("data", "current")
            for
                _       <- files.mkDir(real)
                _       <- files.symlink(link, real)
                _       <- files.write(link / "value.txt", "through the link", options)
                direct  <- files.read(real / "value.txt")
                through <- files.read(link / "value.txt")
                entries <- files.list(Path("data"))
            yield
                assert(direct == "through the link", s"the write did not reach the linked directory: $direct")
                assert(through == "through the link")
                assert(entries.toSet == Set(real, link), s"the write created an entry beside the link: $entries")
            end for
        }
    }

    "a write to a link to a file writes the file and keeps the link" in {
        withFiles { (_, files) =>
            val file = Path("conf", "live.conf")
            val link = Path("conf", "current.conf")
            for
                _      <- files.write(file, "before", options)
                _      <- files.symlink(link, file)
                _      <- files.write(link, "after", options)
                _      <- files.append(link, "!", options)
                _      <- files.truncate(link, 4L)
                isLink <- files.isSymbolicLink(link)
                value  <- files.read(file)
            yield
                assert(isLink, "the write replaced the link with a file")
                assert(value == "afte", s"the writes did not reach the linked file: $value")
            end for
        }
    }

    "moving or copying an entry onto itself keeps it" in {
        withFiles { (_, files) =>
            val file    = Path("conf", "self.conf")
            val replace = Path.MoveOptions(replace = Path.Replace.Existing)
            for
                _     <- files.write(file, "kept", options)
                _     <- files.move(file, file, replace)
                _     <- files.copy(file, file, Path.CopyOptions(replace = Path.Replace.Existing))
                value <- files.read(file)
            yield assert(value == "kept", s"the entry was lost: $value")
            end for
        }
    }

    "a channel beneath a regular file is refused and leaves the file unchanged" in {
        withFiles { (_, files) =>
            val file  = Path("conf", "file.conf")
            val child = file / "child.bin"
            for
                _     <- files.write(file, "kept", options)
                write <- Abort.run[FileSystemException](Scope.run(files.openWriteChannel(child, FileSystem.WriteOpen.Create).unit))
                both  <- Abort.run[FileSystemException](Scope.run(files.openReadWriteChannel(child, FileSystem.WriteOpen.CreateNew).unit))
                value <- files.read(file)
            yield
                assert(write == Result.fail(FileNotADirectoryException(child)), s"write channel result: $write")
                assert(both == Result.fail(FileNotADirectoryException(child)), s"read-write channel result: $both")
                assert(value == "kept", s"the file changed: $value")
            end for
        }
    }

    "a durable replacement of a link fails and leaves the link and its target alone" in {
        withFiles { (_, files) =>
            val target = Path("etc", "live.conf")
            val link   = Path("etc", "current.conf")
            for
                _       <- files.write(target, "mode = live", options)
                _       <- files.symlink(link, target)
                result  <- Abort.run[FileSystemException](files.durableReplace(link, Span(1.toByte, 2.toByte)))
                isLink  <- files.isSymbolicLink(link)
                through <- files.read(link)
                entries <- files.list(Path("etc"))
            yield
                result match
                    case Result.Failure(FileIOException(path, FileSystemOperation.Channel, cause)) =>
                        assert(path == link)
                        assert(cause.getMessage == s"Durable replacement needs an absent target or a regular file: $link")
                    case other => fail(s"Expected a regular-file failure, got $other")
                end match
                assert(isLink, "the link did not survive a refused replacement")
                assert(through == "mode = live", s"the link's target changed: $through")
                assert(entries.toSet == Set(target, link), s"an entry was left behind: $entries")
            end for
        }
    }

    "the tree is queryable as ordinary SQL" in {
        withFiles { (dolt, files) =>
            for
                _    <- files.write(Path("etc", "a.conf"), "aaa", options)
                _    <- files.write(Path("etc", "b.conf"), "bbbbbb", options)
                rows <- dolt.query("SELECT path, size_bytes FROM vfs_node WHERE kind = 'file' ORDER BY path")
            yield assert(rows.size == 2, s"expected two files, got ${rows.size}")
        }
    }

end DoltFileSystemTest
