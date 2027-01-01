package kyo.internal

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/** The off-heap memory `kyo.Memory` is built on, backed on the JVM by `java.lang.foreign`.
  *
  * A `Region` owns every `Segment` allocated from it and frees them all when it closes. A segment is a bounded range of bytes; a slice
  * shares its region's memory. Every read, write, slice and copy checks its range and fails with `IndexOutOfBoundsException` when it does
  * not fit, and fails with `IllegalStateException` once the region is closed.
  *
  * Scala Native has its own object of the same name and shape, so the shared code never names a `java.lang.foreign` type. A platform
  * stand-in in a `java.*` package would be compiled against the JDK's declarations whenever it is not compiled in the same run as its
  * callers, which breaks linking and, in incremental builds, the compiler.
  */
private[kyo] object OffHeap:

    type Region  = Arena
    type Segment = MemorySegment

    def open(): Region = Arena.ofShared()

    def close(region: Region): Unit = region.close()

    def allocate(region: Region, byteSize: Long): Segment = region.allocate(byteSize)

    def byteSize(segment: Segment): Long = segment.byteSize()

    def slice(segment: Segment, offset: Long, byteSize: Long): Segment = segment.asSlice(offset, byteSize)

    def copy(source: Segment, sourceOffset: Long, target: Segment, targetOffset: Long, byteSize: Long): Unit =
        MemorySegment.copy(source, sourceOffset, target, targetOffset, byteSize)

    inline def getByte(segment: Segment, offset: Long): Byte                  = segment.get(ValueLayout.JAVA_BYTE, offset)
    inline def setByte(segment: Segment, offset: Long, value: Byte): Unit     = segment.set(ValueLayout.JAVA_BYTE, offset, value)
    inline def getShort(segment: Segment, offset: Long): Short                = segment.get(ValueLayout.JAVA_SHORT, offset)
    inline def setShort(segment: Segment, offset: Long, value: Short): Unit   = segment.set(ValueLayout.JAVA_SHORT, offset, value)
    inline def getInt(segment: Segment, offset: Long): Int                    = segment.get(ValueLayout.JAVA_INT, offset)
    inline def setInt(segment: Segment, offset: Long, value: Int): Unit       = segment.set(ValueLayout.JAVA_INT, offset, value)
    inline def getLong(segment: Segment, offset: Long): Long                  = segment.get(ValueLayout.JAVA_LONG, offset)
    inline def setLong(segment: Segment, offset: Long, value: Long): Unit     = segment.set(ValueLayout.JAVA_LONG, offset, value)
    inline def getFloat(segment: Segment, offset: Long): Float                = segment.get(ValueLayout.JAVA_FLOAT, offset)
    inline def setFloat(segment: Segment, offset: Long, value: Float): Unit   = segment.set(ValueLayout.JAVA_FLOAT, offset, value)
    inline def getDouble(segment: Segment, offset: Long): Double              = segment.get(ValueLayout.JAVA_DOUBLE, offset)
    inline def setDouble(segment: Segment, offset: Long, value: Double): Unit =
        segment.set(ValueLayout.JAVA_DOUBLE, offset, value)
end OffHeap
