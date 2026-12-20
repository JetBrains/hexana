package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeArrayPartial
import org.jetbrains.hexana.wasm.sections.consumeUnsignedUInt

/** Component canonical function section (`section_8(vec(<canon>))`). */
class WasmCanonSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("Canon", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset
) {
    companion object {
        const val SECTION_ID: Byte = 8
    }
    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    /**
     * Returns the decoded canon prefix and the offset of the first entry that could not be decoded
     * (`null` when the whole section decoded). Entries are not self-delimiting, so decoding stops there.
     */
    fun CommonByteBuffer.scanCanonsPartial(): Pair<List<ComponentCanon>, Int?> = run {
        position(contentOffset)
        consumeArrayPartial(contentOffset + contentSize) { componentCanon() }.let { it.values to it.failureOffset }
    }

    /** Returns the decoded canon prefix; never throws. */
    fun CommonByteBuffer.scanCanons(): List<ComponentCanon> = scanCanonsPartial().first
}

/**
 * Opcode of a canonical definition (Binary.md `canon` at 96da1d4f), with its text-format name.
 * [producesCoreFunc] is false only for `lift`, which defines a component function.
 * [LEGACY_RESOURCE_DROP_ASYNC] (`0x07`) and [LEGACY_BACKPRESSURE_SET] (`0x08`) come from 2025 WASI 0.3 previews
 * and are no longer in the spec.
 */
enum class CanonOp(val opcode: Int, val watName: String, val producesCoreFunc: Boolean = true) {
    LIFT(0x00, "lift", false),
    LOWER(0x01, "lower"),
    RESOURCE_NEW(0x02, "resource.new"),
    RESOURCE_DROP(0x03, "resource.drop"),
    RESOURCE_REP(0x04, "resource.rep"),
    TASK_CANCEL(0x05, "task.cancel"),
    SUBTASK_CANCEL(0x06, "subtask.cancel"),
    LEGACY_RESOURCE_DROP_ASYNC(0x07, "resource.drop"),
    LEGACY_BACKPRESSURE_SET(0x08, "backpressure.set"),
    TASK_RETURN(0x09, "task.return"),
    CONTEXT_GET(0x0a, "context.get"),
    CONTEXT_SET(0x0b, "context.set"),
    THREAD_YIELD(0x0c, "thread.yield"),
    SUBTASK_DROP(0x0d, "subtask.drop"),
    STREAM_NEW(0x0e, "stream.new"),
    STREAM_READ(0x0f, "stream.read"),
    STREAM_WRITE(0x10, "stream.write"),
    STREAM_CANCEL_READ(0x11, "stream.cancel-read"),
    STREAM_CANCEL_WRITE(0x12, "stream.cancel-write"),
    STREAM_DROP_READABLE(0x13, "stream.drop-readable"),
    STREAM_DROP_WRITABLE(0x14, "stream.drop-writable"),
    FUTURE_NEW(0x15, "future.new"),
    FUTURE_READ(0x16, "future.read"),
    FUTURE_WRITE(0x17, "future.write"),
    FUTURE_CANCEL_READ(0x18, "future.cancel-read"),
    FUTURE_CANCEL_WRITE(0x19, "future.cancel-write"),
    FUTURE_DROP_READABLE(0x1a, "future.drop-readable"),
    FUTURE_DROP_WRITABLE(0x1b, "future.drop-writable"),
    ERROR_CONTEXT_NEW(0x1c, "error-context.new"),
    ERROR_CONTEXT_DEBUG_MESSAGE(0x1d, "error-context.debug-message"),
    ERROR_CONTEXT_DROP(0x1e, "error-context.drop"),
    WAITABLE_SET_NEW(0x1f, "waitable-set.new"),
    WAITABLE_SET_WAIT(0x20, "waitable-set.wait"),
    WAITABLE_SET_POLL(0x21, "waitable-set.poll"),
    WAITABLE_SET_DROP(0x22, "waitable-set.drop"),
    WAITABLE_JOIN(0x23, "waitable.join"),
    BACKPRESSURE_INC(0x24, "backpressure.inc"),
    BACKPRESSURE_DEC(0x25, "backpressure.dec"),
    THREAD_INDEX(0x26, "thread.index"),
    THREAD_NEW_INDIRECT(0x27, "thread.new-indirect"),
    THREAD_RESUME_LATER(0x28, "thread.resume-later"),
    THREAD_SUSPEND(0x29, "thread.suspend"),
    THREAD_SUSPEND_THEN_RESUME(0x2a, "thread.suspend-then-resume"),
    THREAD_YIELD_THEN_RESUME(0x2b, "thread.yield-then-resume"),
    THREAD_SUSPEND_THEN_PROMOTE(0x2c, "thread.suspend-then-promote"),
    THREAD_YIELD_THEN_PROMOTE(0x2d, "thread.yield-then-promote"),
    STREAM_FORWARD(0x2e, "stream.forward"),
    FUTURE_FORWARD(0x2f, "future.forward"),
    THREAD_SPAWN_REF(0x40, "thread.spawn-ref"),
    THREAD_SPAWN_INDIRECT(0x41, "thread.spawn-indirect"),
    THREAD_AVAILABLE_PARALLELISM(0x42, "thread.available-parallelism");

