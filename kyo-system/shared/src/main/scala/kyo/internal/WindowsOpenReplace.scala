package kyo.internal

import kyo.AllowUnsafe
import kyo.ffi.Ffi
import scala.annotation.tailrec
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
            try
                val bindings = Ffi.load[DurableFileBindings]
                untilAccepted(() => bindings.kyo_replace_open(source, target))
            catch
                // Without the library the caller's own failure stands. A generated JVM binding can report an unloadable
                // library through static initialization.
                case _: LinkageError => false
                case NonFatal(_)     => false
        }

    /** Windows can refuse this rename for a moment while other programs open and close the target, and says no more than for a
      * lasting refusal. Both are tried a few times.
      */
    @tailrec
    private[internal] def untilAccepted(rename: () => Int, attempts: Int = MaxAttempts): Boolean =
        val error = rename()
        if error == AccessDenied && attempts > 1 then untilAccepted(rename, attempts - 1)
        else error == 0
    end untilAccepted

    private val AccessDenied = 5
    private val MaxAttempts  = 10

end WindowsOpenReplace
