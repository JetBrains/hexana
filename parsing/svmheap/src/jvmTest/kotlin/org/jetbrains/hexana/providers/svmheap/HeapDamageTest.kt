package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseSuccess
import org.junit.Assume.assumeTrue
import java.util.Locale
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Changes the length of one array in a real image and checks whether the read notices. */
class HeapDamageTest {
    @Test
    fun `detects most arrays lengthened by one element`() {
        for (fixture in FIXTURES) {
            val outcomes = DamagedFixture(fixture).outcomes(Damage.OneElementLonger, count = 100)
            assertTrue(
                outcomes.wrongCounts > 0 && outcomes.caught * 100 >= outcomes.wrongCounts * 90,
                "$fixture: caught ${outcomes.caught} of ${outcomes.wrongCounts} arrays that would give wrong counts",
            )
        }
    }

    /** Prints the table for `test-data/README.md`. */
    @Test
    fun `measures damage detection`() {
        assumeMeasuring()
        println("| Fixture | Damage | Caught / wrong counts | Share | Failed with another code | Same counts |")
        println("|---|---|---|---|---|---|")
        for (fixture in FIXTURES) {
            val image = DamagedFixture(fixture)
            for (damage in Damage.entries) {
                with(image.outcomes(damage, count = 2000)) {
                    val share = "%.1f%%".format(Locale.ROOT, caught * 100.0 / wrongCounts)
                    println("| $fixture | ${damage.title} | $caught / $wrongCounts | $share | $otherFailures | $sameCounts |")
                }
            }
        }
    }
}

/** In a class of its own, so that it can run in a JVM where nothing else ran before. */
class HeapReadTimeTest {
    @Test
    fun `measures read time`() {
        assumeMeasuring()
        for (fixture in FIXTURES) {
            val bytes = fixtureImage(fixture).toCommonByteBuffer()
            fun read() = assertIs<NativeParseSuccess<SvmImageHeap>>(SvmImageHeapReader.read(bytes))
            repeat(20) { read() }
            val nanos = List(101) {
                val start = System.nanoTime()
                read()
                System.nanoTime() - start
            }
            println("$fixture median read time %.2f ms".format(Locale.ROOT, nanos.sorted()[50] / 1e6))
        }
    }
}

private val FIXTURES = listOf("ce-21", "ce-25")

private fun assumeMeasuring() = assumeTrue("HEXANA_HEAP_DAMAGE is not set", !System.getenv("HEXANA_HEAP_DAMAGE").isNullOrBlank())

private enum class Damage(val title: String) {
    OneElementLonger("Length + 1 element") {
        override fun newLength(length: Int, indexShift: Int, random: Random) = length + 1
    },
    SlightlyLonger("Longer by 1 to 24 bytes, at least one element") {
        override fun newLength(length: Int, indexShift: Int, random: Random) = length + maxOf(1, random.nextInt(1, 25) shr indexShift)
    },
    MuchLonger("Longer by 25 to 4096 bytes, at least one element") {
        override fun newLength(length: Int, indexShift: Int, random: Random) = length + maxOf(1, random.nextInt(25, 4097) shr indexShift)
    },
    FlippedBit("One flipped bit in the length") {
        override fun newLength(length: Int, indexShift: Int, random: Random) = length xor (1 shl random.nextInt(32))
    },
    Shorter("Shorter") {
        override fun newLength(length: Int, indexShift: Int, random: Random) = if (length == 0) 0 else random.nextInt(length)
    }, ;

    abstract fun newLength(length: Int, indexShift: Int, random: Random): Int
}

private class Outcomes(val caught: Int, val otherFailures: Int, val sameCounts: Int, private val undetected: Int) {
    /** Reads that give wrong counts without the check. */
    val wrongCounts: Int get() = caught + undetected
}

private class DamagedFixture(private val fixture: String) {
    private class HeapArray(val lengthPosition: Int, val length: Int, val encoding: LayoutEncoding) {
        fun sizeWith(length: Int): Long = (encoding.baseOffset + (length.toLong() shl encoding.indexShift) + 7) and -8L
    }