    companion object {
        private val byOpcode = entries.associateBy { it.opcode }

        /** The op for [opcode], or `null` when the opcode is unassigned. */
        fun of(opcode: Int): CanonOp? = byOpcode[opcode]
    }
}

/** String encoding of a `canonopt` (`0x00` utf8, `0x01` utf16, `0x02` latin1+utf16). */
enum class CanonStringEncoding(val watName: String) {
    UTF8("utf8"),
    UTF16("utf16"),
    LATIN1_UTF16("latin1+utf16"),
}

/** One `canonopt`, in encoded order. */
sealed class CanonOption {
    /** `0x00`..`0x02` string-encoding. */
    class StringEncoding(val encoding: CanonStringEncoding) : CanonOption()

    /** `0x03 m` (memory m). */
    class Memory(val index: UInt) : CanonOption()

    /** `0x04 f` (realloc f). */
    class Realloc(val index: UInt) : CanonOption()

    /** `0x05 f` (post-return f). */
    class PostReturn(val index: UInt) : CanonOption()

    /** `0x06` async. */
    object Async : CanonOption()

    /** `0x07 f` (callback f). */
    class Callback(val index: UInt) : CanonOption()
}

/** One decoded canonical definition; [offset]/[size] cover the whole entry, opcode byte included. */
sealed class ComponentCanon {
    abstract val offset: Int
    abstract val size: Int
    abstract val op: CanonOp
}

/** `0x00 0x00 f opts ft` — `(canon lift (core func f) opts (type ft))`. */
class CanonLift(
    override val offset: Int,
    override val size: Int,
    val coreFuncIndex: UInt,
    val options: List<CanonOption>,
    val typeIndex: UInt,
) : ComponentCanon() {
    override val op: CanonOp get() = CanonOp.LIFT
}

/** `0x01 0x00 f opts` — `(canon lower (func f) opts)`. */
class CanonLower(
    override val offset: Int,
    override val size: Int,
    val funcIndex: UInt,
    val options: List<CanonOption>,
) : ComponentCanon() {
    override val op: CanonOp get() = CanonOp.LOWER
}

/** A built-in whose immediate is a component type index: resource.*, stream.*, future.*. */
class CanonTypeIndexed(
    override val offset: Int,
    override val size: Int,
    override val op: CanonOp,
    val typeIndex: UInt,
    val options: List<CanonOption> = emptyList(),
    val async: Boolean = false,
) : ComponentCanon()

/** `0x09 rs opts` — `(canon task.return (result t)? opts)`. */
class CanonTaskReturn(
    override val offset: Int,
    override val size: Int,
    val result: ComponentReturnType,
    val options: List<CanonOption>,
) : ComponentCanon() {
    override val op: CanonOp get() = CanonOp.TASK_RETURN
}

/** `context.get` / `context.set`: core valtype byte [valType] and context [slot]. */
class CanonContext(
    override val offset: Int,
    override val size: Int,
    override val op: CanonOp,
    val valType: Byte,
    val slot: UInt,
) : ComponentCanon()

