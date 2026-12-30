package kyo.internal

import kyo.AllowUnsafe
import kyo.ffi.Buffer
import kyo.ffi.Ffi

/** Native operations behind durable replacement, and behind replacing an open file on Windows.
  *
  * The native session owns the temporary descriptor and the destination's access-control
  * snapshot. For an existing destination it creates the temporary with restrictive permissions, then restores and
  * verifies the snapshot before synchronizing it. Native handles never cross through
  * another runtime's descriptor table.
  */
private[kyo] trait DurableFileBindings extends Ffi:
    def kyo_durable_open(target: String, temporary: String, error: Buffer[Int])(using AllowUnsafe): Long

    /** Answers 0, an OS error code, or, when a write makes no progress, the negated count of bytes left unwritten. */
    def kyo_durable_write(handle: Long, position: Long, bytes: Buffer[Byte], length: Int)(using AllowUnsafe): Int
    def kyo_durable_truncate(handle: Long, size: Long)(using AllowUnsafe): Int
    def kyo_durable_sync(handle: Long)(using AllowUnsafe): Int
    def kyo_durable_close(handle: Long)(using AllowUnsafe): Int

    /** Atomically renames `source` over `target` even while other handles to `target` are open, answering 0 or an OS error
      * code. Windows only: other systems' ordinary rename already does this, so there it answers "not supported".
      */
    def kyo_replace_open(source: String, target: String)(using AllowUnsafe): Int
end DurableFileBindings

private[kyo] object DurableFileBindings extends Ffi.Config(library = "kyo_system_durable", nativeBundled = true)
