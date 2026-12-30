package kyo.internal

import kyo.AllowUnsafe
import kyo.ffi.Ffi
import scala.util.control.NonFatal

/** Replaces a file other handles hold open, which the ordinary Windows rename refuses with "access denied".
  *
  * A host backend tries its ordinary rename first and comes here only when Windows denied it, so a move that needs no help
  * never loads the native library. A handle that does not share delete access still refuses the replacement.
  */
private[kyo] object WindowsOpenReplace:

    /** Renames `source` over `target` in one step, answering whether it did. When it answers false neither path changed, and
      * the caller reports the failure of its own rename. Always false on other systems.
      */
    def replace(source: String, target: String)(using AllowUnsafe): Boolean =
        Platform.isWindows && DurableFileChannel.validEncoding(source) && DurableFileChannel.validEncoding(target) && {
            try Ffi.load[DurableFileBindings].kyo_replace_open(source, target) == 0
            catch
                // Without the library the caller's own failure stands. A generated JVM binding can report an unloadable
                // library through static initialization.
                case _: LinkageError => false
                case NonFatal(_)     => false
        }

end WindowsOpenReplace