/** `waitable-set.wait` / `waitable-set.poll`: core [memoryIndex]; [cancellable] from the legacy flag byte. */
class CanonMemoryIndexed(
    override val offset: Int,
    override val size: Int,
    override val op: CanonOp,
    val memoryIndex: UInt,
    val cancellable: Boolean,
) : ComponentCanon()

/** thread.new-indirect, thread.spawn-ref, thread.spawn-indirect, thread.available-parallelism. */
class CanonThreadCall(
    override val offset: Int,
    override val size: Int,
    override val op: CanonOp,
    val coreTypeIndex: UInt?,
    val tableIndex: UInt?,
    val shared: Boolean,
) : ComponentCanon()

/**
 * Every other built-in: immediate-free ops, `subtask.cancel async?`, `error-context.*` options and the
 * thread ops whose vestigial byte is kept as [cancellable].
 */
class CanonSimple(
    override val offset: Int,
    override val size: Int,
    override val op: CanonOp,
    val async: Boolean = false,
    val cancellable: Boolean = false,
    val options: List<CanonOption> = emptyList(),
) : ComponentCanon()

/** Decodes one `canon` entry; throws [WasmParseException] on an unknown opcode or malformed immediate. */
fun CommonByteBuffer.componentCanon(): ComponentCanon {
    val offset = position()
    val opcode = get().toInt() and 0xff
    val op = CanonOp.of(opcode)
        ?: throw WasmParseException("unknown canon opcode 0x${opcode.toString(16)} at offset 0x${offset.toString(16)}")
    fun size() = position() - offset
    return when (op) {
        CanonOp.LIFT -> {
            requireFuncSort(op)
            val coreFunc = consumeUnsignedUInt()
            val options = canonOptions()
            val type = consumeUnsignedUInt()
            CanonLift(offset, size(), coreFunc, options, type)
        }
        CanonOp.LOWER -> {
            requireFuncSort(op)
            val func = consumeUnsignedUInt()
            val options = canonOptions()
            CanonLower(offset, size(), func, options)
        }
        CanonOp.RESOURCE_NEW, CanonOp.RESOURCE_DROP, CanonOp.RESOURCE_REP,
        CanonOp.STREAM_NEW, CanonOp.STREAM_DROP_READABLE, CanonOp.STREAM_DROP_WRITABLE,
        CanonOp.FUTURE_NEW, CanonOp.FUTURE_DROP_READABLE, CanonOp.FUTURE_DROP_WRITABLE,
        CanonOp.STREAM_FORWARD, CanonOp.FUTURE_FORWARD -> {
            val type = consumeUnsignedUInt()
            CanonTypeIndexed(offset, size(), op, type)
        }
        CanonOp.LEGACY_RESOURCE_DROP_ASYNC -> {
            val type = consumeUnsignedUInt()
            CanonTypeIndexed(offset, size(), op, type, async = true)
        }
        CanonOp.STREAM_READ, CanonOp.STREAM_WRITE, CanonOp.FUTURE_READ, CanonOp.FUTURE_WRITE -> {
            val type = consumeUnsignedUInt()
            val options = canonOptions()
            CanonTypeIndexed(offset, size(), op, type, options)
        }
        CanonOp.STREAM_CANCEL_READ, CanonOp.STREAM_CANCEL_WRITE,
        CanonOp.FUTURE_CANCEL_READ, CanonOp.FUTURE_CANCEL_WRITE -> {
            val type = consumeUnsignedUInt()
            val async = readFlag("async?")
            CanonTypeIndexed(offset, size(), op, type, async = async)
        }
        CanonOp.SUBTASK_CANCEL -> {
            val async = readFlag("async?")
            CanonSimple(offset, size(), op, async = async)
        }
        CanonOp.TASK_RETURN -> {
            val result = componentResultList()
            val options = canonOptions()
            CanonTaskReturn(offset, size(), result, options)
        }
        CanonOp.CONTEXT_GET, CanonOp.CONTEXT_SET -> {
            val valTypeOffset = position()
            val valType = get()
            if (valType != 0x7f.toByte()) {
                throw WasmParseException(
                    "Unsupported ${op.watName} value type 0x${valType.hex()} at offset 0x${valTypeOffset.toString(16)}",
                )
            }
            val slot = consumeUnsignedUInt()
            CanonContext(offset, size(), op, valType, slot)
        }
        CanonOp.THREAD_YIELD, CanonOp.THREAD_SUSPEND, CanonOp.THREAD_SUSPEND_THEN_RESUME,
        CanonOp.THREAD_YIELD_THEN_RESUME, CanonOp.THREAD_SUSPEND_THEN_PROMOTE, CanonOp.THREAD_YIELD_THEN_PROMOTE -> {
            val cancellable = readFlag("cancellable")
            CanonSimple(offset, size(), op, cancellable = cancellable)
        }
        CanonOp.WAITABLE_SET_WAIT, CanonOp.WAITABLE_SET_POLL -> {
            val cancellable = readFlag("cancellable")
            val memory = consumeUnsignedUInt()
            CanonMemoryIndexed(offset, size(), op, memory, cancellable)
        }
        CanonOp.ERROR_CONTEXT_NEW, CanonOp.ERROR_CONTEXT_DEBUG_MESSAGE -> {
            val options = canonOptions()
            CanonSimple(offset, size(), op, options = options)
        }
        CanonOp.THREAD_NEW_INDIRECT -> {
            val type = consumeUnsignedUInt()
            val table = consumeUnsignedUInt()
            CanonThreadCall(offset, size(), op, type, table, shared = false)
        }
        CanonOp.THREAD_SPAWN_REF -> {
            val shared = readFlag("shared?")
            val type = consumeUnsignedUInt()
            CanonThreadCall(offset, size(), op, type, null, shared)
        }
        CanonOp.THREAD_SPAWN_INDIRECT -> {
            val shared = readFlag("shared?")
            val type = consumeUnsignedUInt()
            val table = consumeUnsignedUInt()
            CanonThreadCall(offset, size(), op, type, table, shared)
        }
        CanonOp.THREAD_AVAILABLE_PARALLELISM -> {
            val shared = readFlag("shared?")
            CanonThreadCall(offset, size(), op, null, null, shared)
        }
        CanonOp.TASK_CANCEL, CanonOp.LEGACY_BACKPRESSURE_SET, CanonOp.SUBTASK_DROP, CanonOp.ERROR_CONTEXT_DROP,
        CanonOp.WAITABLE_SET_NEW, CanonOp.WAITABLE_SET_DROP, CanonOp.WAITABLE_JOIN, CanonOp.BACKPRESSURE_INC,
        CanonOp.BACKPRESSURE_DEC, CanonOp.THREAD_INDEX, CanonOp.THREAD_RESUME_LATER -> CanonSimple(offset, size(), op)
    }
}

