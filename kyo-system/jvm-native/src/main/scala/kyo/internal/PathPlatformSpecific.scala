package kyo.internal

import java.io.InterruptedIOException
import java.io.IOException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.CopyOption
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kyo.*
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*

/** Concrete `Path.Unsafe` implementation backed by `java.nio.file.Path`. Used on both JVM and Scala Native. */
final private[kyo] class NioPathUnsafe(val jpath: java.nio.file.Path) extends Path.Unsafe:

    // --- Pure accessors ---

    def parts: Chunk[String] =
        if !jpath.isAbsolute && jpath.getNameCount == 1 && jpath.getName(0).toString.isEmpty then
            Chunk.empty // Path.of("") is the current-directory empty path
        else if jpath.isAbsolute then
            // The leading segment encodes the filesystem root: "" for a POSIX root ("/")
            // and the drive designator (e.g. "C:") for a Windows drive root ("C:\"). Carrying
            // the drive here is what lets parts -> make round-trip without dropping the volume,
            // which otherwise re-anchors the path to the process working directory's drive.
            val root        = jpath.getRoot
            val rootSegment =
                if root == null then ""
                else root.toString.replace('\\', '/').stripSuffix("/")
            Chunk.from(rootSegment +: (0 until jpath.getNameCount).map(jpath.getName(_).toString))
        else
            Chunk.from((0 until jpath.getNameCount).map(jpath.getName(_).toString))
        end if
    end parts

    def show: String        = jpath.toString.replace('\\', '/')
    def isAbsolute: Boolean = jpath.isAbsolute || parts.headOption.contains("")

    private[kyo] def hostPath: Maybe[String] =
        if !(jpath.getFileSystem eq java.nio.file.FileSystems.getDefault) then Absent
        else
            val value = jpath.toString
            try
                // NIO can retain filename bytes that its display string cannot represent.
                // Shared reconstruction also treats literal POSIX backslashes as separators.
                if java.nio.file.Paths.get(value).equals(jpath) && Path(value).unsafe.equals(this) then Present(value)
                else Absent
            catch case _: InvalidPathException => Absent
            end try

    override def equals(other: Any): Boolean = other match
        case that: NioPathUnsafe => this.jpath.equals(that.jpath)
        case _                   => false

    override def hashCode(): Int = jpath.hashCode()

    override private[kyo] def syncDirectory()(using Frame, AllowUnsafe): Result[FileWriteException, Unit] =
        settled {
            try
                val directory  = if jpath.toString.isEmpty then java.nio.file.Paths.get(".") else jpath
                val attributes = Files.readAttributes(directory, classOf[BasicFileAttributes])
                if !attributes.isDirectory then Result.fail(FileNotADirectoryException(safe))
                else
                    NioDirectorySyncPlatform.sync(directory)
                    Result.unit
                end if
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
                case e: IOException if NioExceptionBoundary.isFileNotFound(e) =>
                    // NIO can collapse ENOTDIR into NoSuchFileException. Inspect the existing ancestor
                    // on this failure path to preserve the directory operation's precise error.
                    @scala.annotation.tailrec
                    def hasFileAncestor(parent: Maybe[java.nio.file.Path]): Boolean = parent match
                        case Present(path) =>
                            if Files.exists(path) then !Files.isDirectory(path)
                            else hasFileAncestor(Maybe(path.getParent))
                        case Absent => false
                    if hasFileAncestor(Maybe(jpath.getParent)) then Result.fail(FileNotADirectoryException(safe))
                    else Result.fail(FileNotFoundException(safe))
                case e: IOException if NioExceptionBoundary.isNotDirectory(e) => Result.fail(FileNotADirectoryException(safe))
                case e: AccessDeniedException                                 => Result.fail(FileAccessDeniedException(safe))
                case e: InvalidPathException => Result.fail(FileInvalidPathException(e.getInput, FileSystemOperation.SyncDirectory))
                case e: IOException          => Result.fail(FileIOException(safe, FileSystemOperation.SyncDirectory, e))
                case e: Throwable            => Result.panic(e)
        }

    // --- Inspection ---

    def exists()(using AllowUnsafe, Frame): Result[FileInvalidPathException | FileAccessDeniedException | FileIOException, Boolean] =
        exists(followLinks = true)

    def exists(followLinks: Boolean)(using
        AllowUnsafe,
        Frame
    )
        : Result[FileInvalidPathException | FileAccessDeniedException | FileIOException, Boolean] =
        settledBy {
            try
                val options = if followLinks then Array.empty[LinkOption] else Array(LinkOption.NOFOLLOW_LINKS)
                discard(Files.readAttributes(jpath, classOf[BasicFileAttributes], options*))
                Result.succeed(true)
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
                case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.succeed(false)
                case _: NotDirectoryException                                 => Result.succeed(false)
                case e: AccessDeniedException                                 => Result.fail(FileAccessDeniedException(safe))
                case e: IOException          => Result.fail(FileIOException(safe, FileSystemOperation.Exists, e))
                case e: InvalidPathException => Result.fail(FileInvalidPathException(e.getInput, FileSystemOperation.Exists))
                case e: Throwable            => Result.panic(e)
        }(result => result == Result.succeed(false) || isMissed(result))

    def isDirectory()(using AllowUnsafe): Boolean    = attributes().exists(_.isDirectory)
    def isRegularFile()(using AllowUnsafe): Boolean  = attributes().exists(_.isRegularFile)
    def isSymbolicLink()(using AllowUnsafe): Boolean = attributes(LinkOption.NOFOLLOW_LINKS).exists(_.isSymbolicLink)

    def realPath()(using
        AllowUnsafe,
        Frame
    )
        : Result[FileInvalidPathException | FileNotFoundException | FileAccessDeniedException | FileIOException, Path] =
        settled {
            try Result.succeed(Path.of(jpath.toRealPath()))
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
                case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.fail(FileNotFoundException(safe))
                case e: AccessDeniedException                                 => Result.fail(FileAccessDeniedException(safe))
                case e: IOException          => Result.fail(FileIOException(safe, FileSystemOperation.RealPath, e))
                case e: InvalidPathException => Result.fail(FileInvalidPathException(e.getInput, FileSystemOperation.RealPath))
                case e: Throwable            => Result.panic(e)
        }

    // --- Read ---

    def read()(using AllowUnsafe, Frame): Result[FileReadException, String] =
        catchRead(Files.readString(jpath))

    def read(charset: Charset)(using AllowUnsafe, Frame): Result[FileReadException, String] =
        catchRead(Files.readString(jpath, charset))

    def readBytes()(using AllowUnsafe, Frame): Result[FileReadException, Span[Byte]] =
        catchRead(Span.from(Files.readAllBytes(jpath)))

    def readLines()(using AllowUnsafe, Frame): Result[FileReadException, Chunk[String]] =
        catchRead(Chunk.from(Files.readAllLines(jpath).asScala))

    def readLines(charset: Charset)(using AllowUnsafe, Frame): Result[FileReadException, Chunk[String]] =
        catchRead(Chunk.from(Files.readAllLines(jpath, charset).asScala))

    // --- Streaming read handles ---

    def openRead()(using AllowUnsafe, Frame): Result[FileReadException, Path.ReadHandle] =
        catchRead(new NioReadHandle(FileChannel.open(jpath, StandardOpenOption.READ), safe))

    def openReadLines(charset: Charset)(using AllowUnsafe, Frame): Result[FileReadException, Path.LineReadHandle] =
        catchRead(new NioLineReadHandle(Files.newBufferedReader(jpath, charset)))

    def size()(using AllowUnsafe, Frame): Result[FileReadException, Long] =
        catchRead(Files.size(jpath))

    def stat()(using AllowUnsafe, Frame): Result[FileReadException, kyo.Path.PathStat] =
        catchRead {
            val attrs = Files.readAttributes(jpath, classOf[BasicFileAttributes])
            kyo.Path.PathStat(attrs.lastModifiedTime.toMillis, attrs.size)
        }

    private[kyo] def stableIdentity()(using AllowUnsafe, Frame): Result[FileReadException, Maybe[String]] =
        catchRead {
            val attrs      = Files.readAttributes(jpath, classOf[BasicFileAttributes])
            val key        = attrs.fileKey
            val birthNanos = attrs.creationTime.to(TimeUnit.NANOSECONDS)
            // An inode can be reused as soon as an entry is deleted. Its birth time distinguishes
            // that replacement from a rename, which preserves both values. OpenJDK reports a null
            // file key on Windows, where creation time is the stable identity available through
            // BasicFileAttributes.
            if birthNanos == 0L then Absent
            else if key == null then Present(s"birth:$birthNanos")
            else Present(s"key:${key.toString}:$birthNanos")
        }

    // --- Write ---

    def write(value: String, options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.writeString(
                jpath,
                value,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ))
        }

    def writeBytes(value: Span[Byte], options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.write(
                jpath,
                value.toArray,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ))
        }

    def writeLines(value: Chunk[String], options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.write(
                jpath,
                value.toSeq.asJava,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ))
        }

    def append(value: String, options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.writeString(jpath, value, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE))
        }

    def appendBytes(value: Span[Byte], options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.write(jpath, value.toArray, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE))
        }

    def appendLines(value: Chunk[String], options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            discard(Files.write(
                jpath,
                value.toSeq.asJava,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
                StandardOpenOption.WRITE
            ))
        }

    def truncate(size: Long)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            val ch = FileChannel.open(jpath, StandardOpenOption.WRITE)
            try discard(ch.truncate(size))
            finally ch.close()
        }

    def setLastModified(epochMs: Long)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        catchWrite {
            import java.nio.file.attribute.FileTime
            discard(Files.setLastModifiedTime(jpath, FileTime.fromMillis(epochMs)))
        }

    // --- Directory / structure ---

    def mkDir()(using AllowUnsafe, Frame): Result[FileStructureException, Unit] =
        catchFs(FileSystemOperation.Create)(discard(Files.createDirectories(jpath)))

    def mkFile()(using AllowUnsafe, Frame): Result[FileStructureException, Unit] =
        catchFs(FileSystemOperation.Create) {
            ensureParent(jpath)
            if !attributes().isDefined then discard(Files.createFile(jpath))
        }

    def list()(using AllowUnsafe, Frame): Result[FileStructureException, Chunk[Path]] =
        catchFs(FileSystemOperation.List) {
            def entries: Chunk[java.nio.file.Path] =
                val jstream = Files.list(jpath)
                try Chunk.from(jstream.iterator().asScala.toList)
                finally jstream.close()
            end entries
            val settledEntries = if Platform.isWindows then ReplacesInFlight.host.list(jpath)(entries) else entries
            settledEntries.map(p => NioPathUnsafe(p).safe)
        }

    def list(glob: Glob, caseSensitivity: Glob.CaseSensitivity)(using AllowUnsafe, Frame): Result[FileStructureException, Chunk[Path]] =
        list().map(_.filter(path => glob.matches(Chunk(path.parts.last), caseSensitivity)))

    def move(to: Path, options: Path.MoveOptions)(using
        AllowUnsafe,
        Frame
    ): Result[FileStructureException, Unit] =
        def attempt(target: java.nio.file.Path): Result[FileStructureException, Unit] =
            try
                if options.createFolders then ensureParentOf(target)
                if options.atomicity == Path.Atomicity.Required then
                    NioAtomicMovePlatform.move(jpath, target, options.replace)
                else
                    if options.replace == Path.Replace.Existing then clearDirectoryTarget(target)
                    val opts = buildMoveOptions(options.replace)
                    discard(Files.move(jpath, target, opts*))
                end if
                Result.succeed(())
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                case e: IOException if options.atomicity == Path.Atomicity.Required && NioExceptionBoundary.isAtomicMoveUnsupported(e) =>
                    Result.fail(FileAtomicMoveUnsupportedException(safe, to))
                case e: InvalidPathException => Result.fail(FileInvalidPathException(e.getInput, FileSystemOperation.Move))
                case e: IOException          => Result.fail(translatePlacement(to, FileSystemOperation.Move, e))
                case e: Throwable            => Result.panic(e)
        Result.catching[InvalidPathException](toNioPath(to))
            .mapFailure(e => FileInvalidPathException(e.getInput, FileSystemOperation.Move))
            .flatMap { target =>
                val replacesInOneStep = options.atomicity == Path.Atomicity.Required && options.replace == Path.Replace.Existing
                if Platform.isWindows && replacesInOneStep then
                    ReplacesInFlight.host.replace(jpath, target)(attempt(target))(isMissed)
                else settled(attempt(target))
                end if
            }
    end move

    def copy(to: Path, options: Path.CopyOptions)(using
        AllowUnsafe,
        Frame
    ): Result[FileStructureException, Unit] =
        settled {
            try
                val target = toNioPath(to)
                if options.createFolders then ensureParentOf(target)
                if options.replace == Path.Replace.Existing then clearDirectoryTarget(target)
                val opts = buildCopyOptions(options)
                discard(Files.copy(jpath, target, opts*))
                Result.unit
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                case e: InvalidPathException => Result.fail(FileInvalidPathException(e.getInput, FileSystemOperation.Copy))
                case e: IOException          => Result.fail(translatePlacement(to, FileSystemOperation.Copy, e))
                case e: Throwable            => Result.panic(e)
        }

    /** Applies the JDK's replacement rule for a directory target, which Scala Native's move and copy do not: a directory
      * with entries refuses the replacement and an empty one is removed first.
      */
    private def clearDirectoryTarget(target: java.nio.file.Path): Unit =
        if Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) then
            val entries  = Files.newDirectoryStream(target)
            val occupied =
                try entries.iterator().hasNext
                finally entries.close()
            if occupied then throw new DirectoryNotEmptyException(target.toString)
            else Files.delete(target)
        end if
    end clearDirectoryTarget

    /** Translates a move or copy failure, naming the target when the target is what refused it. */
    private def translatePlacement(to: Path, operation: FileSystemOperation, e: IOException)(using Frame): FileStructureException =
        e match
            case _: java.nio.file.FileAlreadyExistsException => FileAlreadyExistsException(to)
            case _: DirectoryNotEmptyException               => FileDirectoryNotEmptyException(to)
            case _                                           => translateIoe(safe, operation, e)

    def remove()(using AllowUnsafe, Frame): Result[FileStructureException, Boolean] =
        catchFs(FileSystemOperation.Remove)(settledBy(Files.deleteIfExists(jpath))(!_))

    def removeExisting()(using AllowUnsafe, Frame): Result[FileStructureException, Unit] =
        catchFs(FileSystemOperation.Remove)(Files.delete(jpath))

    def removeAll()(using AllowUnsafe, Frame): Result[FileStructureException, Unit] =
        catchFs(FileSystemOperation.Remove) {
            if attributes().isDefined then
                val visitor = new SimpleFileVisitor[java.nio.file.Path]:
                    override def visitFile(p: java.nio.file.Path, a: BasicFileAttributes): FileVisitResult =
                        Files.delete(p); FileVisitResult.CONTINUE
                    override def postVisitDirectory(p: java.nio.file.Path, e: IOException): FileVisitResult =
                        if e != null then throw e // Re-throw to propagate through Java's FileVisitor API
                        Files.delete(p); FileVisitResult.CONTINUE
                discard(Files.walkFileTree(jpath, visitor))
        }

    // --- Walk handle ---

    def openWalk(maxDepth: Int, followLinks: Boolean)(using AllowUnsafe, Frame): Result[FileStructureException, Path.WalkHandle] =
        val followOpts: Array[FileVisitOption] =
            if followLinks then Array(FileVisitOption.FOLLOW_LINKS) else Array.empty
        catchFs(FileSystemOperation.Walk) {
            val jstream  = Files.walk(jpath, maxDepth, followOpts*)
            val iterator = jstream.iterator()
            new NioWalkHandle(safe, iterator, jstream)
        }
    end openWalk

    // --- Open write handle ---

    def openWrite(append: Boolean, options: Path.WriteOptions)(using AllowUnsafe, Frame): Result[FileWriteException, Path.WriteHandle] =
        catchWrite {
            if options.createFolders then ensureParent(jpath)
            val opts =
                if append then
                    Array(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
                else
                    Array(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)
            new NioWriteHandle(FileChannel.open(jpath, opts*), safe)
        }

    // --- Positioned channel ---

    private def prepareChannelParent(open: FileSystem.WriteOpen)(using Frame, AllowUnsafe): Result[FileStructureException, Unit] =
        if open == FileSystem.WriteOpen.Existing then Result.unit
        else
            // A parent conflict cannot be resolved by choosing a different filename.
            catchFs(FileSystemOperation.Create)(ensureParent(jpath)).mapFailure {
                case _: FileAlreadyExistsException => FileNotADirectoryException(safe)
                case error                         => error
            }

    private def openRawChannel(mode: Path.RawChannelAccess): Path.RawChannel =
        def writeOptions(open: FileSystem.WriteOpen): Array[StandardOpenOption] = open match
            case FileSystem.WriteOpen.Existing => Array(StandardOpenOption.WRITE)
            case FileSystem.WriteOpen.Create   =>
                Array(StandardOpenOption.WRITE, StandardOpenOption.CREATE)
            case FileSystem.WriteOpen.CreateNew =>
                // Exclusive creation is the platform's to guarantee: atomic in the JDK's CREATE_NEW, absent from
                // Scala Native's, which claims the path here instead. See NioExclusiveCreatePlatform.
                NioExclusiveCreatePlatform.claimExclusively(jpath)
        val opts: Array[StandardOpenOption] = mode match
            case Path.RawChannelAccess.Read            => Array(StandardOpenOption.READ)
            case Path.RawChannelAccess.Write(open)     => writeOptions(open)
            case Path.RawChannelAccess.ReadWrite(open) => Array(StandardOpenOption.READ) ++ writeOptions(open)
        new NioRawChannel(FileChannel.open(jpath, opts*), safe)
    end openRawChannel

    def openReadChannelRaw()(using AllowUnsafe, Frame): Result[FileReadException, Path.RawChannel] =
        catchRead(openRawChannel(Path.RawChannelAccess.Read))
    def openWriteChannelRaw(open: FileSystem.WriteOpen)(using
        AllowUnsafe,
        Frame
    ): Result[FileWriteException | FileStructureException, Path.RawChannel] =
        prepareChannelParent(open).flatMap(_ => catchChannelWrite(openRawChannel(Path.RawChannelAccess.Write(open))))
    def openReadWriteChannelRaw(open: FileSystem.WriteOpen)(using
        AllowUnsafe,
        Frame
    ): Result[FileReadException | FileWriteException | FileStructureException, Path.RawChannel] =
        prepareChannelParent(open).flatMap(_ => catchChannelWrite(openRawChannel(Path.RawChannelAccess.ReadWrite(open))))

    // --- Advisory lock ---

    // POSIX advisory locks (fcntl, backing FileChannel.tryLock on Scala Native's javalib) do not
    // exclude the owning process from reacquiring its own lock; a second same-process tryLock
    // simply succeeds instead of throwing OverlappingFileLockException there (unlike the JVM's own
    // in-process FileLockTable). NioPathLockRegistry enforces same-process exclusion explicitly on
    // every platform, mirroring kyo.internal.FileJournalCore's heldRoots registry (kyo-eventlog);
    // the platform tryLock call still provides genuine cross-process exclusion underneath it.
    // The registry key has to name the file, not the route taken to it. Path.make already normalizes
    // away "." and ".." segments, so the remaining way to reach one file under two names is a
    // symbolic link, and an unresolved key gives each name an entry of its own. Two shared claims
    // arriving under different names then open two channels to one file, which the JVM refuses as an
    // overlapping claim: a lock the contract grants, denied.
    //
    // toRealPath resolves links but requires the file to exist. Falling back to the parent's real
    // path plus the file name covers the not-yet-created case, since a link in the ancestry still
    // collapses. When neither resolves, the normalized absolute path is the best name available.
    private def registryKey(using AllowUnsafe): String =
        val absolute = jpath.toAbsolutePath.normalize()
        val resolved =
            settledBy {
                try Present(absolute.toRealPath().toString)
                catch case _: IOException => Absent
            }(_.isEmpty)
        resolved.getOrElse {
            val parent = absolute.getParent
            val name   = absolute.getFileName
            if parent == null || name == null then absolute.toString
            else
                try parent.toRealPath().resolve(name).toString
                catch case _: IOException => absolute.toString
            end if
        }
    end registryKey

    // The claim is taken on a sentinel sibling, never on the data file. POSIX releases every fcntl
    // lock a process holds on a file when the process closes any handle to that file, so a lock on
    // the data file itself evaporates the moment the same process reads or writes it. The sentinel
    // is a file data I/O never opens, which closes that hole by construction. The suffix matches
    // the one the Node backend already claims, so every backend agrees on what is locked, and it
    // hangs off the resolved registry key so two names for one data file still claim one sentinel.
    // The sentinel may outlive the process as an empty artifact; the lock on it dies with the
    // process, so a leftover file is inert.
    private def sentinel(key: String, suffix: String): String = key + suffix

    // Collapses the pending answer onto a failure, which is all a caller that cannot wait can do
    // with it. Callers that can wait take lockAttempt instead.
    def lock(mode: Path.LockMode, sentinelSuffix: String)(using AllowUnsafe, Frame): Result[FileLockException, Path.RawLock] =
        lockAttempt(mode, sentinelSuffix) match
            case Path.LockAttempt.Acquired(raw) => Result.succeed(raw)
            case Path.LockAttempt.Pending       => Result.fail(FileLockUnavailableException(safe))
            case Path.LockAttempt.Failed(error) => error

    override private[kyo] def lockAttempt(mode: Path.LockMode, sentinelSuffix: String)(using AllowUnsafe, Frame): Path.LockAttempt =
        val isExclusive = mode == Path.LockMode.Exclusive
        // The suffix is part of the lock's identity: claims under different suffixes contend on
        // different sentinel files, so the registry keys on the sentinel, not on the data path.
        val key                                                                        = sentinel(registryKey, sentinelSuffix)
        def settled(result: Result[FileLockException, Path.RawLock]): Path.LockAttempt =
            result match
                case Result.Success(raw)   => Path.LockAttempt.Acquired(raw)
                case Result.Failure(error) => Path.LockAttempt.Failed(Result.Failure(error))
                case panic: Result.Panic   => Path.LockAttempt.Failed(panic)
        NioPathLockRegistry.reserve(key, isExclusive) match
            case NioPathLockRegistry.Reservation.Denied         => Path.LockAttempt.Failed(Result.fail(FileLockUnavailableException(safe)))
            case NioPathLockRegistry.Reservation.Pending        => Path.LockAttempt.Pending
            case NioPathLockRegistry.Reservation.SharedExisting =>
                Path.LockAttempt.Acquired(new NioRawLock(key, isExclusive))
            case NioPathLockRegistry.Reservation.First =>
                settled {
                    try
                        val sentinelPath = java.nio.file.Path.of(key)
                        ensureParent(sentinelPath)
                        val ch =
                            FileChannel.open(sentinelPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
                        try
                            val fl =
                                try ch.tryLock(0L, Long.MaxValue, !isExclusive)
                                catch case _: OverlappingFileLockException => null
                            if fl == null then
                                ch.close()
                                NioPathLockRegistry.abort(key)
                                Result.fail(FileLockUnavailableException(safe))
                            else
                                NioPathLockRegistry.install(key, fl, ch)
                                Result.succeed(new NioRawLock(key, isExclusive))
                            end if
                        catch
                            case e: IOException if NioExceptionBoundary.isInterrupted(e) =>
                                discard(Result.catching[Throwable](ch.close()))
                                NioPathLockRegistry.abort(key)
                                Result.panic(e)
                            case e: IOException =>
                                ch.close()
                                NioPathLockRegistry.abort(key)
                                Result.fail(FileIOException(safe, FileSystemOperation.Lock, e))
                        end try
                    catch
                        case e: IOException if NioExceptionBoundary.isInterrupted(e) =>
                            NioPathLockRegistry.abort(key)
                            Result.panic(e)
                        case e: IOException =>
                            NioPathLockRegistry.abort(key)
                            Result.fail(FileIOException(safe, FileSystemOperation.Lock, e))
                        case e: Throwable =>
                            NioPathLockRegistry.abort(key)
                            Result.panic(e)
                    end try
                }
        end match
    end lockAttempt

    // --- Helpers ---

    private def ensureParent(p: java.nio.file.Path): Unit =
        val parent = p.getParent
        if parent != null && !Files.exists(parent) then
            discard(Files.createDirectories(parent))
    end ensureParent

    private def ensureParentOf(target: java.nio.file.Path): Unit =
        val parent = target.getParent
        if parent != null && !Files.exists(parent) then
            discard(Files.createDirectories(parent))
    end ensureParentOf

    private def buildMoveOptions(replace: Path.Replace): Array[CopyOption] =
        val buf = ListBuffer.empty[CopyOption]
        if replace == Path.Replace.Existing then buf += StandardCopyOption.REPLACE_EXISTING
        buf.toArray
    end buildMoveOptions

    private def buildCopyOptions(options: Path.CopyOptions): Array[CopyOption] =
        val buf = ListBuffer.empty[CopyOption]
        if options.replace == Path.Replace.Existing then buf += StandardCopyOption.REPLACE_EXISTING
        if options.copyAttributes then buf += StandardCopyOption.COPY_ATTRIBUTES
        if !options.followLinks then buf += LinkOption.NOFOLLOW_LINKS
        buf.toArray
    end buildCopyOptions

    private def toNioPath(p: Path): java.nio.file.Path =
        p.unsafe match
            case n: NioPathUnsafe => n.jpath
            case other            => java.nio.file.Paths.get(other.show)

    // Exception translation helpers

    private def translateIoe(path: Path, operation: FileSystemOperation, e: IOException)(using Frame): FileStructureException =
        e match
            case _: NoSuchFileException                      => FileNotFoundException(path)
            case _: AccessDeniedException                    => FileAccessDeniedException(path)
            case _: NotDirectoryException                    => FileNotADirectoryException(path)
            case _: java.nio.file.FileAlreadyExistsException => FileAlreadyExistsException(path)
            case _: DirectoryNotEmptyException               => FileDirectoryNotEmptyException(path)
            case _                                           => FileIOException(path, operation, e)

    /** Looks again when a replacement of this file made it look absent or denied. Only Windows shows that. */
    private def settled[E >: FileNotFoundException, A](attempt: => Result[E, A])(using AllowUnsafe): Result[E, A] =
        settledBy(attempt)(isMissed)

    private def isMissed(result: Result[Any, Any]): Boolean =
        result match
            case Result.Failure(_: FileNotFoundException | _: FileAccessDeniedException) => true
            case _                                                                       => false

    private def settledBy[A](attempt: => A)(missed: A => Boolean)(using AllowUnsafe): A =
        if Platform.isWindows then ReplacesInFlight.host.lookup(jpath)(attempt)(missed) else attempt

    /** The attributes of this file, absent when they cannot be read. Unlike the checks in `Files`, which answer false for a
      * file of another kind too, this tells a missing file apart.
      */
    private def attributes(options: LinkOption*)(using AllowUnsafe): Maybe[BasicFileAttributes] =
        settledBy {
            try Present(Files.readAttributes(jpath, classOf[BasicFileAttributes], options*))
            catch case _: IOException => Absent
        }(_.isEmpty)

    private[internal] def catchRead[A](expr: => A)(using Frame, AllowUnsafe): Result[FileReadException, A] = settled {
        try Result.succeed(expr)
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
            case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.fail(FileNotFoundException(safe))
            case e: AccessDeniedException                                 =>
                // On Windows, reading a directory raises AccessDeniedException instead of "Is a directory"
                if java.nio.file.Files.isDirectory(jpath) then Result.fail(FileIsADirectoryException(safe))
                else Result.fail(FileAccessDeniedException(safe))
            case e: IOException if e.getMessage != null && e.getMessage.contains("Is a directory") =>
                Result.fail(FileIsADirectoryException(safe))
            case e: IOException => Result.fail(FileIOException(safe, FileSystemOperation.Read, e))
            case e: Throwable   => Result.panic(e)
    }

    private[internal] def catchWrite[A](expr: => A)(using Frame, AllowUnsafe): Result[FileWriteException, A] = settled {
        try Result.succeed(expr)
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
            case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.fail(FileNotFoundException(safe))
            case e: AccessDeniedException                                 =>
                // On some platforms (Scala Native / macOS), writing to a directory raises
                // AccessDeniedException (EACCES) rather than an IOException with "Is a directory".
                // Detect this case by checking whether the target path is actually a directory.
                if Files.isDirectory(jpath) then Result.fail(FileIsADirectoryException(safe))
                else Result.fail(FileAccessDeniedException(safe))
            case e: IOException if e.getMessage != null && e.getMessage.contains("Is a directory") =>
                Result.fail(FileIsADirectoryException(safe))
            case e: IOException => Result.fail(FileIOException(safe, FileSystemOperation.Write, e))
            case e: Throwable   => Result.panic(e)
    }

    private def catchChannelWrite[A](expr: => A)(using Frame, AllowUnsafe): Result[FileWriteException | FileStructureException, A] =
        settled {
            try Result.succeed(expr)
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
                case e: java.nio.file.FileAlreadyExistsException              => Result.fail(FileAlreadyExistsException(safe))
                case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.fail(FileNotFoundException(safe))
                case e: AccessDeniedException                                 => Result.fail(FileAccessDeniedException(safe))
                case e: IOException => Result.fail(FileIOException(safe, FileSystemOperation.Channel, e))
                case e: Throwable   => Result.panic(e)
        }

    private[internal] def catchFs[A](operation: FileSystemOperation)(expr: => A)(using
        Frame,
        AllowUnsafe
    ): Result[FileStructureException, A] =
        settled {
            try Result.succeed(expr)
            catch
                case e: IOException if NioExceptionBoundary.isInterrupted(e)  => Result.panic(e)
                case e: IOException if NioExceptionBoundary.isFileNotFound(e) => Result.fail(FileNotFoundException(safe))
                case e: AccessDeniedException                                 => Result.fail(FileAccessDeniedException(safe))
                case e: java.nio.file.FileAlreadyExistsException              => Result.fail(FileAlreadyExistsException(safe))
                case e: DirectoryNotEmptyException                            => Result.fail(FileDirectoryNotEmptyException(safe))
                case e: IOException if NioExceptionBoundary.isNotDirectory(e) => Result.fail(FileNotADirectoryException(safe))
                case e: IOException                                           => Result.fail(FileIOException(safe, operation, e))
                case e: Throwable                                             => Result.panic(e)
        }

end NioPathUnsafe

private[kyo] object NioExceptionBoundary:
    private[kyo] def isFileNotFound(exception: IOException): Boolean =
        exception.isInstanceOf[NoSuchFileException]

    private[kyo] def isNotDirectory(exception: IOException): Boolean =
        exception.isInstanceOf[NotDirectoryException]

    private[kyo] def isAtomicMoveUnsupported(exception: IOException): Boolean =
        exception.isInstanceOf[NioAtomicMoveUnsupportedException] ||
            exception.getClass.getName == "java.nio.file.AtomicMoveNotSupportedException"

    private[kyo] def isInterrupted(exception: IOException): Boolean =
        exception.isInstanceOf[InterruptedIOException] || exception.isInstanceOf[ClosedByInterruptException]
end NioExceptionBoundary

final private[kyo] class NioAtomicMoveUnsupportedException extends IOException

/** Concrete write handle backed by a `java.nio.channels.FileChannel`. */
final private[kyo] class NioWriteHandle(channel: FileChannel, path: Path) extends Path.WriteHandle:

    private var finished = false

    def writeBytes(chunk: Chunk[Byte])(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        try
            val arr     = chunk.toArray
            val buf     = java.nio.ByteBuffer.wrap(arr)
            var stalled = false
            // A short write leaves the tail of the buffer unwritten and is retried from the
            // buffer's own cursor. A write taking no bytes ends the loop instead, since the retry
            // would offer the same bytes at the same offset.
            while buf.hasRemaining && !stalled do
                if channel.write(buf) <= 0 then stalled = true
            if stalled then Result.fail(FileWriteStalledException(path, buf.remaining.bytes))
            else Result.unit
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(path, FileSystemOperation.Write, e))
            case e: Throwable                                            => Result.panic(e)

    def writeString(s: String, charset: Charset)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        writeBytes(Chunk.from(s.getBytes(charset)))

    def finish()(using AllowUnsafe): Unit =
        channel.force(true) // fsync: bytes are durable before the logical-completion flag
        finished = true

    def close()(using AllowUnsafe): Unit =
        channel.close()
        if !finished then
            // Unsafe: removes the partially-written file if finish() was never called
            discard(java.nio.file.Files.deleteIfExists(path.unsafe.asInstanceOf[NioPathUnsafe].jpath))
    end close

end NioWriteHandle

/** Concrete positioned raw channel backed by a `java.nio.channels.FileChannel`, using the
  * positioned `read(ByteBuffer, long)`/`write(ByteBuffer, long)` overloads so no call moves
  * the channel's own file-position cursor.
  */
final private[kyo] class NioRawChannel(channel: FileChannel, path: Path) extends Path.RawChannel:

    def readAt(pos: Long, len: Int)(using AllowUnsafe, Frame): Result[FileReadException, Array[Byte]] =
        try
            val buf   = java.nio.ByteBuffer.allocate(len)
            var total = 0
            var eof   = false
            while total < len && !eof do
                val n = channel.read(buf, pos + total)
                if n < 0 then eof = true else total += n
            val out = new Array[Byte](total)
            buf.flip()
            buf.get(out)
            Result.succeed(out)
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(path, FileSystemOperation.Read, e))
            case e: Throwable                                            => Result.panic(e)

    def writeAt(pos: Long, bytes: Array[Byte])(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        try
            val buf     = java.nio.ByteBuffer.wrap(bytes)
            var written = 0
            var stalled = false
            while buf.hasRemaining && !stalled do
                val n = channel.write(buf, pos + written)
                if n <= 0 then stalled = true else written += n
            if stalled then Result.fail(FileWriteStalledException(path, buf.remaining.bytes))
            else Result.unit
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(path, FileSystemOperation.Write, e))
            case e: Throwable                                            => Result.panic(e)

    def sync(metadata: Boolean)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        try
            channel.force(metadata)
            Result.unit
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(path, FileSystemOperation.Sync, e))
            case e: Throwable                                            => Result.panic(e)

    def truncate(size: Long)(using AllowUnsafe, Frame): Result[FileWriteException, Unit] =
        try
            discard(channel.truncate(size))
            Result.unit
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(path, FileSystemOperation.Write, e))
            case e: Throwable                                            => Result.panic(e)

    def size()(using AllowUnsafe, Frame): Result[FileReadException, Long] =
        try Result.succeed(channel.size())
        catch
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException => Result.fail(FileIOException(path, FileSystemOperation.Inspect, e))
            case e: Throwable   => Result.panic(e)

    def close()(using AllowUnsafe): Unit = channel.close()

