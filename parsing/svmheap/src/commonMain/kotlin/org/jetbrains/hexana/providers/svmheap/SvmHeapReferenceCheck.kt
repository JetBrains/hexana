package org.jetbrains.hexana.providers.svmheap

/**
 * Looks for a reference that points inside an object, which happens when an array with a wrong length covers its neighbours.
 *
 * Many words only look like such a reference, for example function pointers. Elements of object arrays are always references. For
 * fields, the heap itself shows which ones are: the words of one slot, that is one offset in all objects of one hub, are judged together.
 */
internal class SvmHeapReferenceCheck(private val section: SvmHeapSection, private val calibration: SvmHeapCalibration) {
    private val layout = calibration.layout
    private val referenceBytes = layout.referenceBytes
    private val firstSlotOffset = (layout.headerBytes + referenceBytes - 1) / referenceBytes * referenceBytes

    /** One state per 8 section bytes. Everything that is not marked is inside an object. */
    private val states = ByteArray(((section.size + 7) / 8).toInt())

    fun markObject(position: Long) {
        states[(position / 8).toInt()] = OBJECT_START
    }

    fun markUnattributed(position: Long) {
        states[(position / 8).toInt()] = UNATTRIBUTED
    }

    /** Describes a reference that points inside an object, or returns `null` if there is none. Call it after all positions are marked. */
    fun findReferenceInsideObject(): String? {
        // In section order, so that the same file always gives the same message.
        val counts = LinkedHashMap<SvmHub, SlotCounts>()
        forEachObject { position, hub ->
            if (hub.encoding.tag == LayoutEncoding.TAG_OBJECT_ARRAY) {
                findElementInsideObject(position, hub)?.let { return describe(hub, position, it) }
            } else {
                val slotCount = slotCount(hub.encoding)
                if (slotCount > 0) count(position, counts.getOrPut(hub) { SlotCounts(slotCount) })
            }
        }
        val suspects = counts.mapValues { (_, slots) -> slots.suspects() }.filterValues { it.isNotEmpty() }
        if (suspects.isEmpty()) return null

        forEachObject { position, hub -> suspects[hub]?.removeAll { !it.add(position) } }
        for ((hub, slots) in suspects) {
            val slot = slots.firstOrNull { it.holdsReferences() } ?: continue
            return describe(hub, slot.firstBadObject, slot.offset)
        }
        return null
    }

    private inline fun forEachObject(action: (position: Long, hub: SvmHub) -> Unit) {
        for (index in states.indices) {
            if (states[index] != OBJECT_START) continue
            val position = index * 8L
            action(position, calibration.hubs.getValue(section.hubPosition(position, layout.reservedHeaderBits, layout.heapBaseGap)))
        }
    }

    /** Offset of the first bad element in the object array at [position]. An identity hash can follow the last element. */
    private fun findElementInsideObject(position: Long, hub: SvmHub): Long? {
        val length = section.unsignedInt(position + layout.arrayLengthOffset)
        val start = hub.encoding.baseOffset.toLong()
        for (offset in start until start + (length shl hub.encoding.indexShift) step referenceBytes.toLong()) {
            if (stateOfTarget(wordAt(position + offset)) == INSIDE_OBJECT) return offset
        }
        return null
    }

    /** Number of slots in the fixed part of an object. The vtable of a hub and the elements of a primitive array hold no references. */
    private fun slotCount(encoding: LayoutEncoding): Int {
        val end = when {
            encoding.isInstance -> encoding.value.toLong()
            encoding.tag == LayoutEncoding.TAG_PRIMITIVE_ARRAY -> return 0
            else -> encoding.baseOffset.toLong()
        }
        return ((end - firstSlotOffset) / referenceBytes).toInt()
    }

    private fun count(position: Long, counts: SlotCounts) {
        for (slot in counts.exact.indices) {
            when (stateOfTarget(wordAt(position + offsetOf(slot)))) {
                OBJECT_START -> counts.exact[slot]++
                INSIDE_OBJECT -> counts.inside[slot]++
            }
        }
    }

    private fun offsetOf(slot: Int): Long = firstSlotOffset + slot.toLong() * referenceBytes

    private fun wordAt(position: Long): Long {
        val low = section.unsignedInt(position)
        return if (referenceBytes == 8) (section.unsignedInt(position + 4) shl 32) or low else low
    }

    /** State of the position that [word] refers to, or [NO_TARGET] if it is null or cannot be a reference into the section. */
    private fun stateOfTarget(word: Long): Byte {
        if (word == 0L || word ushr 32 != 0L) return NO_TARGET
        val target = (word shl layout.referenceShift) - layout.heapBaseGap
        return if (target in 0 until section.size && target % 8 == 0L) states[(target / 8).toInt()] else NO_TARGET
    }

    private fun describe(hub: SvmHub, position: Long, offset: Long): String =
        "A reference in ${hub.name} at offset $offset (section offset ${position + offset}) points inside an object. " +
            "The size of an object is probably wrong."

    /** How many words of each slot point to the start and to the inside of an object. */
    private inner class SlotCounts(slotCount: Int) {
        val exact = IntArray(slotCount)
        val inside = IntArray(slotCount)

        /** The few slots that are worth collecting distinct values for: the others cannot reach the share, even with one inside value. */
        fun suspects(): MutableList<SuspectSlot> =
            exact.indices.filter { inside[it] > 0 && isReferenceShare(exact[it], exact[it] + 1) }
                .mapTo(mutableListOf()) { SuspectSlot(offsetOf(it), exact[it]) }
    }

    private inner class SuspectSlot(val offset: Long, private val exactWords: Int) {
        private val values = HashSet<Long>()
        private var exactValues = 0
        var firstBadObject = -1L
            private set

        /** Returns `false` once the slot has too many other values to reach the share, even if all its exact words are distinct. */
        fun add(position: Long): Boolean {
            val word = wordAt(position + offset)
            if (word == 0L || !values.add(word)) return true
            when (stateOfTarget(word)) {
                OBJECT_START -> exactValues++
                INSIDE_OBJECT -> if (firstBadObject < 0) firstBadObject = position
            }
            return isReferenceShare(exactWords, exactWords + values.size - exactValues)
        }

        fun holdsReferences(): Boolean = isReferenceShare(exactValues, values.size)
    }

    private fun isReferenceShare(exact: Int, all: Int): Boolean = exact * 100L >= all * MIN_EXACT_PERCENT

    private companion object {
        const val INSIDE_OBJECT: Byte = 0
        const val OBJECT_START: Byte = 1
        const val UNATTRIBUTED: Byte = 2
        const val NO_TARGET: Byte = 3

        /**
         * A slot holds references if this share of its distinct values points to an object start. One value inside an object therefore
         * needs at least 19 that point to a start. Function pointers repeat, so one that hits an object start by chance does so in many
         * objects, and counting words would reject valid images. Measured in `test-data/README.md`.
         */
        const val MIN_EXACT_PERCENT = 95L
    }
}
