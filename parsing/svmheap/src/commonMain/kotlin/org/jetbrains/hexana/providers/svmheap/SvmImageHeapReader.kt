package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeByteRange
import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseResult
import org.jetbrains.hexana.parsing.common.NativeParseSuccess

/**
 * Reads the image heap of a GraalVM native image without debug info or a known GraalVM version.
 *
 * Experimental. The tests use Linux aarch64 images built by GraalVM CE 21 and 25 with the serial GC, and synthetic heaps for Mach-O,
 * PE, compressed references and optional identity hashes. Apart from PE, these were also checked by hand on macOS arm64 images of
 * GraalVM 17 to 25.
 *
 * Images built without isolates or with G1 are not supported. Custom heap chunk sizes are untested on real images: the chunk size
 * usually sets the distance from the heap base to the section, and only distances of 0, 4, 16 and 64 KiB and powers of two from
 * 128 KiB to 32 MiB are recognized.
 */
object SvmImageHeapReader {
    /**
     * Locates the heap section, calibrates the layout and counts objects per type.
     *
     * Fails with one of `svmheap.unsupported_container`, `svmheap.section_not_found`, `svmheap.layout_not_recognized`,
     * `svmheap.layout_ambiguous` or `svmheap.walk_incomplete`.
     *
     * Success means that exactly one of the layouts tried fits, that the walk went through the whole section, and that at most 10%
     * of the section belongs to no object. It also means that the walk reached every recognized hub that something in the section
     * refers to. A hub is recognized if its header points to the hub of `java.lang.Class` and its name is readable.
     * A name with characters outside Latin-1 is either rejected, and then the objects of that type are not counted, or garbled.
     *
     * Success does not mean that the counts are right, because damage to the file is not always detected. For example, a wrong array
     * length can make the array cover the objects after it, and the read can then succeed without counting them.
     */
    fun read(bytes: CommonByteBuffer): NativeParseResult<SvmImageHeap> =
        when (val range = SvmHeapSectionLocator.locate(bytes)) {
            is NativeParseFailure -> range
            is NativeParseSuccess -> readSection(bytes, range.value)
        }

    private fun readSection(bytes: CommonByteBuffer, range: NativeByteRange): NativeParseResult<SvmImageHeap> {
        val section = SvmHeapSection(bytes, range)
        return when (val calibration = SvmHeapCalibrator(section).calibrate()) {
            is NativeParseFailure -> calibration
            is NativeParseSuccess -> SvmHeapWalker(section, calibration.value).walk()
        }
    }
}
