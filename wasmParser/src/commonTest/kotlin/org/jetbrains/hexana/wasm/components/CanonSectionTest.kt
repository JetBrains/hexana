package org.jetbrains.hexana.wasm.components

import kotlinx.coroutines.test.runTest
import org.jetbrains.hexana.tests.resourceAsByteBuffer
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.WasmParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Canon section (Binary.md 96da1d4f `canon`, `canonopt`), plus the two legacy opcodes 0x07 and 0x08 that
 * WASI 0.3 preview binaries from 2025–2026 may still contain.
 *
 * Fixture `component/cm-gaps/canon-all.wasm` (source `canon-all.wat`, wasm-tools 1.245.1). `wasm-tools dump`:
 * ```
 *  0xfb | 08 82 01    | canonical function section
 *  0xfe | 28          | 40 count
 *  0xff | 00 00 00 00 01             | Lift { core_func_index: 0, type_index: 1, options: [] }
 * 0x104 | 00 00 00 04 03 00 04 01 01 05 02 01
 *                                    | Lift { core_func 0, type 1, [Memory(0), Realloc(1), UTF16, PostReturn(2)] }
 * 0x110 | 00 00 00 02 06 07 03 01    | Lift { core_func 0, type 1, [Async, Callback(3)] }
 * 0x118 | 01 00 00 02 03 00 02       | Lower { func_index: 0, [Memory(0), CompactUTF16] }
 * 0x11f | 02 00 | ResourceNew 0       0x121 | 03 00 | ResourceDrop 0     0x123 | 04 00 | ResourceRep 0
 * 0x125 | 05    | TaskCancel          0x126 | 06 01 | SubtaskCancel async
 * 0x128 | 09 00 79 01 03 00          | TaskReturn { result: u32, [Memory(0)] }
 * 0x12e | 0a 7f 00 | ContextGet i32 0 0x131 | 0b 7f 00 | ContextSet i32 0
 * 0x134 | 0c 00 | ThreadYield         0x136 | 0d    | SubtaskDrop
 * 0x137 | 0e 02 | StreamNew 2
 * 0x139 | 0f 02 02 06 03 00          | StreamRead { ty 2, [Async, Memory(0)] }
 * 0x13f | 10 02 01 03 00             | StreamWrite { ty 2, [Memory(0)] }
 * 0x144 | 11 02 01 | StreamCancelRead 2 async     0x147 | 12 02 00 | StreamCancelWrite 2
 * 0x14a | 13 02 | StreamDropReadable 2 0x14c | 14 02 | StreamDropWritable 2
 * 0x14e | 15 03 | FutureNew 3
 * 0x150 | 16 03 01 03 00             | FutureRead { ty 3, [Memory(0)] }
 * 0x155 | 17 03 02 06 03 00          | FutureWrite { ty 3, [Async, Memory(0)] }
 * 0x15b | 18 03 00 | FutureCancelRead 3  0x15e | 19 03 01 | FutureCancelWrite 3 async
 * 0x161 | 1a 03 | FutureDropReadable 3 0x163 | 1b 03 | FutureDropWritable 3
 * 0x165 | 1c 02 03 00 00             | ErrorContextNew [Memory(0), UTF8]
 * 0x16a | 1d 02 03 00 04 01          | ErrorContextDebugMessage [Memory(0), Realloc(1)]
 * 0x170 | 1e | ErrorContextDrop  0x171 | 1f | WaitableSetNew
 * 0x172 | 20 00 00 | WaitableSetWait memory 0   0x175 | 21 00 00 | WaitableSetPoll memory 0
 * 0x178 | 22 | WaitableSetDrop   0x179 | 23 | WaitableJoin
 * 0x17a | 24 | BackpressureInc   0x17b | 25 | BackpressureDec
 * 0x17c | 26 | ThreadIndex       0x17d | 27 00 00 | ThreadNewIndirect { func_ty 0, table 0 }
 * 0x180 | (custom section)
 * ```
 */
class CanonSectionTest {

    private fun canonsOf(content: ByteArray): Pair<List<ComponentCanon>, Int?> =
        with(canonSection(content)) { content.buffer().scanCanonsPartial() }

