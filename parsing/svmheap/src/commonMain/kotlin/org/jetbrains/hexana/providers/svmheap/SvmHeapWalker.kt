package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseResult
import org.jetbrains.hexana.parsing.common.nativeParseFailure
import org.jetbrains.hexana.parsing.common.nativeParseSuccess

/**
 * Counts objects by walking the section from object to object. Counting every word that looks like a header would also count
 * `Class` constants in fields, which can have the same bits.
 */
internal class SvmHeapWalker(private val section: SvmHeapSection, private val calibration: SvmHeapCalibration) {
    private val layout = calibration.layout
    private val hubs = calibration.hubs
    private val hashAfterFields: Set<SvmHub> = findTypesWithHashAfterFields()

    fun walk(): NativeParseResult<SvmImageHeap> {
        val totals = HashMap<String, Totals>()
        val referenceCheck = SvmHeapReferenceCheck(section, calibration)
        val enclosedHubs = hubs.keys.toMutableSet()
        var reachedHubs = 0
        var unattributedBytes = 0L
        var gapStart = 0L
        var largestGapStart = 0L
        var largestGapSize = 0L
        var position = 0L

        fun endGap() {
            if (position - gapStart > largestGapSize) {
                largestGapStart = gapStart
                largestGapSize = position - gapStart
            }
        }

        while (position < section.size) {
            enclosedHubs -= position
            val hub = hubOf(position)
            val size = if (hub == null) NO_SIZE else objectSize(position, hub)
            if (hub == null || size == NO_SIZE) {
                // The last step can be shorter: nothing requires the section size to be a multiple of 8.
                val step = minOf(8L, section.size - position)
                referenceCheck.markUnattributed(position)
                unattributedBytes += step
                position += step
                continue
            }
            endGap()
            referenceCheck.markObject(position)
            if (position in hubs) reachedHubs++
            totals.getOrPut(hub.name, ::Totals).add(size)
            position += size
            gapStart = position
        }
        endGap()

        val realHubs = hubs.keys - findUnreferenced(enclosedHubs)
        if (reachedHubs != realHubs.size || unattributedBytes * 100 > section.size * MAX_UNATTRIBUTED_PERCENT) {
            return incomplete(
                "Reached $reachedHubs of ${realHubs.size} hubs. $unattributedBytes of ${section.size} bytes belong to no object, " +
                    "the largest run is $largestGapSize bytes at section offset $largestGapStart.",
            )
        }
        referenceCheck.findReferenceInsideObject()?.let { message ->
            return nativeParseFailure(code = "svmheap.reference_inside_object", message = message, range = section.range)
        }
        val types = totals
            .map { (name, total) -> SvmTypeStatistics(name, total.count, total.bytes) }
            .sortedWith(compareByDescending<SvmTypeStatistics> { it.shallowBytes }.thenBy { it.typeName })
        return nativeParseSuccess(
            SvmImageHeap(
                sectionRange = section.range,
                layout = layout,
                types = types,
                objectCount = types.sumOf { it.count },
                unattributedBytes = unattributedBytes,
            ),
        )
    }

    private class Totals {
        var count = 0L
            private set
        var bytes = 0L
            private set

        fun add(size: Long) {
            count++
            bytes += size
        }
    }

    /**
     * The [enclosed] positions that no header and no reference points to. Such a position is not a hub but a slot of the object
     * around it: a `java.lang.Class` constant with a string constant where a hub has its name. A real hub inside another object
     * means that the size of that object is wrong, and real hubs are referenced.
     */
    private fun findUnreferenced(enclosed: Set<Long>): Set<Long> {
        if (enclosed.isEmpty()) return emptySet()
        val unreferenced = enclosed.toMutableSet()
        for (position in 0 until section.size step layout.referenceBytes.toLong()) {
            unreferenced -= section.hubPosition(position, layout.reservedHeaderBits, layout.heapBaseGap)
            unreferenced -= (section.unsignedInt(position) shl layout.referenceShift) - layout.heapBaseGap
        }
        return unreferenced
    }

    private fun incomplete(message: String): NativeParseFailure =
        nativeParseFailure(code = "svmheap.walk_incomplete", message = message, range = section.range)

    private fun hubOf(position: Long): SvmHub? {
        val hub = hubs[section.hubPosition(position, layout.reservedHeaderBits, layout.heapBaseGap)] ?: return null
        return hub.takeIf { layout.headerBytes == 4 || section.unsignedInt(position + 4) == 0L }
    }

    /** Size of the object of type [hub] at [position], or [NO_SIZE] if no such object fits there. */
    private fun objectSize(position: Long, hub: SvmHub): Long {
        val encoding = hub.encoding
        val hasHashField = hasHashField(position)
        val size = when {
            encoding.isInstance -> encoding.value + if (hasHashField && hub in hashAfterFields) 8L else 0L
            encoding.isArrayLike -> {
                val length = section.unsignedInt(position + layout.arrayLengthOffset)
                if (length !in 0..Int.MAX_VALUE || encoding.indexShift > MAX_INDEX_SHIFT) return NO_SIZE
                val end = encoding.baseOffset + (length shl encoding.indexShift)
                if (hasHashField) align(align(end, 4) + 4, 8) else align(end, 8)
            }
            else -> return NO_SIZE
        }
        return if (size >= 8 && size % 8 == 0L && size <= section.size - position) size else NO_SIZE
    }

    /** With 5 reserved bits, header bits 3-4 tell whether the object has an identity hash field. */
    private fun hasHashField(position: Long): Boolean =
        layout.reservedHeaderBits == 5 && (section.unsignedInt(position) ushr 3) and 0b11L == HASH_IN_FIELD

    /**
     * An optional identity hash is stored in a gap between fields or after them, where it can make the object 8 bytes longer. The
     * choice is the same for all instances of a type, so each instance votes with the position of the object after it.
     */
    private fun findTypesWithHashAfterFields(): Set<SvmHub> {
        if (layout.reservedHeaderBits != 5) return emptySet()
        val votes = HashMap<SvmHub, Int>()
        for (position in 0 until section.size step 8) {
            val hub = hubOf(position) ?: continue
            if (!hub.encoding.isInstance || !hasHashField(position)) continue
            val end = position + hub.encoding.value
            val vote = when {
                hubOf(end) != null -> -1
                section.unsignedInt(end) > 0 && hubOf(end + 8) != null -> 1
                else -> continue
            }
            votes[hub] = (votes[hub] ?: 0) + vote
        }
        return votes.filterValues { it > 0 }.keys
    }

    private fun align(value: Long, alignment: Long): Long = (value + alignment - 1) and -alignment

    private companion object {
        const val NO_SIZE = -1L
        const val HASH_IN_FIELD = 0b10L
        const val MAX_INDEX_SHIFT = 30

        /** The fixtures have 0.6% and 6.6%, see `test-data/README.md`. */
        const val MAX_UNATTRIBUTED_PERCENT = 10
    }
}
