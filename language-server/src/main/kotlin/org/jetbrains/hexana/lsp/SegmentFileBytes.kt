package org.jetbrains.hexana.lsp

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.io.toCommonByteBuffer
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A read-only mapping of a whole file as one 64-bit [MemorySegment] of a shared [Arena], so any
 * file size is one segment and the mapping is released deterministically by [close].
 *
 * After [close], any access to the segment, or to a buffer [window] returned, throws
 * [IllegalStateException] instead of touching unmapped memory. A page past the end of a file that
 * was truncated after mapping raises a hardware fault, which the JVM reports as [InternalError].
 *
 * Unlike `MappedFileBytes` in `encdec` (which must stay Java 21 compatible and has no release),
 * this needs Java 22 for `FileChannel.map(mode, offset, size, arena)`.
 */
class SegmentFileBytes private constructor(
    private val arena: Arena,
    private val segment: MemorySegment,
    private val onClose: () -> Unit,
) : LargeBytes, AutoCloseable {
    private val closed = AtomicBoolean(false)

    override val size: Long = segment.byteSize()

    override fun get(offset: Long): Byte {
        if (offset < 0 || offset >= size) throw IndexOutOfBoundsException("offset $offset outside 0 until $size")
        return segment.get(ValueLayout.JAVA_BYTE, offset)
    }

    override fun read(offset: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        if (length < 0 || dstOffset < 0 || dstOffset > dst.size - length) {
            throw IndexOutOfBoundsException("$length bytes do not fit at $dstOffset of a ${dst.size}-byte array")
        }
        checkRange(offset, length)
        MemorySegment.copy(segment, ValueLayout.JAVA_BYTE, offset, dst, dstOffset, length)
    }

    override fun window(offset: Long, length: Int): CommonByteBuffer {
        checkRange(offset, length)
        return segment.asSlice(offset, length.toLong()).asByteBuffer().toCommonByteBuffer()
    }

    override fun asCommonByteBufferOrNull(): CommonByteBuffer? = if (size <= Int.MAX_VALUE) window(0, size.toInt()) else null

    /** Releases the mapping; idempotent. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeArena()
        onClose()
    }

    /**
     * Closing a shared arena fails while another thread is inside a memory access of it; such an
     * access lasts at most one copy, so retry briefly.
     */
    private fun closeArena() {
        var attempts = 0
        while (true) {
            try {
                arena.close()
                return
            } catch (e: IllegalStateException) {
                if (!arena.scope().isAlive) return
                if (++attempts >= CLOSE_ATTEMPTS) throw e
                Thread.sleep(1)
            }
        }
    }

    private fun checkRange(offset: Long, length: Int) {
        if (length < 0 || offset < 0 || offset > size - length) {
            throw IndexOutOfBoundsException("range $offset+$length outside 0 until $size")
        }
    }

    companion object {
        private const val CLOSE_ATTEMPTS = 1_000

        /**
         * Maps the first [size] bytes of [path]. The channel is closed at once; the mapping stays
         * until [close]. [onOpen] and [onClose] let the owner count open mappings.
         */
        fun map(path: Path, size: Long, onOpen: () -> Unit = {}, onClose: () -> Unit = {}): SegmentFileBytes {
            require(size > 0) { "a zero-length file is not mapped" }
            val arena = Arena.ofShared()
            try {
                val segment = FileChannel.open(path, StandardOpenOption.READ).use { it.map(FileChannel.MapMode.READ_ONLY, 0, size, arena) }
                onOpen()
                return SegmentFileBytes(arena, segment, onClose)
            } catch (t: Throwable) {
                arena.close()
                throw t
            }
        }
    }
}
