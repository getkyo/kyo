package kyo.internal

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.scalanative.libc.stdlib.calloc
import scala.scalanative.libc.stdlib.free
import scala.scalanative.libc.string.memmove
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/** The off-heap memory `kyo.Memory` is built on, backed on Scala Native by `calloc`, `free` and `memmove`.
  *
  * A `Region` owns every `Segment` allocated from it and frees them all when it closes. A segment is a bounded range of bytes; a slice
  * shares its region's memory. Every read, write, slice and copy checks its range and fails with `IndexOutOfBoundsException` when it does
  * not fit, and fails with `IllegalStateException` once the region is closed, as `java.lang.foreign` does on the JVM.
  *
  * The JVM has its own object of the same name and shape, backed by `java.lang.foreign`. This one deliberately lives outside the `java.*`
  * packages: a stand-in there would be compiled against the JDK's declarations whenever it is not compiled in the same run as its callers,
  * which breaks linking and, in incremental builds, the compiler.
  */
private[kyo] object OffHeap:

    final class Region private[OffHeap] ():
        private[OffHeap] val allocations = new ConcurrentLinkedQueue[Ptr[Byte]]()
        private[OffHeap] val closed      = new AtomicBoolean(false)
    end Region

    final class Segment private[OffHeap] (private[OffHeap] val ptr: Ptr[Byte], val byteSize: Long, private[OffHeap] val region: Region)

    def open(): Region = new Region()

    def close(region: Region): Unit =
        if !region.closed.compareAndSet(false, true) then
            throw new IllegalStateException("Already closed")
        var ptr = region.allocations.poll()
        while ptr != null do
            free(ptr)
            ptr = region.allocations.poll()
    end close

    def allocate(region: Region, byteSize: Long): Segment =
        checkOpen(region)
        if byteSize < 0 then
            throw new IllegalArgumentException(s"Invalid allocation size: $byteSize")
        // calloc may return null for zero bytes, so a zero-sized segment still gets one byte it never exposes.
        val ptr = calloc(math.max(byteSize, 1L).toCSize, 1.toCSize)
        if ptr == null then
            throw new OutOfMemoryError(s"calloc failed to allocate $byteSize bytes")
        region.allocations.add(ptr)
        new Segment(ptr, byteSize, region)
    end allocate

    def byteSize(segment: Segment): Long = segment.byteSize

    def slice(segment: Segment, offset: Long, byteSize: Long): Segment =
        checkAccess(segment, offset, byteSize)
        new Segment(segment.ptr + offset, byteSize, segment.region)
    end slice

    def copy(source: Segment, sourceOffset: Long, target: Segment, targetOffset: Long, byteSize: Long): Unit =
        checkAccess(source, sourceOffset, byteSize)
        checkAccess(target, targetOffset, byteSize)
        val _ = memmove(target.ptr + targetOffset, source.ptr + sourceOffset, byteSize.toCSize)
    end copy

    inline def getByte(segment: Segment, offset: Long): Byte =
        !at[Byte](segment, offset, 1)
    inline def setByte(segment: Segment, offset: Long, value: Byte): Unit =
        !at[Byte](segment, offset, 1) = value
    inline def getShort(segment: Segment, offset: Long): Short =
        !at[Short](segment, offset, 2)
    inline def setShort(segment: Segment, offset: Long, value: Short): Unit =
        !at[Short](segment, offset, 2) = value
    inline def getInt(segment: Segment, offset: Long): Int =
        !at[Int](segment, offset, 4)
    inline def setInt(segment: Segment, offset: Long, value: Int): Unit =
        !at[Int](segment, offset, 4) = value
    inline def getLong(segment: Segment, offset: Long): Long =
        !at[Long](segment, offset, 8)
    inline def setLong(segment: Segment, offset: Long, value: Long): Unit =
        !at[Long](segment, offset, 8) = value
    inline def getFloat(segment: Segment, offset: Long): Float =
        !at[Float](segment, offset, 4)
    inline def setFloat(segment: Segment, offset: Long, value: Float): Unit =
        !at[Float](segment, offset, 4) = value
    inline def getDouble(segment: Segment, offset: Long): Double =
        !at[Double](segment, offset, 8)
    inline def setDouble(segment: Segment, offset: Long, value: Double): Unit =
        !at[Double](segment, offset, 8) = value

    /** The address of `size` bytes at `offset`, after checking that they lie inside the segment and its region is open. */
    private def at[A](segment: Segment, offset: Long, size: Long): Ptr[A] =
        checkAccess(segment, offset, size)
        (segment.ptr + offset).asInstanceOf[Ptr[A]]
    end at

    private def checkAccess(segment: Segment, offset: Long, size: Long): Unit =
        checkOpen(segment.region)
        if offset < 0 || size < 0 || offset > segment.byteSize - size then
            throw new IndexOutOfBoundsException(
                s"Out of bound access on segment of ${segment.byteSize} bytes; offset = $offset; length = $size"
            )
        end if
    end checkAccess

    private def checkOpen(region: Region): Unit =
        if region.closed.get() then
            throw new IllegalStateException("Already closed")
end OffHeap
