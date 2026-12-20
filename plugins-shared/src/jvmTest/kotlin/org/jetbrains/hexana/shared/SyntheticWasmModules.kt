package org.jetbrains.hexana.shared

import org.jetbrains.hexana.io.CommonByteBuffer

/**
 * Hand-built core Wasm modules for the tab probe tests. Each has one function type `() -> ()`, one import, one
 * defined function and a code section, and no tag section.
 */
internal object SyntheticWasmModules {
    private val header = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
    private val typeSection = byteArrayOf(0x01, 0x04, 0x01, 0x60, 0x00, 0x00)
    private val functionSection = byteArrayOf(0x03, 0x02, 0x01, 0x00)
    private val codeSection = byteArrayOf(0x0A, 0x04, 0x01, 0x02, 0x00, 0x0B)

    private fun importSection(kindAndType: ByteArray): ByteArray {
        val entry = byteArrayOf(0x03, 'e'.code.toByte(), 'n'.code.toByte(), 'v'.code.toByte()) +
            byteArrayOf(0x03, 'e'.code.toByte(), 'x'.code.toByte(), 'c'.code.toByte()) + kindAndType
        val content = byteArrayOf(0x01) + entry
        return byteArrayOf(0x02, content.size.toByte()) + content
    }

    /** Imports `env.exc` as a tag of type 0 (kind 0x04, attribute 0x00) and has no tag section. */
    val importedTagOnly: ByteArray =
        header + typeSection + importSection(byteArrayOf(0x04, 0x00, 0x00)) + functionSection + codeSection

    /** The same layout, but `env.exc` is a function import (kind 0x00), so the module has no tag at all. */
    val noTags: ByteArray =
        header + typeSection + importSection(byteArrayOf(0x00, 0x00)) + functionSection + codeSection

    /** Export section: function 1 (the defined one; the import is function 0) as `f`. */
    private val exportSection = byteArrayOf(0x07, 0x05, 0x01, 0x01, 'f'.code.toByte(), 0x00, 0x01)

    /** [noTags] plus an export: exports and code, no tag section and no tag import. */
    val exportsAndCodeNoTags: ByteArray =
        header + typeSection + importSection(byteArrayOf(0x00, 0x00)) + functionSection + exportSection + codeSection
}

/**
 * A [CommonByteBuffer] that records every byte range read through it, in absolute file coordinates, also through
 * its slices and duplicates. Writes are passed through unrecorded.
 */
internal class ReadRecordingBuffer private constructor(
    private val delegate: CommonByteBuffer,
    private val base: Int,
    private val log: MutableList<IntRange>,
) : CommonByteBuffer {
    constructor(delegate: CommonByteBuffer) : this(delegate, 0, mutableListOf())

    /** The ranges read so far, in the order they were read. */
    fun reads(): List<IntRange> = synchronized(log) { log.toList() }

    fun clear() = synchronized(log) { log.clear() }

    private fun record(at: Int, size: Int) {
        if (size > 0) synchronized(log) { log.add(base + at until base + at + size) }
    }

    override fun get(): Byte {
        record(delegate.position(), 1)
        return delegate.get()
    }

    override fun get(dst: ByteArray, offset: Int, size: Int) {
        record(delegate.position(), size)
        delegate.get(dst, offset, size)
    }

    override fun get(index: Int): Byte {
        record(index, 1)
        return delegate[index]
    }

    override fun put(value: Byte) = delegate.put(value)

    override fun put(src: ByteArray, offset: Int, size: Int) = delegate.put(src, offset, size)

    override fun putIntLE(value: Int) = delegate.putIntLE(value)

    override fun getIntLE(): Int {
        record(delegate.position(), Int.SIZE_BYTES)
        return delegate.getIntLE()
    }

    override fun position(): Int = delegate.position()

    override fun position(index: Int): CommonByteBuffer {
        delegate.position(index)
        return this
    }

    override fun remaining(): Int = delegate.remaining()

    override fun hasRemaining(): Boolean = delegate.hasRemaining()

    override fun getFloatLE(): Float {
        record(delegate.position(), Float.SIZE_BYTES)
        return delegate.getFloatLE()
    }

    override fun getDoubleLE(): Double {
        record(delegate.position(), Double.SIZE_BYTES)
        return delegate.getDoubleLE()
    }

    override fun limit(): Int = delegate.limit()

    override fun slice(offset: Int, length: Int): CommonByteBuffer =
        ReadRecordingBuffer(delegate.slice(offset, length), base + offset, log)

    override fun duplicate(): CommonByteBuffer = ReadRecordingBuffer(delegate.duplicate(), base, log)
}
