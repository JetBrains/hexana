package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.parsing.common.NativeParseResult
import org.jetbrains.hexana.parsing.common.nativeParseFailure
import org.jetbrains.hexana.parsing.common.nativeParseSuccess

internal class SvmHub(val name: String, val encoding: LayoutEncoding)

/** The object layout and all named hubs, keyed by their position in the section. */
internal class SvmHeapCalibration(val layout: SvmHeapLayout, val hubs: Map<Long, SvmHub>)

/**
 * Derives the object layout from the heap itself. The anchor is the hub of `java.lang.Class`: it is itself a `Class`, so its header
 * points to itself. Everything else follows from hubs whose names are known. No GraalVM version is involved, because the same
 * version can be built with different layouts.
 */
internal class SvmHeapCalibrator(private val section: SvmHeapSection) {
    fun calibrate(): NativeParseResult<SvmHeapCalibration> {
        val calibrations = selfDescribingHubs().flatMap(::nameLayouts).flatMap(::calibrations)
        return when (calibrations.size) {
            0 -> nativeParseFailure(
                code = "svmheap.layout_not_recognized",
                message = "No known object layout fits the SVM image heap.",
                range = section.range,
            )
            1 -> nativeParseSuccess(calibrations.single())
            else -> nativeParseFailure(
                code = "svmheap.layout_ambiguous",
                message = "Several object layouts fit the SVM image heap: ${calibrations.take(4).map { it.layout }}",
                range = section.range,
            )
        }
    }

    /** A position whose header points to itself under the given header codec. */
    private class ClassHub(val position: Long, val reservedHeaderBits: Int, val heapBaseGap: Long)

    /** Where names are found: hub to `String` to `byte[]`. */
    private class NameLayout(
        val classHub: ClassHub,
        val referenceShift: Int,
        val hubNameOffset: Int,
        val stringValueOffset: Int,
        val byteArrayBase: Int,
        val stringHub: Long,
        val byteArrayHub: Long,
    ) {
        /** The length is the int directly before the first byte, and at the same offset in all arrays. */
        val arrayLengthOffset: Int get() = byteArrayBase - 4
    }

    private fun selfDescribingHubs(): List<ClassHub> = buildList {
        for (position in 0 until section.size step 8) {
            for (reservedHeaderBits in RESERVED_HEADER_BITS) {
                val gap = section.hubPosition(position, reservedHeaderBits, heapBaseGap = 0) - position
                if (isCandidateGap(gap)) add(ClassHub(position, reservedHeaderBits, gap))
            }
        }
    }

    /** 0, 4 KiB, 16 KiB, 64 KiB, and powers of two from 128 KiB to 32 MiB. */
    private fun isCandidateGap(gap: Long): Boolean = when (gap) {
        0L, 0x1000L, 0x4000L, 0x10000L -> true
        else -> gap in 0x20000L..0x2000000L && gap and (gap - 1) == 0L
    }

    private fun nameLayouts(classHub: ClassHub): List<NameLayout> = buildList {
        for (referenceShift in REFERENCE_SHIFTS) {
            for (hubNameOffset in 4 until MAX_HUB_FIELDS_SIZE step 4) {
                val string = reference(classHub, referenceShift, classHub.position + hubNameOffset) ?: continue
                for (stringValueOffset in 4 until MAX_STRING_SIZE step 4) {
                    val array = reference(classHub, referenceShift, string + stringValueOffset) ?: continue
                    for (byteArrayBase in 8..MAX_BYTE_ARRAY_BASE step 4) {
                        val names = NameLayout(
                            classHub, referenceShift, hubNameOffset, stringValueOffset, byteArrayBase,
                            stringHub = hubPosition(classHub, string),
                            byteArrayHub = hubPosition(classHub, array),
                        )
                        if (names.describesItself()) add(names)
                    }
                }
            }
        }
    }

    private fun NameLayout.describesItself(): Boolean =
        hubName(classHub.position) == "java.lang.Class" &&
            hubName(stringHub) == "java.lang.String" &&
            hubName(byteArrayHub) == "[B"

    /** The name of the hub at [position], or `null` if there is no hub with a readable name. */
    private fun NameLayout.hubName(position: Long): String? {
        if (hubPosition(classHub, position) != classHub.position) return null
        val string = reference(classHub, referenceShift, position + hubNameOffset) ?: return null
        if (hubPosition(classHub, string) != stringHub) return null
        val array = reference(classHub, referenceShift, string + stringValueOffset) ?: return null
        if (hubPosition(classHub, array) != byteArrayHub) return null
        val length = section.unsignedInt(array + arrayLengthOffset)
        if (length !in 1..MAX_NAME_BYTES) return null
        return section.bytes(array + byteArrayBase, length.toInt())?.let(::decodeName)
    }