    /** Expected (offset, size, opcode) of every entry of canon-all.wasm, from the dump above. */
    private val fixtureEntries = listOf(
        Triple(0xff, 5, 0x00), Triple(0x104, 12, 0x00), Triple(0x110, 8, 0x00), Triple(0x118, 7, 0x01),
        Triple(0x11f, 2, 0x02), Triple(0x121, 2, 0x03), Triple(0x123, 2, 0x04), Triple(0x125, 1, 0x05),
        Triple(0x126, 2, 0x06), Triple(0x128, 6, 0x09), Triple(0x12e, 3, 0x0a), Triple(0x131, 3, 0x0b),
        Triple(0x134, 2, 0x0c), Triple(0x136, 1, 0x0d), Triple(0x137, 2, 0x0e), Triple(0x139, 6, 0x0f),
        Triple(0x13f, 5, 0x10), Triple(0x144, 3, 0x11), Triple(0x147, 3, 0x12), Triple(0x14a, 2, 0x13),
        Triple(0x14c, 2, 0x14), Triple(0x14e, 2, 0x15), Triple(0x150, 5, 0x16), Triple(0x155, 6, 0x17),
        Triple(0x15b, 3, 0x18), Triple(0x15e, 3, 0x19), Triple(0x161, 2, 0x1a), Triple(0x163, 2, 0x1b),
        Triple(0x165, 5, 0x1c), Triple(0x16a, 6, 0x1d), Triple(0x170, 1, 0x1e), Triple(0x171, 1, 0x1f),
        Triple(0x172, 3, 0x20), Triple(0x175, 3, 0x21), Triple(0x178, 1, 0x22), Triple(0x179, 1, 0x23),
        Triple(0x17a, 1, 0x24), Triple(0x17b, 1, 0x25), Triple(0x17c, 1, 0x26), Triple(0x17d, 3, 0x27),
    )

    @Test
    fun `canon section decodes every opcode of the wasm-tools fixture`() = runTest {
        val buffer = resourceAsByteBuffer("component/cm-gaps/canon-all.wasm")
        val component = assertIs<WasmParseSuccess>(WasmParser().parse(buffer)).wasmModule as WasmComponent
        val section = component.canonSection.single()
        val (canons, failure) = with(section) { buffer.scanCanonsPartial() }
        assertNull(failure)
        assertEquals(fixtureEntries.size, canons.size)
        canons.zip(fixtureEntries).forEachIndexed { i, (canon, expected) ->
            assertEquals(expected.first, canon.offset, "offset of entry $i")
            assertEquals(expected.second, canon.size, "size of entry $i")
            assertEquals(expected.third, canon.op.opcode, "opcode of entry $i")
        }

        // lift / lower and their canonopts
        val lift0 = assertIs<CanonLift>(canons[0])
        assertEquals(0u, lift0.coreFuncIndex)
        assertEquals(1u, lift0.typeIndex)
        assertTrue(lift0.options.isEmpty())
        val lift1 = assertIs<CanonLift>(canons[1])
        assertEquals(4, lift1.options.size)
        assertEquals(0u, assertIs<CanonOption.Memory>(lift1.options[0]).index)
        assertEquals(1u, assertIs<CanonOption.Realloc>(lift1.options[1]).index)
        assertEquals(CanonStringEncoding.UTF16, assertIs<CanonOption.StringEncoding>(lift1.options[2]).encoding)
        assertEquals(2u, assertIs<CanonOption.PostReturn>(lift1.options[3]).index)
        val lift2 = assertIs<CanonLift>(canons[2])
        assertIs<CanonOption.Async>(lift2.options[0])
        assertEquals(3u, assertIs<CanonOption.Callback>(lift2.options[1]).index)
        val lower = assertIs<CanonLower>(canons[3])
        assertEquals(0u, lower.funcIndex)
        assertEquals(0u, assertIs<CanonOption.Memory>(lower.options[0]).index)
        assertEquals(CanonStringEncoding.LATIN1_UTF16, assertIs<CanonOption.StringEncoding>(lower.options[1]).encoding)

        // resources
        for (i in 4..6) assertEquals(0u, assertIs<CanonTypeIndexed>(canons[i]).typeIndex)

        // task / subtask / context
        assertIs<CanonSimple>(canons[7])
        assertTrue(assertIs<CanonSimple>(canons[8]).async, "subtask.cancel async")
        val taskReturn = assertIs<CanonTaskReturn>(canons[9])
        assertPrimitive(ComponentPrimitiveU32Type, taskReturn.result)
        assertEquals(0u, assertIs<CanonOption.Memory>(taskReturn.options.single()).index)
        val contextGet = assertIs<CanonContext>(canons[10])
        assertEquals(0x7f.toByte(), contextGet.valType)
        assertEquals(0u, contextGet.slot)
        assertIs<CanonContext>(canons[11])
        assertFalse(assertIs<CanonSimple>(canons[12]).cancellable, "thread.yield vestigial 0x00")
        assertIs<CanonSimple>(canons[13])

        // streams 0x0e..0x14
        assertEquals(2u, assertIs<CanonTypeIndexed>(canons[14]).typeIndex)
        val streamRead = assertIs<CanonTypeIndexed>(canons[15])
        assertEquals(2u, streamRead.typeIndex)
        assertIs<CanonOption.Async>(streamRead.options[0])
        assertEquals(0u, assertIs<CanonOption.Memory>(streamRead.options[1]).index)
        assertEquals(1, assertIs<CanonTypeIndexed>(canons[16]).options.size)
        assertTrue(assertIs<CanonTypeIndexed>(canons[17]).async, "stream.cancel-read async")
        assertFalse(assertIs<CanonTypeIndexed>(canons[18]).async, "stream.cancel-write")
        assertEquals(2u, assertIs<CanonTypeIndexed>(canons[19]).typeIndex)
        assertEquals(2u, assertIs<CanonTypeIndexed>(canons[20]).typeIndex)

        // futures 0x15..0x1b
        for (i in 21..27) assertEquals(3u, assertIs<CanonTypeIndexed>(canons[i]).typeIndex, "future entry $i")
        assertEquals(2, assertIs<CanonTypeIndexed>(canons[23]).options.size)
        assertFalse(assertIs<CanonTypeIndexed>(canons[24]).async)
        assertTrue(assertIs<CanonTypeIndexed>(canons[25]).async)

        // error-context 0x1c..0x1e
        val errNew = assertIs<CanonSimple>(canons[28])
        assertEquals(CanonStringEncoding.UTF8, assertIs<CanonOption.StringEncoding>(errNew.options[1]).encoding)
        assertEquals(1u, assertIs<CanonOption.Realloc>(assertIs<CanonSimple>(canons[29]).options[1]).index)
        assertIs<CanonSimple>(canons[30])

        // waitable 0x1f..0x23, backpressure 0x24 0x25
        assertIs<CanonSimple>(canons[31])
        val wait = assertIs<CanonMemoryIndexed>(canons[32])
        assertEquals(0u, wait.memoryIndex)
        assertFalse(wait.cancellable)
        assertIs<CanonMemoryIndexed>(canons[33])
        for (i in 34..37) assertIs<CanonSimple>(canons[i])

        // threads 0x26 0x27
        assertIs<CanonSimple>(canons[38])
        val newIndirect = assertIs<CanonThreadCall>(canons[39])
        assertEquals(0u, newIndirect.coreTypeIndex)
        assertEquals(0u, newIndirect.tableIndex)
        assertFalse(newIndirect.shared)
    }

