package kyo.net.internal.posix

import kyo.*
import kyo.net.internal.transport.IoDriver

/** Socket release runs from the handle's last guard holder, possibly after the driver initiated a fatal close. Install the
  * completion signal when ownership begins so that every path through the descriptor close sees it.
  */
abstract private[net] class PosixIoDriver extends IoDriver[PosixHandle]:

    final override def initRelease(handle: PosixHandle)(using AllowUnsafe): Promise.Unsafe[Unit, Any] =
        val signal = super.initRelease(handle)
        handle.releaseSignal = Present(signal)
        signal
    end initRelease

    final override def pendingWriteBytes(handle: PosixHandle)(using AllowUnsafe): Int = handle.unsentTailBytes

    final override def closeConnection(handle: PosixHandle, abort: Boolean, released: Promise.Unsafe[Unit, Any])(using
        AllowUnsafe,
        Frame
    ): Unit =
        if abort then handle.abortWrites = true
        closeHandle(handle)
    end closeConnection
end PosixIoDriver