end NioRawChannel

/** Concrete advisory lock backed by a `java.nio.channels.FileLock`. The backing `FileChannel` is
  * opened solely to hold the lock and is closed on release, alongside the `FileLock` itself and
  * this key's [[NioPathLockRegistry]] entry.
  */
final private[kyo] class NioRawLock(key: String, requestedExclusive: Boolean) extends Path.RawLock:
    def isExclusive: Boolean = requestedExclusive

    def check()(using AllowUnsafe, Frame): Result[FileLockException, Unit] =
        if NioPathLockRegistry.isOwned(key, requestedExclusive) then Result.unit
        else Result.fail(FileLockOwnershipLostException(Path(key)))

    def release()(using AllowUnsafe, Frame): Result[FileLockException, Unit] =
        NioPathLockRegistry.release(key, requestedExclusive)
    end release
end NioRawLock

/** Process-wide registry of advisory-lock keys currently held, keyed by canonical path string.
  * Enforces same-process exclusion explicitly (see the rationale on `NioPathUnsafe.lock`),
  * mirroring `kyo.internal.FileJournalCore.heldRoots` (kyo-eventlog). `-1` means exclusively held;
  * a positive count is the number of concurrent shared holders; absent means unlocked.
  */
private[kyo] object NioPathLockRegistry:
    final private case class Resource(
        lock: java.nio.channels.FileLock,
        channel: FileChannel,
        releaseLock: () => Unit,
        closeChannel: () => Unit,
        lockReleased: Boolean,
        channelClosed: Boolean,
        cleaning: Boolean
    )

    final private case class Entry(
        isExclusive: Boolean,
        count: Int,
        resource: Maybe[Resource]
    )

    enum Reservation derives CanEqual:
        case Denied
        case First
        case SharedExisting

        /** A compatible acquisition holds the entry but has not installed its resource yet.
          *
          * Distinct from `Denied`, which reports a genuine conflict: this says the answer is not
          * settled rather than negative, and the caller resolves it by asking again once the
          * installer has either installed or aborted.
          */
        case Pending
    end Reservation

    // Unsafe: one process-wide registry must exist before any concurrent acquisition can race.
    private val held: AtomicRef.Unsafe[Map[String, Entry]] =
        import AllowUnsafe.embrace.danger
        AtomicRef.Unsafe.init(Map.empty[String, Entry])

    @scala.annotation.tailrec
    private[kyo] def reserve(key: String, isExclusive: Boolean)(using AllowUnsafe): Reservation =
        val snap = held.get()
        snap.get(key) match
            case None =>
                val next = snap.updated(key, Entry(isExclusive, 1, Absent))
                if held.compareAndSet(snap, next) then Reservation.First else reserve(key, isExclusive)
            case Some(Entry(false, count, Present(resource))) if !isExclusive && !resource.cleaning =>
                val next = snap.updated(key, Entry(false, count + 1, Present(resource)))
                if held.compareAndSet(snap, next) then Reservation.SharedExisting else reserve(key, isExclusive)
            // A shared acquisition holds the entry and is still opening its channel. This request is
            // shared too, so the two are compatible and the contract grants both; the only reason an
            // answer cannot be given yet is that the resource to share does not exist. Reported as
            // pending rather than joined here: joining would hand back a claim on a lock that may
            // still fail to be taken, leaving the joiner believing it holds cross-process exclusion
            // it never had. The caller asks again once the installer has installed or aborted.
            case Some(Entry(false, _, Absent)) if !isExclusive => Reservation.Pending
            case _                                             => Reservation.Denied
        end match
    end reserve

    private[kyo] def install(key: String, lock: java.nio.channels.FileLock, channel: FileChannel)(using AllowUnsafe): Unit =
        install(key, lock, channel, () => lock.release(), () => channel.close())

    @scala.annotation.tailrec
    private[kyo] def install(
        key: String,
        lock: java.nio.channels.FileLock,
        channel: FileChannel,
        releaseLock: () => Unit,
        closeChannel: () => Unit
    )(using AllowUnsafe): Unit =
        val snap = held.get()
        snap.get(key) match
            case Some(entry) if entry.resource.isEmpty =>
                val resource = Resource(
                    lock,
                    channel,
                    releaseLock,
                    closeChannel,
                    lockReleased = false,
                    channelClosed = false,
                    cleaning = false
                )
                val next = snap.updated(key, entry.copy(resource = Present(resource)))
                if !held.compareAndSet(snap, next) then install(key, lock, channel, releaseLock, closeChannel)
            case _ =>
                discard(Result.catching[Throwable](lock.release()))
                discard(Result.catching[Throwable](channel.close()))
        end match
    end install

    @scala.annotation.tailrec
    private[kyo] def abort(key: String)(using AllowUnsafe): Unit =
        val snap = held.get()
        if snap.contains(key) && !held.compareAndSet(snap, snap - key) then abort(key)
    end abort

    private[kyo] def isOwned(key: String, isExclusive: Boolean)(using AllowUnsafe): Boolean =
        held.get().get(key).exists(entry =>
            entry.isExclusive == isExclusive && entry.resource.exists(resource => !resource.lockReleased && resource.lock.isValid)
        )

    @scala.annotation.tailrec
    private[kyo] def release(key: String, isExclusive: Boolean)(using AllowUnsafe, Frame): Result[FileLockException, Unit] =
        val snap = held.get()
        snap.get(key) match
            case Some(entry) if entry.isExclusive == isExclusive =>
                if entry.count > 1 then
                    if held.compareAndSet(snap, snap.updated(key, entry.copy(count = entry.count - 1))) then Result.unit
                    else release(key, isExclusive)
                else
                    entry.resource match
                        case Present(resource) if resource.cleaning =>
                            Result.fail(FileIOException(
                                Path(key),
                                FileSystemOperation.Lock,
                                new IOException("lock release is already in progress")
                            ))
                        case Present(resource) =>
                            val claimed = entry.copy(resource = Present(resource.copy(cleaning = true)))
                            if !held.compareAndSet(snap, snap.updated(key, claimed)) then release(key, isExclusive)
                            else cleanup(key, entry, resource.copy(cleaning = true))
                        case Absent =>
                            Result.fail(FileLockOwnershipLostException(Path(key)))
            case _ => Result.fail(FileLockOwnershipLostException(Path(key)))
        end match
    end release

    private def cleanup(key: String, entry: Entry, start: Resource)(using AllowUnsafe, Frame): Result[FileLockException, Unit] =
        var resource = start
        if !resource.lockReleased then
            try
                resource.releaseLock()
                resource = resource.copy(lockReleased = true)
            catch
                case e: IOException =>
                    restoreAfterFailure(key, entry, resource.copy(cleaning = false))
                    return Result.fail(FileIOException(Path(key), FileSystemOperation.Lock, e))
                case e: Throwable =>
                    restoreAfterFailure(key, entry, resource.copy(cleaning = false))
                    return Result.panic(e)
        end if
        if !resource.channelClosed then
            try
                resource.closeChannel()
                resource = resource.copy(channelClosed = true)
            catch
                case e: IOException =>
                    restoreAfterFailure(key, entry, resource.copy(cleaning = false))
                    return Result.fail(FileIOException(Path(key), FileSystemOperation.Lock, e))
                case e: Throwable =>
                    restoreAfterFailure(key, entry, resource.copy(cleaning = false))
                    return Result.panic(e)
        end if
        removeReleased(key, entry.isExclusive)
        Result.unit
    end cleanup

    @scala.annotation.tailrec
    private def restoreAfterFailure(key: String, original: Entry, resource: Resource)(using AllowUnsafe): Unit =
        val snap = held.get()
        snap.get(key) match
            case Some(current) if current.isExclusive == original.isExclusive && current.count == original.count =>
                if !held.compareAndSet(snap, snap.updated(key, current.copy(resource = Present(resource)))) then
                    restoreAfterFailure(key, original, resource)
            case _ => ()
        end match
    end restoreAfterFailure

    @scala.annotation.tailrec
    private def removeReleased(key: String, isExclusive: Boolean)(using AllowUnsafe): Unit =
        val snap = held.get()
        snap.get(key) match
            case Some(entry) if entry.isExclusive == isExclusive =>
                if !held.compareAndSet(snap, snap - key) then removeReleased(key, isExclusive)
            case _ => ()
        end match
    end removeReleased