    /** One calibration per hub slot that can hold `layoutEncoding`. */
    private fun calibrations(names: NameLayout): List<SvmHeapCalibration> {
        val classHub = names.classHub
        val hubNames = LinkedHashMap<Long, String>()
        for (position in 0 until section.size step 8) {
            names.hubName(position)?.let { hubNames[position] = it }
        }
        // The upper half of an 8-byte header is zero. After a 4-byte header comes an identity hash or the vtable length, and those
        // are not zero in every hub.
        val wideHeader = classHub.reservedHeaderBits == 3 && hubNames.keys.all { section.unsignedInt(it + 4) == 0L }
        val headerBytes = if (wideHeader) 8 else 4

        return (headerBytes until MAX_HUB_FIELDS_SIZE step 4).mapNotNull { encodingOffset ->
            val hubs = hubNames.mapValues { (position, name) -> SvmHub(name, encodingAt(position + encodingOffset)) }
            val referenceBytes = referenceBytes(names, hubs) ?: return@mapNotNull null
            if (referenceBytes == 8 && !hasZeroUpperHalves(names, hubNames.keys)) return@mapNotNull null
            val layout = SvmHeapLayout(
                headerBytes = headerBytes,
                reservedHeaderBits = classHub.reservedHeaderBits,
                referenceBytes = referenceBytes,
                referenceShift = names.referenceShift,
                heapBaseGap = classHub.heapBaseGap,
                classHubOffset = classHub.position,
                hubNameOffset = names.hubNameOffset,
                hubLayoutEncodingOffset = encodingOffset,
                arrayLengthOffset = names.arrayLengthOffset,
            )
            SvmHeapCalibration(layout, hubs)
        }
    }

    /** The reference width from the index shift of object arrays, or `null` if [hubs] do not have plausible encodings. */
    private fun referenceBytes(names: NameLayout, hubs: Map<Long, SvmHub>): Int? {
        val byteArray = hubs.getValue(names.byteArrayHub).encoding
        val string = hubs.getValue(names.stringHub).encoding
        if (!byteArray.isPrimitiveArray(indexShift = 0) || byteArray.baseOffset != names.byteArrayBase) return null
        if (!string.isInstance || string.value % 8 != 0) return null
        val fitsPrimitiveArrays = hubs.values.all {
            when (it.name) {
                "[I" -> it.encoding.isPrimitiveArray(indexShift = 2)
                "[J" -> it.encoding.isPrimitiveArray(indexShift = 3)
                else -> true
            }
        }
        if (!fitsPrimitiveArrays) return null

        val objectArrayShifts = hubs.values
            .filter { it.encoding.tag == LayoutEncoding.TAG_OBJECT_ARRAY && (it.name.startsWith("[L") || it.name.startsWith("[[")) }
            .mapTo(HashSet()) { it.encoding.indexShift }
        return when (objectArrayShifts.singleOrNull()) {
            2 -> 4
            3 -> 8
            else -> null
        }
    }

    private fun LayoutEncoding.isPrimitiveArray(indexShift: Int): Boolean =
        tag == LayoutEncoding.TAG_PRIMITIVE_ARRAY && this.indexShift == indexShift

    private fun hasZeroUpperHalves(names: NameLayout, hubs: Collection<Long>): Boolean = hubs.all { hub ->
        val nameSlot = hub + names.hubNameOffset
        val string = reference(names.classHub, names.referenceShift, nameSlot)
        section.unsignedInt(nameSlot + 4) == 0L &&
            string != null && section.unsignedInt(string + names.stringValueOffset + 4) == 0L
    }

    private fun encodingAt(position: Long): LayoutEncoding {
        val value = section.unsignedInt(position)
        // 0 is one of the special values: a hub cut off by the section end has no instances.
        return LayoutEncoding(if (value < 0) 0 else value.toInt())
    }

    private fun hubPosition(classHub: ClassHub, position: Long): Long =
        section.hubPosition(position, classHub.reservedHeaderBits, classHub.heapBaseGap)

    /** Target of the reference at [position], or `null` if it is null or does not point to an object position in the section. */
    private fun reference(classHub: ClassHub, referenceShift: Int, position: Long): Long? {
        val value = section.unsignedInt(position)
        if (value <= 0) return null
        val target = (value shl referenceShift) - classHub.heapBaseGap
        return target.takeIf { it in 0 until section.size && it % 8 == 0L }
    }

    private companion object {
        val RESERVED_HEADER_BITS = intArrayOf(3, 5)
        val REFERENCE_SHIFTS = intArrayOf(0, 3)
        const val MAX_HUB_FIELDS_SIZE = 256
        const val MAX_STRING_SIZE = 32
        const val MAX_BYTE_ARRAY_BASE = 24

        /** JVM class names are at most 65535 bytes long; compact strings can double that. */
        const val MAX_NAME_BYTES = 2L * 65535
    }
}

/** Latin-1, or UTF-16LE if every second byte is zero. `null` for bytes that cannot be a class name. */
private fun decodeName(bytes: ByteArray): String? {
    val isUtf16 = bytes.size % 2 == 0 && (1 until bytes.size step 2).all { bytes[it] == 0.toByte() }
    val step = if (isUtf16) 2 else 1
    val name = CharArray(bytes.size / step) { (bytes[it * step].toInt() and 0xFF).toChar() }.concatToString()
    return name.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
}
