package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.parsing.common.NativeByteRange

internal enum class HubField { Name, NameCopy, Encoding, EncodingCopy, TypeId, ZeroInt, ComponentType }

/**
 * Object layout to synthesize. The presets are 8-byte headers and references, compressed references with a fixed place for the
 * identity hash, and compressed references with an optional identity hash.
 */
internal data class SvmHeapSpec(
    val headerBytes: Int,
    val reservedHeaderBits: Int,
    val referenceBytes: Int,
    val referenceShift: Int,
    val heapBaseGap: Long,
    val vtableShift: Int = 3,
    val hubFields: List<HubField> = listOf(
        HubField.TypeId, HubField.ZeroInt, HubField.Name, HubField.ComponentType, HubField.Encoding, HubField.ZeroInt,
    ),
) {
    val optionalHash: Boolean get() = reservedHeaderBits == 5

    /** Without an optional hash, the identity hash follows the hub reference. */
    val arrayLengthOffset: Int get() = if (optionalHash) headerBytes else headerBytes + 4
    val byteArrayBase: Int get() = arrayLengthOffset + 4
    val instanceFieldsStart: Int get() = arrayLengthOffset

    companion object {
        /** GraalVM 21 to 25.1. */
        val WIDE = SvmHeapSpec(headerBytes = 8, reservedHeaderBits = 3, referenceBytes = 8, referenceShift = 0, heapBaseGap = 1L shl 20)

        /** Compressed references, identity hash in the header. */
        val NARROW = SvmHeapSpec(headerBytes = 4, reservedHeaderBits = 3, referenceBytes = 4, referenceShift = 3, heapBaseGap = 1L shl 19)

        /** GraalVM 25.4: compressed references, optional identity hash. Vtable slots are 4 bytes, so hubs end on both parities. */
        val OPTIONAL_HASH = SvmHeapSpec(
            headerBytes = 4, reservedHeaderBits = 5, referenceBytes = 4, referenceShift = 3, heapBaseGap = 1L shl 19, vtableShift = 2,
        )
    }
}

/** A field of a synthetic instance. */
internal sealed interface HeapField {
    data class IntValue(val value: Int) : HeapField

    /** A `java.lang.Class` constant: a reference to the hub of [typeName]. */
    data class ClassConstant(val typeName: String) : HeapField

    /** A reference to any section offset, also one where no object starts. */
    data class Reference(val target: Int) : HeapField
    data object Null : HeapField
}

internal const val CLASS = "java.lang.Class"
internal const val STRING = "java.lang.String"
internal const val OBJECT = "java.lang.Object"
internal const val OBJECT_ARRAY = "[Ljava.lang.Object;"
internal const val BYTE_ARRAY_ARRAY = "[[B"

/**
 * Writes an SVM image heap section and records what a correct reader must report for it. Sizes come from the object model below,
 * never from the reader under test.
 *
 * Properties that hold for every heap: upper halves of 8-byte headers and references are zero, vtable slots are zero, vtable
 * lengths vary, hubs have int fields that are always zero, GC bits vary, and identity hashes are never zero.
 */