end NioPathLockRegistry

/** Concrete read handle backed by a `java.nio.channels.FileChannel`.
  *
  * Carries the `Path` it was opened under only to name the file in a `FileReadException`, the same reason `NioWriteHandle` carries one.
  * Nothing here re-resolves it: every measurement goes through the channel.
  */
final private[kyo] class NioReadHandle(channel: FileChannel, path: Path) extends Path.ReadHandle:

    // Single-owner cache of the last wrapped buffer: a repeated read into the same reused array reuses
    // this ByteBuffer instead of allocating a fresh wrapper per call. Confined to this handle instance.
    private var cached: java.nio.ByteBuffer = null

    // Single-owner scan buffer for readLong: refilled from position 0 on each call and reused across
    // calls. It grows once to fit a larger file; the steady-state re-read of a small /proc snapshot then
    // allocates nothing. Confined to this handle instance.
    private var scan: Array[Byte] = new Array[Byte](512)

    // The ByteBuffer view of `scan`, retained across calls exactly as `cached` is retained for readChunk:
    // wrapping the array on each fill step allocates a wrapper per read, which is the per-read allocation
    // readLong exists to avoid. Re-wrapped only when `scan` grows.
    private var scanBuffer: java.nio.ByteBuffer = java.nio.ByteBuffer.wrap(scan)

    def readLong()(using AllowUnsafe): Long =
        // readChunk and readLong share this channel's single OS position, so readLong reads from the start
        // and then restores the caller's position, leaving an interleaved readChunk cursor undisturbed.
        val resume = channel.position()
        position(0L)
        @scala.annotation.tailrec
        def fill(total: Int): Int =
            if total == scan.length then
                val grown = new Array[Byte](scan.length * 2)
                java.lang.System.arraycopy(scan, 0, grown, 0, total)
                scan = grown
                scanBuffer = java.nio.ByteBuffer.wrap(grown)
            end if
            discard(scanBuffer.clear())
            discard(scanBuffer.position(total))
            val n = channel.read(scanBuffer)
            if n <= 0 then total else fill(total + n)
        end fill
        val len = fill(0)
        position(resume)
        Path.ReadHandle.parseLeadingLong(scan, len)
    end readLong

    def readChunk(buffer: Array[Byte])(using AllowUnsafe): Path.ReadResult =
        val bb =
            if (cached ne null) && (cached.array eq buffer) then
                cached.clear()
                cached
            else
                val fresh = java.nio.ByteBuffer.wrap(buffer)
                cached = fresh
                fresh
        Path.ReadResult(channel.read(bb))
    end readChunk

    def position(offset: Long)(using AllowUnsafe): Unit =
        discard(channel.position(offset))

    def size()(using AllowUnsafe, Frame): Result[FileReadException, Long] =
        // SeekableByteChannel.size reports the channel's file, so a rename or a replacement of the
        // path this channel was opened under leaves the answer unchanged. The path-resolution
        // failures catchRead separates out (not found, denied, is a directory) cannot arise from a
        // measurement of an already-open channel, which leaves the same shape NioWriteHandle uses.
        try Result.succeed(channel.size())
        catch
            case e: IOException => Result.fail(FileIOException(path, FileSystemOperation.Inspect, e))
            case e: Throwable   => Result.panic(e)

    def close()(using AllowUnsafe): Unit =
        channel.close()