/** Reads the `0x00` func sort byte that follows the lift/lower opcode. */
private fun CommonByteBuffer.requireFuncSort(op: CanonOp) {
    val sortOffset = position()
    val sort = get()
    if (sort != 0x00.toByte()) {
        throw WasmParseException(
            "Invalid ${op.watName} sort byte 0x${sort.hex()} at offset 0x${sortOffset.toString(16)}",
        )
    }
}

/** Reads `opts ::= vec(<canonopt>)`. */
private fun CommonByteBuffer.canonOptions(): List<CanonOption> {
    val options = mutableListOf<CanonOption>()
    consumeArray {
        val optionOffset = position()
        options += when (val code = get()) {
            0x00.toByte() -> CanonOption.StringEncoding(CanonStringEncoding.UTF8)
            0x01.toByte() -> CanonOption.StringEncoding(CanonStringEncoding.UTF16)
            0x02.toByte() -> CanonOption.StringEncoding(CanonStringEncoding.LATIN1_UTF16)
            0x03.toByte() -> CanonOption.Memory(consumeUnsignedUInt())
            0x04.toByte() -> CanonOption.Realloc(consumeUnsignedUInt())
            0x05.toByte() -> CanonOption.PostReturn(consumeUnsignedUInt())
            0x06.toByte() -> CanonOption.Async
            0x07.toByte() -> CanonOption.Callback(consumeUnsignedUInt())
            else -> throw WasmParseException(
                "Unknown canon option 0x${code.hex()} at offset 0x${optionOffset.toString(16)}",
            )
        }
    }
    return options
}