    private class Change(val lengthPosition: Int, val newLength: Int)

    private enum class Outcome { Caught, OtherFailure, SameCounts, WrongCounts }

    private val image = fixtureImage(fixture)
    private val original = assertIs<NativeParseSuccess<SvmImageHeap>>(SvmImageHeapReader.read(image.toCommonByteBuffer())).value
    private val arrays = findArrays()

    /** Damages [count] random arrays, one per read. The same arguments always select the same damage. */
    fun outcomes(damage: Damage, count: Int): Outcomes {
        val random = Random(20261223 + damage.ordinal)
        val changes = List(count) { change(damage, random) }
        val chunkSize = maxOf(1, count / Runtime.getRuntime().availableProcessors())
        val outcomes = changes.chunked(chunkSize).parallelStream().map(::readAll).toList().flatten().groupingBy { it }.eachCount()
        return Outcomes(
            caught = outcomes[Outcome.Caught] ?: 0,
            otherFailures = outcomes[Outcome.OtherFailure] ?: 0,
            sameCounts = outcomes[Outcome.SameCounts] ?: 0,
            undetected = outcomes[Outcome.WrongCounts] ?: 0,
        )
    }

    /** Draws again if alignment hides the change. */
    private fun change(damage: Damage, random: Random): Change {
        while (true) {
            val array = arrays.random(random)
            val newLength = damage.newLength(array.length, array.encoding.indexShift, random)
            if (array.sizeWith(newLength) != array.sizeWith(array.length)) return Change(array.lengthPosition, newLength)
        }
    }

    private fun readAll(changes: List<Change>): List<Outcome> {
        val bytes = image.copyOf()
        return changes.map { change ->
            val at = change.lengthPosition
            bytes.putInt(at, change.newLength)
            val result = try {
                SvmImageHeapReader.read(bytes.toCommonByteBuffer())
            } catch (e: Throwable) {
                throw AssertionError("$fixture: length ${change.newLength} at file offset $at", e)
            }
            image.copyInto(bytes, at, at, at + 4)
            when (result) {
                is NativeParseFailure ->
                    if (result.diagnostics.single().code == "svmheap.reference_inside_object") Outcome.Caught else Outcome.OtherFailure
                is NativeParseSuccess -> if (result.value.types == original.types) Outcome.SameCounts else Outcome.WrongCounts
            }
        }
    }

    /** All arrays of the undamaged image, found by a walk for the layout of the fixtures: 8-byte headers without an optional hash. */
    private fun findArrays(): List<HeapArray> {
        val layout = original.layout
        assertEquals(listOf(8, 3), listOf(layout.headerBytes, layout.reservedHeaderBits))
        val section = SvmHeapSection(image.toCommonByteBuffer(), original.sectionRange)
        val hubs = assertIs<NativeParseSuccess<SvmHeapCalibration>>(SvmHeapCalibrator(section).calibrate()).value.hubs
        val found = mutableListOf<HeapArray>()
        var objectCount = 0L
        var position = 0L
        while (position < section.size) {
            val encoding = hubs[section.hubPosition(position, layout.reservedHeaderBits, layout.heapBaseGap)]?.encoding
                ?.takeIf { section.unsignedInt(position + 4) == 0L && (it.isInstance || it.isArrayLike) }
            if (encoding == null) {
                position += 8
                continue
            }
            objectCount++
            if (encoding.isInstance) {
                position += encoding.value
                continue
            }
            val lengthPosition = position + layout.arrayLengthOffset
            val array = HeapArray(
                lengthPosition = original.sectionRange.offset + lengthPosition.toInt(),
                length = section.unsignedInt(lengthPosition).toInt(),
                encoding = encoding,
            )
            // Hubs are encoded like arrays, their length is that of the vtable.
            if (encoding.tag == LayoutEncoding.TAG_OBJECT_ARRAY || encoding.tag == LayoutEncoding.TAG_PRIMITIVE_ARRAY) found += array
            position += array.sizeWith(array.length)
        }
        assertEquals(original.objectCount, objectCount, "$fixture: this walk and the reader disagree")
        return found
    }
}