end NioReadHandle

/** Concrete buffered line reader backed by a `java.io.BufferedReader`. */
final private[kyo] class NioLineReadHandle(reader: java.io.BufferedReader) extends Path.LineReadHandle:

    def readLine()(using AllowUnsafe): Maybe[String] =
        val line = reader.readLine()
        if line == null then Absent else Present(line)

    def close()(using AllowUnsafe): Unit =
        reader.close()

end NioLineReadHandle

/** Concrete directory walk handle backed by a `java.util.stream.Stream[java.nio.file.Path]`. */
final private[kyo] class NioWalkHandle(
    root: Path,
    iterator: java.util.Iterator[java.nio.file.Path],
    jstream: java.util.stream.Stream[java.nio.file.Path]
) extends Path.WalkHandle:

    def next()(using AllowUnsafe, Frame): Result[FileReadException | FileStructureException, Maybe[Path]] =
        try Result.succeed(if iterator.hasNext then Present(new NioPathUnsafe(iterator.next()).safe) else Absent)
        catch
            case e: java.io.UncheckedIOException if NioExceptionBoundary.isInterrupted(e.getCause) => Result.panic(e.getCause)
            case e: java.io.UncheckedIOException => Result.fail(FileIOException(root, FileSystemOperation.Walk, e.getCause))
            case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
            case e: IOException                                          => Result.fail(FileIOException(root, FileSystemOperation.Walk, e))
            case e: Throwable                                            => Result.panic(e)

    def close()(using AllowUnsafe): Unit =
        jstream.close()