    /**
     * Opcodes wasm-tools 1.245.1 cannot emit (hand bytes):
     * ```
     * 0d                      13 entries
     * 28                      thread.resume-later 🧵
     * 29 00                   thread.suspend 🧵
     * 2a 00 / 2b 00 / 2c 00 / 2d 00   thread.*-then-* 🧵
     * 2e 02                   stream.forward 2 ➡️
     * 2f 03                   future.forward 3 ➡️
     * 40 01 07                thread.spawn-ref shared (core type 7) 🧵②
     * 41 00 07 01             thread.spawn-indirect (core type 7) (table 1) 🧵②
     * 42 01                   thread.available-parallelism shared 🧵②
     * 07 05                   legacy resource.drop async (type 5)   (Binary.md 6c5537d60c)
     * 08                      legacy backpressure.set               (Binary.md 6c5537d60c..7972c14a6c)
     * ```
     */
    @Test
    fun `canon section decodes threads, forward and legacy opcodes from hand bytes`() {
        val content = bytes(
            0x0d,
            0x28, 0x29, 0x00, 0x2a, 0x00, 0x2b, 0x00, 0x2c, 0x00, 0x2d, 0x00,
            0x2e, 0x02, 0x2f, 0x03,
            0x40, 0x01, 0x07, 0x41, 0x00, 0x07, 0x01, 0x42, 0x01,
            0x07, 0x05, 0x08,
        )
        val (canons, failure) = canonsOf(content)
        assertNull(failure)
        assertEquals(
            listOf(0x28, 0x29, 0x2a, 0x2b, 0x2c, 0x2d, 0x2e, 0x2f, 0x40, 0x41, 0x42, 0x07, 0x08),
            canons.map { it.op.opcode },
        )
        assertEquals(listOf(1, 2, 4, 6, 8, 10, 12, 14, 16, 19, 23, 25, 27), canons.map { it.offset })
        for (i in 1..5) assertFalse(assertIs<CanonSimple>(canons[i]).cancellable)
        assertEquals(2u, assertIs<CanonTypeIndexed>(canons[6]).typeIndex)
        assertEquals(3u, assertIs<CanonTypeIndexed>(canons[7]).typeIndex)

        val spawnRef = assertIs<CanonThreadCall>(canons[8])
        assertTrue(spawnRef.shared)
        assertEquals(7u, spawnRef.coreTypeIndex)
        assertNull(spawnRef.tableIndex)
        val spawnIndirect = assertIs<CanonThreadCall>(canons[9])
        assertFalse(spawnIndirect.shared)
        assertEquals(7u, spawnIndirect.coreTypeIndex)
        assertEquals(1u, spawnIndirect.tableIndex)
        assertEquals(4, spawnIndirect.size)
        val parallelism = assertIs<CanonThreadCall>(canons[10])
        assertTrue(parallelism.shared)
        assertNull(parallelism.coreTypeIndex)
        assertNull(parallelism.tableIndex)

        // Legacy rows: resource.drop async carries its type index; backpressure.set has none.
        val legacyDrop = assertIs<CanonTypeIndexed>(canons[11])
        assertEquals(5u, legacyDrop.typeIndex)
        assertTrue(legacyDrop.async)
        assertEquals(1, canons[12].size)
    }