internal class SvmHeapBuilder(
    val spec: SvmHeapSpec,
    leadingNullBytes: Int = 0,
    objectArrayShifts: Map<String, Int> =
        (if (spec.referenceBytes == 8) 3 else 2).let { mapOf(OBJECT_ARRAY to it, BYTE_ARRAY_ARRAY to it) },
    private val vtableLength: (index: Int) -> Int = { (it * 5 + 1) % 11 },
) {
    private class Hub(val offset: Int, val encoding: Int)

    private val hubs = LinkedHashMap<String, Hub>()
    private val totals = LinkedHashMap<String, SvmTypeStatistics>()
    private val stringOffsets = HashMap<String, Int>()
    private val writers = mutableListOf<(ByteArray) -> Unit>()
    private val hubFieldOffsets: List<Int>

    /** Offset of the first vtable slot in a hub. */
    val hubBase: Int
    private var objectIndex = 0

    var size: Int = 0
        private set
    var unattributedBytes: Long = 0
        private set

    init {
        var offset = spec.byteArrayBase
        hubFieldOffsets = spec.hubFields.map { field ->
            val width = when (field) {
                HubField.Name, HubField.NameCopy, HubField.ComponentType -> spec.referenceBytes
                else -> 4
            }
            align(offset, width).also { offset = it + width }
        }
        hubBase = align(offset, 8)

        if (leadingNullBytes > 0) gap(leadingNullBytes, fill = 0)
        type(CLASS, arrayEncoding(TAG_HYBRID, hubBase, spec.vtableShift))
        type(STRING, instanceEncoding(stringEnd))
        type("[B", byteArrayEncoding)
        type("int", 0)
        type("java.lang.Runnable", 1)
        type("java.util.AbstractList", 2)
        type(OBJECT, instanceEncoding(spec.instanceFieldsStart))
        type("[I", arrayEncoding(TAG_PRIMITIVE_ARRAY, align(spec.byteArrayBase, 4), 2), "int")
        type("[J", arrayEncoding(TAG_PRIMITIVE_ARRAY, align(spec.byteArrayBase, 8), 3))
        for ((name, shift) in objectArrayShifts) {
            val encoding = arrayEncoding(TAG_OBJECT_ARRAY, align(spec.byteArrayBase, spec.referenceBytes), shift)
            type(name, encoding, componentType = if (name == OBJECT_ARRAY) OBJECT else "[B")
        }
        instance(OBJECT)
    }

    private val byteArrayEncoding: Int get() = arrayEncoding(TAG_PRIMITIVE_ARRAY, spec.byteArrayBase, 0)

    private val stringEnd: Int
        get() = align(spec.instanceFieldsStart, 4).let { start ->
            // int hash first when references are 8 bytes, as the real field layouter does to fill the gap.
            if (spec.referenceBytes == 8) align(start + 4, 8) + 8 + 1 else start + 4 + 4 + 1
        }

    private val stringValueOffset: Int
        get() = if (spec.referenceBytes == 8) align(spec.instanceFieldsStart + 4, 8) else spec.instanceFieldsStart

    /** Adds a hub with its name string and the byte array behind it. */
    fun type(name: String, encoding: Int, componentType: String? = null, vtableLength: Int = this.vtableLength(hubs.size)) {
        require(name !in hubs) { "Duplicate type $name" }
        val typeId = hubs.size + 100
        hubs[name] = Hub(size, encoding)
        allocate(CLASS, hubBase + (maxOf(vtableLength, 0) shl spec.vtableShift)) { bytes, start ->
            bytes.putInt(start + spec.arrayLengthOffset, vtableLength)
            spec.hubFields.forEachIndexed { index, field ->
                val at = start + hubFieldOffsets[index]
                when (field) {
                    HubField.Name, HubField.NameCopy -> bytes.putReference(at, stringOffsets.getValue(name))
                    HubField.Encoding, HubField.EncodingCopy -> bytes.putInt(at, encoding)
                    HubField.TypeId -> bytes.putInt(at, typeId)
                    HubField.ZeroInt -> bytes.putInt(at, 0)
                    HubField.ComponentType -> componentType?.let { bytes.putReference(at, hubs.getValue(it).offset) }
                }
            }
        }
        string(name)
    }

    fun string(text: String) {
        val chars = text.encodeToByteArray()
        val stringOffset = size
        stringOffsets[text] = stringOffset
        var arrayOffset = 0
        allocate(STRING, stringEnd) { bytes, start -> bytes.putReference(start + stringValueOffset, arrayOffset) }
        arrayOffset = array("[B", chars.size) { bytes, base -> chars.copyInto(bytes, base) }
    }

    /** Declares an instance type whose fields have the shape of [fields]. */
    fun instanceType(name: String, vararg fields: HeapField) = type(name, instanceEncoding(fieldOffsets(fields.asList()).second))

    fun instance(typeName: String, vararg fields: HeapField): Int {
        val (offsets, end) = fieldOffsets(fields.asList())
        require(instanceEncoding(end) == hubs.getValue(typeName).encoding) { "Fields do not match the declared shape of $typeName" }
        return allocate(typeName, end) { bytes, start ->
            fields.forEachIndexed { index, field -> bytes.putField(start + offsets[index], field) }
        }
    }

    /** An array of [length] elements; [write] gets the absolute position of the first one. */
    fun array(typeName: String, length: Int, write: (ByteArray, Int) -> Unit = { _, _ -> }): Int {
        // Name strings of the first hubs are written before the hub of byte[] exists.
        val encoding = if (typeName == "[B") byteArrayEncoding else hubs.getValue(typeName).encoding
        val base = (encoding ushr 8) and 0xFFF
        val end = base + (length shl (encoding and 0xFF))
        return allocate(typeName, end) { bytes, start ->
            bytes.putInt(start + spec.arrayLengthOffset, length)
            write(bytes, start + base)
        }
    }

    fun intArray(vararg values: Int): Int =
        array("[I", values.size) { bytes, base -> values.forEachIndexed { i, value -> bytes.putInt(base + i * 4, value) } }

    fun classArray(vararg typeNames: String): Int = array(OBJECT_ARRAY, typeNames.size) { bytes, base ->
        typeNames.forEachIndexed { i, name -> bytes.putReference(base + i * spec.referenceBytes, hubs.getValue(name).offset) }
    }

    /** An `Object[]` with references to the section offsets [targets]. */
    fun objectArray(vararg targets: Int): Int = array(OBJECT_ARRAY, targets.size) { bytes, base ->
        targets.forEachIndexed { i, target -> bytes.putReference(base + i * spec.referenceBytes, target) }
    }

    /** The entries of a map from class names to classes: name, class, name, class, and so on. */
    fun classMap(vararg typeNames: String): Int = array(OBJECT_ARRAY, typeNames.size * 2) { bytes, base ->
        typeNames.forEachIndexed { i, name ->
            bytes.putReference(base + 2 * i * spec.referenceBytes, stringOffsets.getValue(name))
            bytes.putReference(base + (2 * i + 1) * spec.referenceBytes, hubs.getValue(name).offset)
        }
    }

    /** Bytes that belong to no object: chunk headers, card tables, null pages. */
    fun gap(length: Int, fill: Byte = -1) {
        require(length % 8 == 0)
        val start = size
        size += length
        unattributedBytes += length
        writers += { bytes -> bytes.fill(fill, start, start + length) }
    }

    fun hubOffset(typeName: String): Int = hubs.getValue(typeName).offset

    fun bytesOf(typeName: String): Long = totals.getValue(typeName).shallowBytes

    fun countOf(typeName: String): Long = totals.getValue(typeName).count

    fun build(): ByteArray = ByteArray(size).also { bytes -> writers.forEach { it(bytes) } }

    fun expected(sectionStart: Int): SvmImageHeap = SvmImageHeap(
        sectionRange = NativeByteRange(sectionStart, size),
        layout = SvmHeapLayout(
            headerBytes = spec.headerBytes,
            reservedHeaderBits = spec.reservedHeaderBits,
            referenceBytes = spec.referenceBytes,
            referenceShift = spec.referenceShift,
            heapBaseGap = spec.heapBaseGap,
            classHubOffset = hubOffset(CLASS).toLong(),
            hubNameOffset = hubFieldOffsets[spec.hubFields.indexOf(HubField.Name)],
            hubLayoutEncodingOffset = hubFieldOffsets[spec.hubFields.indexOf(HubField.Encoding)],
            arrayLengthOffset = spec.arrayLengthOffset,
        ),
        types = totals.values.sortedWith(compareByDescending<SvmTypeStatistics> { it.shallowBytes }.thenBy { it.typeName }),
        objectCount = totals.values.sumOf { it.count },
        unattributedBytes = unattributedBytes,
    )

    private fun fieldOffsets(fields: List<HeapField>): Pair<List<Int>, Int> {
        var offset = spec.instanceFieldsStart
        val offsets = fields.map { field ->
            val width = if (field is HeapField.IntValue) 4 else spec.referenceBytes
            align(offset, width).also { offset = it + width }
        }
        return offsets to offset
    }

    /** [end] is the offset just past the last field or element, before any trailing identity hash. */
    private fun allocate(typeName: String, end: Int, write: (ByteArray, Int) -> Unit): Int {
        val start = size
        val index = objectIndex++
        val hashOffset = if (spec.optionalHash) align(end, 4) else spec.headerBytes
        val objectSize = if (spec.optionalHash) align(hashOffset + 4, 8) else align(end, 8)
        size += objectSize
        val previous = totals[typeName] ?: SvmTypeStatistics(typeName, 0, 0)
        totals[typeName] = previous.copy(count = previous.count + 1, shallowBytes = previous.shallowBytes + objectSize)
        writers += { bytes ->
            bytes.putHeader(start, hubs.getValue(typeName).offset, gcBits = index % 4)
            // Large enough that no hash can be mistaken for a header or a reference into the section.
            bytes.putInt(start + hashOffset, 0x40000000 + index * 7919)
            write(bytes, start)
        }
        return start
    }

    private fun instanceEncoding(end: Int): Int = align(end, 8)

    private fun ByteArray.putField(at: Int, field: HeapField) = when (field) {
        is HeapField.IntValue -> putInt(at, field.value)
        is HeapField.ClassConstant -> putReference(at, hubs.getValue(field.typeName).offset)
        is HeapField.Reference -> putReference(at, field.target)
        HeapField.Null -> Unit
    }

    private fun ByteArray.putHeader(at: Int, hubOffset: Int, gcBits: Int) {
        val relative = spec.heapBaseGap + hubOffset
        val header = if (spec.optionalHash) (relative shl 2) or (HASH_IN_FIELD shl 3) or gcBits.toLong() else relative or gcBits.toLong()
        putUnsigned(at, header, spec.headerBytes)
    }

    fun ByteArray.putReference(at: Int, targetOffset: Int) =
        putUnsigned(at, (spec.heapBaseGap + targetOffset) shr spec.referenceShift, spec.referenceBytes)

    companion object {
        const val TAG_PRIMITIVE_ARRAY = 0b111
        const val TAG_OBJECT_ARRAY = 0b101
        const val TAG_HYBRID = 0b110
        private const val HASH_IN_FIELD = 0b10L

        fun arrayEncoding(tag: Int, base: Int, shift: Int): Int = (tag shl 29) or (base shl 8) or shift
    }
}

internal fun align(value: Int, alignment: Int): Int = (value + alignment - 1) / alignment * alignment

internal fun ByteArray.putUnsigned(at: Int, value: Long, width: Int) {
    for (i in 0 until width) this[at + i] = (value ushr (8 * i)).toByte()
}

internal fun ByteArray.putInt(at: Int, value: Int) = putUnsigned(at, value.toLong(), 4)
