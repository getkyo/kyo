package kyo.doctest.internal

import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

private[doctest] object TestFixtures:

    private lazy val extractedRoot: java.nio.file.Path =
        val dir = Files.createTempDirectory("kyo-doctest-fixtures-")
        dir.toFile.deleteOnExit()
        dir
    end extractedRoot

    /** Resolves a classpath resource to a real filesystem path, supporting both exploded `file:` directories and packaged `jar:` resources
      * (extracting atomically on first access while preserving the resource's filename).
      */
    def resourcePath(resourceName: String, classLoader: ClassLoader): kyo.Path =
        val normalized = resourceName.stripPrefix("/")
        val url        = classLoader.getResource(normalized)
        if url == null then throw new IllegalArgumentException(s"test fixture resource not found: $normalized")
        if url.getProtocol == "file" then
            kyo.Path(java.nio.file.Path.of(url.toURI).toString)
        else
            val target = extractedRoot.resolve(normalized)
            if !Files.exists(target) then
                val parent = target.getParent
                if parent != null then Files.createDirectories(parent): Unit
                val tmp = target.resolveSibling(s"${target.getFileName}.${UUID.randomUUID()}.tmp")
                val in  = url.openStream()
                try Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING): Unit
                finally in.close()
                try Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE): Unit
                catch
                    case _: java.nio.file.FileAlreadyExistsException =>
                        Files.deleteIfExists(tmp): Unit
                    case _: java.nio.file.AtomicMoveNotSupportedException =>
                        try Files.move(tmp, target): Unit
                        catch
                            case _: java.nio.file.FileAlreadyExistsException =>
                                Files.deleteIfExists(tmp): Unit
                    case _: java.nio.file.AccessDeniedException if Files.exists(target) =>
                        Files.deleteIfExists(tmp): Unit
                end try
                target.toFile.deleteOnExit()
            end if
            kyo.Path(target.toString)
        end if
    end resourcePath

end TestFixtures
