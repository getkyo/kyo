package kyo.internal

import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.FileSystems
import java.nio.file.StandardCopyOption
import kyo.AllowUnsafe
import kyo.Path

private[kyo] object NioAtomicMovePlatform:

    private[kyo] def move(source: java.nio.file.Path, target: java.nio.file.Path, replace: Path.Replace)(using
        AllowUnsafe
    ): Unit =
        val options =
            if replace == Path.Replace.Existing then Array(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            else Array(StandardCopyOption.ATOMIC_MOVE)
        try
            Files.move(source, target, options*)
            ()
        catch
            case _: AccessDeniedException if replace == Path.Replace.Existing && replacedOpenTarget(source, target) => ()
        end try
    end move

    private def replacedOpenTarget(source: java.nio.file.Path, target: java.nio.file.Path)(using AllowUnsafe): Boolean =
        val host = FileSystems.getDefault
        (source.getFileSystem eq host) && (target.getFileSystem eq host) &&
        WindowsOpenReplace.replace(source.toAbsolutePath.toString, target.toAbsolutePath.toString)
    end replacedOpenTarget

end NioAtomicMovePlatform
