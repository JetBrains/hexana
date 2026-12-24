package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeParseFailure
import org.jetbrains.hexana.parsing.common.NativeParseSuccess
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SvmImageHeapReaderTest {
    @Test
    fun `derives eight byte widths when upper halves are zero`() {
        val layout = assertReads(SvmHeapBuilder(SvmHeapSpec.WIDE)).layout
        assertEquals(8, layout.headerBytes)
        assertEquals(8, layout.referenceBytes)
    }

    @Test
    fun `derives four byte widths`() {
        for (referenceShift in listOf(0, 3)) {
            val layout = assertReads(SvmHeapBuilder(SvmHeapSpec.NARROW.copy(referenceShift = referenceShift))).layout
            assertEquals(3, layout.reservedHeaderBits)
            assertEquals(4, layout.headerBytes)
            assertEquals(4, layout.referenceBytes)
            assertEquals(referenceShift, layout.referenceShift)
        }
    }

    @Test
    fun `fails without object array hub`() {
        for (spec in PRESETS) {
            assertFails("svmheap.layout_not_recognized", SvmHeapBuilder(spec, objectArrayShifts = emptyMap()))
            assertFails(
                "svmheap.layout_not_recognized",
                SvmHeapBuilder(spec, objectArrayShifts = mapOf(OBJECT_ARRAY to 3, BYTE_ARRAY_ARRAY to 2)),
            )
        }
    }

    @Test
    fun `sizes hubs with zero filled vtables`() {
        // Hub fields end at the same offset, so only the length explains the difference.
        val short = SvmHeapBuilder(SvmHeapSpec.WIDE, vtableLength = { 0 })
        val long = SvmHeapBuilder(SvmHeapSpec.WIDE, vtableLength = { it * 3 })
        assertEquals(short.countOf(CLASS), long.countOf(CLASS))
        assertTrue(long.bytesOf(CLASS) > short.bytesOf(CLASS))
        for (builder in listOf(short, long)) {
            assertEquals(builder.bytesOf(CLASS), assertReads(builder).statistics(CLASS).shallowBytes)
        }
    }

    @Test
    fun `sizes hubs followed by identity hash`() {
        // Even lengths end on an 8-byte boundary, so the hash adds 8 bytes. Odd lengths leave room for it.
        for (length in 0..3) {
            val builder = SvmHeapBuilder(SvmHeapSpec.OPTIONAL_HASH, vtableLength = { length })
            assertEquals(builder.bytesOf(CLASS), assertReads(builder).statistics(CLASS).shallowBytes, "vtable length $length")
        }
        assertReads(SvmHeapBuilder(SvmHeapSpec.OPTIONAL_HASH.copy(vtableShift = 3)))
    }

    @Test
    fun `sizes instances with hash in gap and after fields`() {
        val builder = SvmHeapBuilder(SvmHeapSpec.OPTIONAL_HASH)
        val one = HeapField.IntValue(1)
        builder.instanceType("example.HashInGap", HeapField.Null, one)
        builder.instanceType("example.HashAfterFields", HeapField.Null, one, one)
        repeat(5) {
            builder.instance("example.HashInGap", HeapField.Null, one)
            builder.instance("example.HashAfterFields", HeapField.Null, one, one)
        }
        // The vote needs a following object, which the last instance has here.
        builder.instance(OBJECT)

        val heap = assertReads(builder)
        assertEquals(SvmTypeStatistics("example.HashInGap", 5, 5 * 16), heap.statistics("example.HashInGap"))
        assertEquals(SvmTypeStatistics("example.HashAfterFields", 5, 5 * 24), heap.statistics("example.HashAfterFields"))
    }

    @Test
    fun `reads long array length before padding`() {
        val builder = SvmHeapBuilder(SvmHeapSpec.NARROW)
        builder.array("[J", 5)
        builder.array("[J", 0)
        builder.intArray(1, 2, 3)

        val heap = assertReads(builder)
        // Length at 8, padding at 12, elements at 16.
        assertEquals(8, heap.layout.arrayLengthOffset)
        assertEquals(SvmTypeStatistics("[J", 2, (16 + 5 * 8) + 16), heap.statistics("[J"))
    }

    @Test
    fun `calibrates eight byte references`() {
        for (gap in listOf(4L shl 10, 16L shl 10, 64L shl 10) + (17..25).map { 1L shl it }) {
            assertReads(populated(SvmHeapSpec.WIDE.copy(heapBaseGap = gap)), "gap $gap")
        }
    }

    @Test
    fun `calibrates four byte shifted references with optional identity hash`() {
        for (gap in listOf(1L shl 19, 1L shl 25)) {
            val layout = assertReads(populated(SvmHeapSpec.OPTIONAL_HASH.copy(heapBaseGap = gap)), "gap $gap").layout
            assertEquals(5, layout.reservedHeaderBits)
            assertEquals(3, layout.referenceShift)
        }
    }

    @Test
    fun `calibration does not depend on hub field order`() {
        val moved = listOf(
            HubField.ComponentType, HubField.Encoding, HubField.ZeroInt, HubField.TypeId, HubField.ZeroInt, HubField.ZeroInt, HubField.Name,
        )
        for (spec in PRESETS) {
            val original = assertReads(populated(spec)).layout
            val changed = assertReads(populated(spec.copy(hubFields = moved))).layout
            assertNotEquals(original.hubNameOffset, changed.hubNameOffset)
            assertNotEquals(original.hubLayoutEncodingOffset, changed.hubLayoutEncodingOffset)
        }
    }

    @Test
    fun `skips chunk headers and gaps`() {
        for (spec in PRESETS) {
            val builder = populated(spec)
            builder.gap(256)
            builder.array("[B", 9000)
            builder.gap(512)
            builder.instance(OBJECT)
            assertEquals(768, assertReads(builder).unattributedBytes)

            // Without a null region the image starts with a null page, and the first section byte is the heap base.
            val withNullPage = SvmHeapBuilder(spec.copy(heapBaseGap = 0), leadingNullBytes = 4096)
            withNullPage.array("[B", 60_000)
            withNullPage.instance(OBJECT)
            val heap = assertReads(withNullPage)
            assertEquals(0, heap.layout.heapBaseGap)
            assertEquals(4096, heap.unattributedBytes)
        }
    }

    @Test
    fun `does not count class constants in fields as objects`() {
        // With shift 0 a class constant has the same bits as the header of an instance of that class.
        for (spec in listOf(SvmHeapSpec.WIDE, SvmHeapSpec.NARROW.copy(referenceShift = 0))) {
            val builder = SvmHeapBuilder(spec)
            val fields = arrayOf(HeapField.ClassConstant(STRING), HeapField.ClassConstant("[B"), HeapField.ClassConstant(CLASS))
            builder.instanceType("example.ClassHolder", *fields)
            repeat(3) { builder.instance("example.ClassHolder", *fields) }
            builder.classArray(CLASS, CLASS, STRING, OBJECT, "[B", "[I", CLASS, CLASS)
            // A stray value that looks like a hub header with a non-zero upper half must not decide the header width.
            val stray = (spec.heapBaseGap + builder.hubOffset(CLASS)).toInt()
            builder.intArray(stray, 0x1234, stray, 0x1234, stray, 0x1234)
            builder.instance(OBJECT)
            assertReads(builder)
        }
    }

    @Test
    fun `does not take a slot of a class map for a hub`() {
        // GraalVM 21 has such a map for Class.forName. The slot with java.lang.Class has the bits of a hub header, and a later key is
        // where a hub has its name.
        for (spec in listOf(SvmHeapSpec.WIDE, SvmHeapSpec.NARROW.copy(referenceShift = 0))) {
            val builder = SvmHeapBuilder(spec)
            builder.classMap(OBJECT, CLASS, STRING, OBJECT, STRING, OBJECT)
            builder.instance(OBJECT)
            assertReads(builder, "$spec")
        }
    }

    @Test
    fun `reports hub inside an object with a wrong length`() {
        for (spec in PRESETS) {
            assertReportsEnclosedHub(spec) { classArray("example.Enclosed") }
        }
    }

    @Test
    fun `reports hub inside an object when only instance headers refer to it`() {
        // With shift 0 a header has the same bits as a reference, so only shifted references tell the two apart.
        for (spec in PRESETS.filter { it.referenceShift != 0 }) {
            assertReportsEnclosedHub(spec) { instance("example.Enclosed") }
        }
    }

    @Test
    fun `reports array element that points inside an object`() {
        for (spec in LAYOUTS) {
            assertFails(INSIDE_OBJECT, elfImage(heapWithCoveredObject(spec) { objectArray(it) }).bytes)
        }
    }

    @Test
    fun `reports field that points inside an object`() {
        // Exactly 95% of the values point to an object start.
        for (spec in LAYOUTS) {
            assertFails(INSIDE_OBJECT, elfImage(heapWithCoveredObject(spec) { holders(objects(19) + it) }).bytes)
        }
    }

    @Test
    fun `reports first hub field that points inside an object`() {
        for (spec in LAYOUTS) {
            val builder = SvmHeapBuilder(spec)
            repeat(40) { builder.type("example.Type$it", encoding = 2) }
            // The hubs refer to these copies of their names, and nothing else does.
            val arrays = listOf("example.Type1", "example.Type2").map { name -> builder.array("[B", 8).also { builder.string(name) } }
            builder.instance(OBJECT)
            val nameOffset = assertReads(builder, "$spec").layout.hubNameOffset

            val heap = builder.build()
            val stringSize = (builder.bytesOf(STRING) / builder.countOf(STRING)).toInt()
            for (array in arrays) heap.putInt(array + spec.arrayLengthOffset, 8 + stringSize)
            val result = assertIs<NativeParseFailure>(SvmImageHeapReader.read(elfImage(heap).bytes.toCommonByteBuffer()), "$spec")
            val diagnostic = result.diagnostics.single()
            assertEquals(INSIDE_OBJECT, diagnostic.code)
            assertEquals(
                "A reference in java.lang.Class at offset $nameOffset " +
                    "(section offset ${builder.hubOffset("example.Type1") + nameOffset}) points inside an object. " +
                    "The size of an object is probably wrong.",
                diagnostic.message,
            )
        }
    }

    @Test
    fun `accepts field with too few targets to judge`() {
        // One target less than in the test above: 94.7%.
        for (spec in LAYOUTS) {
            assertReads(holderHeap(spec) { objects(18) + positionsInsideObject(1) }, "$spec")
        }
    }

    @Test
    fun `accepts field that rarely points to an object start`() {
        for (spec in LAYOUTS) {
            assertReads(holderHeap(spec) { objects(37) + positionsInsideObject(2) }, "$spec")
            assertReads(holderHeap(spec) { objects(2) + positionsInsideObject(10) }, "$spec")
        }
    }

    @Test
    fun `does not take a repeated value for a reference`() {
        // Function pointers repeat, so one value that hits an object start by chance does so in many instances.
        for (spec in LAYOUTS) {
            assertReads(holderHeap(spec) { repeated(objects(1), 30) + positionsInsideObject(1) }, "$spec")
            assertReads(holderHeap(spec) { repeated(objects(18), 5) + positionsInsideObject(1) }, "$spec")
        }
    }

    @Test
    fun `counts a repeated wrong target once`() {
        for (spec in LAYOUTS) {
            val heap = heapWithCoveredObject(spec) { covered -> holders(objects(19) + repeated(listOf(covered), 5)) }
            assertFails(INSIDE_OBJECT, elfImage(heap).bytes)
        }
    }

    @Test
    fun `ignores null fields when judging a slot`() {
        for (spec in LAYOUTS) {
            val heap = heapWithCoveredObject(spec) { covered -> holders(objects(19) + covered + List(20) { null }) }
            assertFails(INSIDE_OBJECT, elfImage(heap).bytes)
        }
    }

    @Test
    fun `other values speak against a reference field`() {
        for (spec in LAYOUTS) {
            val outside = heapWithCoveredObject(spec) { covered -> holders(objects(19) + covered + OUTSIDE + (OUTSIDE + 8)) }
            assertSucceeds(outside, "$spec")
        }
        for (spec in LAYOUTS.filter { it.referenceBytes == 8 }) {
            // The lower halves alone are two more object starts.
            var last = emptyList<Int>()
            val upperHalves = heapWithCoveredObject(spec) { covered -> last = holders(objects(19) + covered + objects(2)).takeLast(2) }
            for (holder in last) upperHalves.putInt(holder + align(spec.instanceFieldsStart, 8) + 4, 1)
            assertSucceeds(upperHalves, "$spec")
        }
    }

    @Test
    fun `ignores array elements that point to no object`() {
        for (spec in LAYOUTS) {
            val builder = SvmHeapBuilder(spec)
            val gap = builder.size
            builder.gap(16)
            builder.objectArray(gap, gap + 8, OUTSIDE, builder.hubOffset(CLASS))
            // Only unshifted references can be unaligned.
            if (spec.referenceShift == 0) builder.objectArray(builder.hubOffset(STRING) + 12)
            builder.array(OBJECT_ARRAY, 3)
            builder.array("[B", 9000)
            assertReads(builder, "$spec")
        }
    }

    @Test
    fun `ignores words that look like references in primitive arrays and vtables`() {
        for (spec in LAYOUTS) {
            val builder = SvmHeapBuilder(spec)
            val targets = builder.objects(19) + builder.positionsInsideObject(1)
            val hubs = targets.indices.map { "example.Virtual$it" }
            for (name in hubs) builder.type(name, encoding = 2, vtableLength = 4)
            builder.array("[I", targets.size * spec.referenceBytes / 4) { bytes, base ->
                targets.forEachIndexed { i, target -> with(builder) { bytes.putReference(base + i * spec.referenceBytes, target) } }
            }
            assertReads(builder, "$spec", container = { heap ->
                hubs.forEachIndexed { i, name ->
                    with(builder) { heap.putReference(hubOffset(name) + hubBase, targets[i]) }
                }
                elfImage(heap)
            })
        }
    }

    @Test
    fun `ignores identity hash after array elements`() {
        val spec = SvmHeapSpec.OPTIONAL_HASH
        // The hash fills the padding after an odd number of elements and makes the array longer after an even number.
        for (length in 1..2) {
            val builder = SvmHeapBuilder(spec)
            val inside = builder.positionsInsideObject(1).single()
            val array = builder.objectArray(*builder.objects(length).toIntArray())
            val hash = array + align(spec.byteArrayBase, spec.referenceBytes) + length * spec.referenceBytes
            assertReads(builder, "length $length", container = { heap ->
                with(builder) { heap.putReference(hash, inside) }
                elfImage(heap)
            })
        }
    }

    @Test
    fun `ignores identity hash after instance fields`() {
        val spec = SvmHeapSpec.OPTIONAL_HASH
        val builder = SvmHeapBuilder(spec)
        val hashes = builder.objects(19) + builder.positionsInsideObject(1)
        val holders = builder.holders(List(hashes.size) { null })
        builder.instance(OBJECT)
        assertReads(builder, container = { heap ->
            holders.forEachIndexed { i, holder ->
                with(builder) { heap.putReference(holder + spec.instanceFieldsStart + spec.referenceBytes, hashes[i]) }
            }
            elfImage(heap)
        })
    }

    @Test
    fun `locates heap section in ELF and Mach-O images`() {
        for (spec in PRESETS) {
            assertReads(SvmHeapBuilder(spec), container = { elfImage(it) })
            assertReads(SvmHeapBuilder(spec), container = { machOImage(it) })
        }
        val heap = SvmHeapBuilder(SvmHeapSpec.WIDE).build()
        assertFails("svmheap.section_not_found", machOImage(heap, sectionName = "__const").bytes)
    }

    @Test
    fun `locates truncated heap section in PE image`() {
        for (spec in PRESETS) {
            val builder = SvmHeapBuilder(spec)
            assertNotEquals(0, builder.size % 0x200, "the raw data must be longer than the virtual size")
            assertReads(builder, container = { peImage(it) })
        }
        val heap = SvmHeapBuilder(SvmHeapSpec.WIDE).build()
        assertFailsWith<IllegalArgumentException>("PE headers cannot hold the untruncated name") { peImage(heap, ".svm_heap") }
        assertFails("svmheap.section_not_found", peImage(heap, ".data").bytes)
    }

    @Test
    fun `rejects relocatable object`() {
        val heap = SvmHeapBuilder(SvmHeapSpec.WIDE).build()
        assertFails("svmheap.unsupported_container", coffObject(heap))
        assertFails("svmheap.unsupported_container", elfImage(heap, fileType = 1).bytes)
        assertFails("svmheap.unsupported_container", machOImage(heap, fileType = 1).bytes)
        assertFails("svmheap.unsupported_container", fatMachOImage(machOImage(heap).bytes))
    }

    @Test
    fun `rejects heap without a self describing hub`() {
        // Absolute references, then a chunk size outside the candidate list.
        assertFails("svmheap.layout_not_recognized", SvmHeapBuilder(SvmHeapSpec.WIDE.copy(heapBaseGap = 0x5555_5555_4000)))
        assertFails("svmheap.layout_not_recognized", SvmHeapBuilder(SvmHeapSpec.WIDE.copy(heapBaseGap = 0x30_0000)))
        assertFails("svmheap.layout_not_recognized", elfImage(ByteArray(4096)).bytes)
        assertFails("svmheap.layout_not_recognized", elfImage(ByteArray(0)).bytes)
    }

    @Test
    fun `reports ambiguous layout`() {
        for (spec in PRESETS) {
            for (copy in listOf(HubField.EncodingCopy, HubField.NameCopy)) {
                assertFails("svmheap.layout_ambiguous", populated(spec.copy(hubFields = spec.hubFields + copy)))
            }
        }
    }

    @Test
    fun `reports incomplete walk`() {
        for (spec in PRESETS) {
            val mostlyGarbage = SvmHeapBuilder(spec)
            mostlyGarbage.gap(mostlyGarbage.size / 8 * 8 * 2)
            assertFails("svmheap.walk_incomplete", mostlyGarbage)

            val negativeLength = SvmHeapBuilder(spec)
            negativeLength.type("example.Broken", 16, vtableLength = -1)
            assertFails("svmheap.walk_incomplete", negativeLength)
        }
    }

    @Test
    fun `malformed heap never throws`() {
        for (spec in LAYOUTS) {
            val heap = populated(spec).build()
            for (length in 0 until heap.size step 8) {
                assertResultOrDiagnostic(elfImage(heap.copyOf(length)).bytes, "section of $length bytes")
            }
            val image = elfImage(heap).bytes
            for (length in 0 until image.size step 8) {
                assertResultOrDiagnostic(image.copyOf(length), "file of $length bytes")
            }
            val random = Random(20261222)
            repeat(1000) { round ->
                val mutated = heap.copyOf()
                repeat(random.nextInt(1, 9)) { mutated[random.nextInt(mutated.size)] = random.nextInt().toByte() }
                assertResultOrDiagnostic(elfImage(mutated).bytes, "mutation $round")
            }
        }
    }

    /** The standard types plus a few objects of each kind. */
    private fun populated(spec: SvmHeapSpec): SvmHeapBuilder = SvmHeapBuilder(spec).apply {
        instanceType("example.Marker", HeapField.IntValue(0), HeapField.Null)
        repeat(37) { instance("example.Marker", HeapField.IntValue(it), HeapField.ClassConstant("example.Marker")) }
        string("hello")
        string("")
        intArray(*IntArray(11) { it })
        array("[J", 3)
        classArray(STRING, OBJECT, "[B")
        array(BYTE_ARRAY_ARRAY, 2)
        instance(OBJECT)
    }

    private fun assertReads(
        builder: SvmHeapBuilder,
        message: String? = null,
        container: (ByteArray) -> ContainerImage = { elfImage(it) },
    ): SvmImageHeap {
        val image = container(builder.build())
        val result = SvmImageHeapReader.read(image.bytes.toCommonByteBuffer())
        val heap = assertIs<NativeParseSuccess<SvmImageHeap>>(result, "$message ${result.diagnostics}").value
        val expected = builder.expected(image.heapStart)
        assertEquals(expected.layout, heap.layout, message)
        assertEquals(expected.types, heap.types, message)
        assertEquals(expected, heap, message)
        return heap
    }

    /** Makes an array cover the start of the hub of `example.Enclosed`, which only the objects added by [refer] refer to. */
    private fun assertReportsEnclosedHub(spec: SvmHeapSpec, refer: SvmHeapBuilder.() -> Unit) {
        val builder = SvmHeapBuilder(spec)
        val array = builder.array("[B", 8)
        builder.instanceType("example.Enclosed")
        builder.refer()
        // Keeps the share of unattributed bytes low, so that only the hub can tell.
        builder.array("[B", 60_000)
        assertReads(builder)

        val heap = builder.build()
        heap.putInt(array + spec.arrayLengthOffset, builder.hubOffset("example.Enclosed") + 8 - array - spec.byteArrayBase)
        assertFails("svmheap.walk_incomplete", elfImage(heap).bytes)
    }

    /**
     * A heap where the length of a `byte[]` is too large, so that the array covers exactly the next object. Only the objects added by
     * [refer], which gets the offset of the covered object, refer to it. The heap reads correctly before the damage.
     */
    private fun heapWithCoveredObject(spec: SvmHeapSpec, refer: SvmHeapBuilder.(covered: Int) -> Unit): ByteArray {
        val builder = SvmHeapBuilder(spec)
        val array = builder.array("[B", 8)
        val covered = builder.instance(OBJECT)
        val coveredSize = builder.size - covered
        builder.refer(covered)
        builder.instance(OBJECT)
        assertReads(builder, "$spec")
        return builder.build().also { it.putInt(array + spec.arrayLengthOffset, 8 + coveredSize) }
    }

    /** An undamaged heap with one `example.Holder` for each value from [targets]. */
    private fun holderHeap(spec: SvmHeapSpec, targets: SvmHeapBuilder.() -> List<Int>): SvmHeapBuilder = SvmHeapBuilder(spec).apply {
        holders(targets())
        instance(OBJECT)
    }

    /** One instance per target, all of a type with a single reference field. */
    private fun SvmHeapBuilder.holders(targets: List<Int?>): List<Int> {
        instanceType("example.Holder", HeapField.Null)
        return targets.map { target -> instance("example.Holder", target?.let { HeapField.Reference(it) } ?: HeapField.Null) }
    }

    private fun SvmHeapBuilder.objects(count: Int): List<Int> = List(count) { instance(OBJECT) }

    /** [count] different aligned positions inside one array. */
    private fun SvmHeapBuilder.positionsInsideObject(count: Int): List<Int> {
        val array = array("[B", count * 8)
        return List(count) { array + 8 * (it + 1) }
    }

    private fun repeated(targets: List<Int>, times: Int): List<Int> = List(times) { targets }.flatten()

    private fun assertSucceeds(heap: ByteArray, message: String) {
        val result = SvmImageHeapReader.read(elfImage(heap).bytes.toCommonByteBuffer())
        assertIs<NativeParseSuccess<SvmImageHeap>>(result, "$message ${result.diagnostics}")
    }

    private fun assertFails(code: String, builder: SvmHeapBuilder) = assertFails(code, elfImage(builder.build()).bytes)

    private fun assertFails(code: String, bytes: ByteArray) {
        val result = SvmImageHeapReader.read(bytes.toCommonByteBuffer())
        assertIs<NativeParseFailure>(result, "expected $code")
        assertEquals(listOf(code), result.diagnostics.map { it.code })
    }

    private fun assertResultOrDiagnostic(bytes: ByteArray, message: String) {
        when (val result = SvmImageHeapReader.read(bytes.toCommonByteBuffer())) {
            is NativeParseFailure -> assertTrue(result.diagnostics.all { it.code in DIAGNOSTICS }, "$message: ${result.diagnostics}")
            is NativeParseSuccess -> {
                val heap = result.value
                assertEquals(heap.objectCount, heap.types.sumOf { it.count }, message)
                assertEquals(heap.sectionRange.length, heap.types.sumOf { it.shallowBytes } + heap.unattributedBytes, message)
            }
        }
    }

    private fun SvmImageHeap.statistics(typeName: String): SvmTypeStatistics = types.single { it.typeName == typeName }

    private companion object {
        val PRESETS = listOf(SvmHeapSpec.WIDE, SvmHeapSpec.NARROW, SvmHeapSpec.OPTIONAL_HASH)

        /** The presets and a 4-byte header with 8-byte references, where the first reference slot does not directly follow the header. */
        val LAYOUTS = PRESETS + SvmHeapSpec.WIDE.copy(headerBytes = 4)

        const val INSIDE_OBJECT = "svmheap.reference_inside_object"

        /** An aligned offset after the end of every synthetic heap. */
        const val OUTSIDE = 1 shl 28
        val DIAGNOSTICS = setOf(
            "svmheap.unsupported_container",
            "svmheap.section_not_found",
            "svmheap.layout_not_recognized",
            "svmheap.layout_ambiguous",
            "svmheap.walk_incomplete",
            INSIDE_OBJECT,
        )
    }
}