    /**
     * Legacy opcodes, removed from Binary.md but still present in 2025–2026 WASI 0.3 preview binaries.
     * Binary.md 6c5537d60c: `0x07 rt:<typeidx> => (canon resource.drop rt async (core func))`.
     * Binary.md 6c5537d60c..7972c14a6c: `0x08 => (canon backpressure.set (core func))`, no immediate.
     * ```
     * 02
     * 07 00        resource.drop (type 0) async     offset 1, size 2
     * 08           backpressure.set                 offset 3, size 1
     * ```
     */
    @Test
    fun `legacy canon opcodes 0x07 and 0x08 decode`() {
        val (canons, failure) = canonsOf(bytes(0x02, 0x07, 0x00, 0x08))
        assertNull(failure)
        assertEquals(2, canons.size)
        val drop = assertIs<CanonTypeIndexed>(canons[0])
        assertEquals(CanonOp.LEGACY_RESOURCE_DROP_ASYNC, drop.op)
        assertEquals(0u, drop.typeIndex)
        assertTrue(drop.async)
        assertEquals(1, drop.offset)
        assertEquals(2, drop.size)
        val backpressure = assertIs<CanonSimple>(canons[1])
        assertEquals(CanonOp.LEGACY_BACKPRESSURE_SET, backpressure.op)
        assertEquals(3, backpressure.offset)
        assertEquals(1, backpressure.size)
    }

    /**
     * Legacy cancellable byte (pre-#716): `0x01` after `0x0c 0x20 0x21 0x29..0x2d` = cancellable.
     * ```
     * 03
     * 0c 01        thread.yield cancellable
     * 20 01 02     waitable-set.wait cancellable (memory 2)
     * 2d 01        thread.yield-then-promote cancellable
     * ```
     */
    @Test
    fun `legacy cancellable byte decodes leniently`() {
        val (canons, failure) = canonsOf(bytes(0x03, 0x0c, 0x01, 0x20, 0x01, 0x02, 0x2d, 0x01))
        assertNull(failure)
        assertTrue(assertIs<CanonSimple>(canons[0]).cancellable)
        val wait = assertIs<CanonMemoryIndexed>(canons[1])
        assertTrue(wait.cancellable)
        assertEquals(2u, wait.memoryIndex)
        assertTrue(assertIs<CanonSimple>(canons[2]).cancellable)
    }