end NioWalkHandle

/** Platform-specific `Path` factory and system-directory accessors for JVM and Scala Native. */
abstract private[kyo] class PathPlatformSpecific extends PathDirectories:

    private[kyo] val platformPathSeparator: String = java.io.File.pathSeparator
    private[kyo] val platformFileSeparator: String = java.io.File.separator

    /** Wraps an existing `java.nio.file.Path` as a kyo `Path`.
      *
      * The path is normalised. Available on JVM and Scala Native only.
      */
    def of(path: java.nio.file.Path): Path =
        new NioPathUnsafe(path.normalize()).safe

    /** Creates a new temporary file with the given prefix and suffix, leaving its removal to the caller.
      *
      * The file is created in the system default temporary directory. Use `temp` for a file the enclosing
      * `Scope` removes.
      *
      * @param prefix
      *   prefix for the temp file name (default `"kyo"`)
      * @param suffix
      *   suffix for the temp file name (default `".tmp"`)
      */
    def tempUnscoped(
        prefix: String = "kyo",
        suffix: String = ".tmp"
    )(using Frame): Path < (Sync & Abort[FileStructureException]) =
        // Unsafe: bridges JVM temp-file creation into the Sync tier.
        Sync.Unsafe.defer(
            Abort.get(
                try
                    Result.succeed(
                        new NioPathUnsafe(
                            java.nio.file.Files.createTempFile(prefix, suffix)
                        ).safe
                    )
                catch
                    case e: java.io.IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                    case e: java.io.IOException                                          =>
                        Result.fail(FileIOException(make(Chunk(prefix + suffix)), FileSystemOperation.Create, e))
            )
        )

    /** Creates a new temporary directory with the given prefix, leaving its removal to the caller.
      *
      * The directory is created in the system default temporary directory. Use `tempDir` for a directory the
      * enclosing `Scope` removes.
      *
      * @param prefix
      *   prefix for the temp directory name (default `"kyo"`)
      */
    def tempDirUnscoped(
        prefix: String = "kyo"
    )(using Frame): Path < (Sync & Abort[FileStructureException]) =
        // Unsafe: bridges JVM temp-directory creation into the Sync tier.
        Sync.Unsafe.defer(
            Abort.get(
                try
                    Result.succeed(
                        new NioPathUnsafe(
                            java.nio.file.Files.createTempDirectory(prefix)
                        ).safe
                    )
                catch
                    case e: java.io.IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                    case e: java.io.IOException                                          =>
                        Result.fail(FileIOException(make(Chunk(prefix)), FileSystemOperation.Create, e))
            )
        )

    private[kyo] def tempUnscoped(parent: Path, prefix: String, suffix: String)(using
        Frame
    ): Path < (Sync & Abort[FileStructureException]) =
        // Unsafe: atomically creates a fresh temporary in the validated parent directory.
        Sync.Unsafe.defer {
            Abort.get {
                try
                    Result.succeed(new NioPathUnsafe(Files.createTempFile(
                        java.nio.file.Paths.get(parent.unsafe.show),
                        prefix,
                        suffix
                    )).safe)
                catch
                    case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                    case e: IOException => Result.fail(FileIOException(parent, FileSystemOperation.Create, e))
            }
        }

    private[kyo] def tempDirUnscoped(parent: Path, prefix: String)(using Frame): Path < (Sync & Abort[FileStructureException]) =
        // Unsafe: atomically creates a fresh directory in the validated parent directory.
        Sync.Unsafe.defer {
            Abort.get {
                try Result.succeed(new NioPathUnsafe(Files.createTempDirectory(java.nio.file.Paths.get(parent.unsafe.show), prefix)).safe)
                catch
                    case e: IOException if NioExceptionBoundary.isInterrupted(e) => Result.panic(e)
                    case e: IOException => Result.fail(FileIOException(parent, FileSystemOperation.Create, e))
            }
        }

    private[kyo] def make(parts: Chunk[String]): Path =
        val isAbsolute = parts.headOption.contains("")
        val nonEmpty   = parts.filter(_.nonEmpty)
        if nonEmpty.isEmpty then
            if isAbsolute then new NioPathUnsafe(java.nio.file.Path.of("/")).safe
            else new NioPathUnsafe(java.nio.file.Path.of("")).safe
        else if isDriveRoot(nonEmpty.head) then
            // Windows drive-rooted path: the leading segment is the volume root (e.g. "C:").
            // Rebuild as "C:/rest" so the drive is preserved instead of being re-anchored to
            // the process working directory's drive. Handles both ["C:", ...] and the
            // ["", "C:", ...] shape, since the leading "" is dropped by `nonEmpty`.
            val jpath = java.nio.file.Path.of(nonEmpty.head + "/" + nonEmpty.tail.mkString("/"))
            new NioPathUnsafe(jpath.normalize()).safe
        else
            val jpath =
                if isAbsolute then
                    val raw = java.nio.file.Path.of("/" + nonEmpty.mkString("/"))
                    // On Windows, Path.of("/foo") creates a root-relative path that
                    // lacks a drive letter, so isAbsolute returns false. Prepend the
                    // current drive letter (e.g. "C:") so that subsequent parts→make
                    // round-trips stay consistent.
                    if !raw.isAbsolute && raw.getRoot != null then
                        val drive = java.nio.file.Path.of("").toAbsolutePath()
                            .getRoot.toString.replaceAll("[/\\\\]", "")
                        java.nio.file.Path.of(drive + "/" + nonEmpty.mkString("/"))
                    else raw
                    end if
                else
                    java.nio.file.Path.of(nonEmpty.head, nonEmpty.tail.toSeq*)
            new NioPathUnsafe(jpath.normalize()).safe
        end if
    end make

    /** True on Windows when `segment` is a drive designator like `C:` (the volume root).
      *
      * Gated to Windows so a POSIX directory literally named `C:` is never mistaken for a drive
      * (e.g. `/C:/foo` must stay absolute on Unix rather than collapsing to a relative path).
      * Uses `Platform.isWindows` — the idiom already used by the sibling `ProcessPlatformSpecific`,
      * and a compile-time constant on Scala Native — rather than an ad-hoc separator check.
      */
    private def isDriveRoot(segment: String): Boolean =
        Platform.isWindows && segment.length == 2 && segment.charAt(1) == ':' && {
            val c = segment.charAt(0)
            (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
        }

    private[kyo] def envOrEmpty(name: String): String =
        val v = java.lang.System.getenv(name)
        if v == null then "" else v

    private[kyo] def homePath: Path =
        val h = java.lang.System.getProperty("user.home", java.lang.System.getenv("HOME"))
        if h == null || h.isEmpty then make(Chunk(""))
        else make(Chunk(h))
    end homePath

    private[kyo] def cwdPath: Path =
        val d = java.lang.System.getProperty("user.dir")
        if d == null || d.isEmpty then make(Chunk(""))
        else make(Chunk(d))
    end cwdPath

    private[kyo] def osPlatform: String =
        val os = java.lang.System.getProperty("os.name", "").toLowerCase
        if os.contains("mac") then "mac"
        else if os.contains("win") then "win"
        else "linux"
    end osPlatform

end PathPlatformSpecific