    /** One `CanonOp` row per opcode of the pinned spec (49) plus the two legacy rows 0x07 and 0x08. */
    @Test
    fun `canon op table matches the pinned spec`() {
        val expected = mapOf(
            0x00 to "lift", 0x01 to "lower", 0x02 to "resource.new", 0x03 to "resource.drop",
            0x04 to "resource.rep", 0x05 to "task.cancel", 0x06 to "subtask.cancel", 0x09 to "task.return",
            0x0a to "context.get", 0x0b to "context.set", 0x0c to "thread.yield", 0x0d to "subtask.drop",
            0x0e to "stream.new", 0x0f to "stream.read", 0x10 to "stream.write", 0x11 to "stream.cancel-read",
            0x12 to "stream.cancel-write", 0x13 to "stream.drop-readable", 0x14 to "stream.drop-writable",
            0x15 to "future.new", 0x16 to "future.read", 0x17 to "future.write", 0x18 to "future.cancel-read",
            0x19 to "future.cancel-write", 0x1a to "future.drop-readable", 0x1b to "future.drop-writable",
            0x1c to "error-context.new", 0x1d to "error-context.debug-message", 0x1e to "error-context.drop",
            0x1f to "waitable-set.new", 0x20 to "waitable-set.wait", 0x21 to "waitable-set.poll",
            0x22 to "waitable-set.drop", 0x23 to "waitable.join", 0x24 to "backpressure.inc",
            0x25 to "backpressure.dec", 0x26 to "thread.index", 0x27 to "thread.new-indirect",
            0x28 to "thread.resume-later", 0x29 to "thread.suspend", 0x2a to "thread.suspend-then-resume",
            0x2b to "thread.yield-then-resume", 0x2c to "thread.suspend-then-promote",
            0x2d to "thread.yield-then-promote", 0x2e to "stream.forward", 0x2f to "future.forward",
            0x40 to "thread.spawn-ref", 0x41 to "thread.spawn-indirect", 0x42 to "thread.available-parallelism",
        )
        assertEquals(49, expected.size)
        val byOpcode = CanonOp.entries.associateBy { it.opcode }
        assertEquals(CanonOp.entries.size, byOpcode.size, "opcodes are unique")
        assertEquals(expected.keys + setOf(0x07, 0x08), byOpcode.keys)
        expected.forEach { (opcode, name) -> assertEquals(name, byOpcode.getValue(opcode).watName) }
        assertFalse(byOpcode.getValue(0x00).producesCoreFunc, "lift produces a component func")
        assertTrue(byOpcode.getValue(0x01).producesCoreFunc)
    }

    /**
     * `[lift, 0x30, lower]`: 0x30 is unassigned at Binary.md 96da1d4f, and entries are not self-delimiting,
     * so the scan stops there. If a later spec revision assigns 0x30, pick another unassigned opcode.
     * ```
     * 03
     * 00 00 00 00 01     lift (core func 0) (type 1)   offset 1
     * 30                 unknown                        offset 6
     * 01 00 00 00        lower (func 0)
     * ```
     */
    @Test
    fun `unknown canon opcode keeps prefix and reports offset`() {
        val content = bytes(0x03, 0x00, 0x00, 0x00, 0x00, 0x01, 0x30, 0x01, 0x00, 0x00, 0x00)
        val (prefix, failure) = canonsOf(content)
        assertEquals(1, prefix.size)
        assertIs<CanonLift>(prefix[0])
        assertEquals(6, failure)
        val scanned = with(canonSection(content)) { content.buffer().scanCanons() }
        assertEquals(1, scanned.size)
        assertIs<CanonLift>(scanned[0])
    }

    /** Opcode 0x08 used to be the "unknown" probe; it is a decoded legacy opcode now, so the same shape decodes fully. */
    @Test
    fun `former unknown probe 0x08 now decodes as legacy backpressure set`() {
        val content = bytes(0x03, 0x00, 0x00, 0x00, 0x00, 0x01, 0x08, 0x01, 0x00, 0x00, 0x00)
        val (canons, failure) = canonsOf(content)
        assertNull(failure)
        assertEquals(listOf(CanonOp.LIFT, CanonOp.LEGACY_BACKPRESSURE_SET, CanonOp.LOWER), canons.map { it.op })
    }

    /** Malformed immediates are rejected at the entry offset. */
    @Test
    fun `canon option bytes are validated`() {
        // 01 | 00 00 00 01 09 01 : lift with canonopt 0x09 (unknown)
        assertEquals(emptyList<ComponentCanon>() to 1, canonsOf(bytes(0x01, 0x00, 0x00, 0x00, 0x01, 0x09, 0x01)))
        // 01 | 00 01 00 00 01 : lift whose sort byte is 0x01 instead of 0x00 (func)
        assertEquals(emptyList<ComponentCanon>() to 1, canonsOf(bytes(0x01, 0x00, 0x01, 0x00, 0x00, 0x01)))
        // 01 | 01 01 00 00 : lower whose sort byte is 0x01
        assertEquals(emptyList<ComponentCanon>() to 1, canonsOf(bytes(0x01, 0x01, 0x01, 0x00, 0x00)))
        // 02 | 05 | 06 02 : subtask.cancel with async? byte 0x02 (second entry fails)
        val (prefix, failure) = canonsOf(bytes(0x02, 0x05, 0x06, 0x02))
        assertEquals(1, prefix.size)
        assertEquals(2, failure)
        // 01 | 0c 02 : thread.yield with vestigial byte 0x02
        assertEquals(1, canonsOf(bytes(0x01, 0x0c, 0x02)).second)
        // 01 | 42 02 : thread.available-parallelism with sh? byte 0x02
        assertEquals(1, canonsOf(bytes(0x01, 0x42, 0x02)).second)
    }
}
