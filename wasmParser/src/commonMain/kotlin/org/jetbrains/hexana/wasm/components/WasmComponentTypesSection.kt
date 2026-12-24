package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.components.Alias.componentAlias
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeString
import org.jetbrains.hexana.wasm.sections.consumeArrayPartial
import org.jetbrains.hexana.wasm.sections.consumeUnsignedInt
import org.jetbrains.hexana.wasm.sections.consumeUnsignedUInt

class WasmComponentTypesSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("Types", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset
) {
    companion object {
        const val SECTION_ID: Byte = 7
    }

    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    fun CommonByteBuffer.scanTypes(): List<ComponentDefType> {
        position(contentOffset)
        val types = mutableListOf<ComponentDefType>()
        consumeArray(contentOffset + contentSize) {
            types.add(componentDefType())
        }
        return types
    }

    /** Returns the decoded type prefix and the first unreadable entry offset. */
    fun CommonByteBuffer.scanTypesPartial(): Pair<List<ComponentDefType>, Int?> = run {
        position(contentOffset)
        consumeArrayPartial(contentOffset + contentSize) { componentDefType() }.let { it.values to it.failureOffset }
    }
}


sealed class ComponentDefType: InstanceDeclaration

class ComponentAliasedType(val alias: ComponentAlias) : ComponentDefType()

class ComponentImportedType(val import: WasmComponentImport) : ComponentDefType()

sealed class ComponentPrimitiveType: ComponentDefType()
object ComponentPrimitiveBoolType: ComponentPrimitiveType()
object ComponentPrimitiveS8Type: ComponentPrimitiveType()
object ComponentPrimitiveU8Type: ComponentPrimitiveType()
object ComponentPrimitiveS16Type: ComponentPrimitiveType()
object ComponentPrimitiveU16Type: ComponentPrimitiveType()
object ComponentPrimitiveS32Type: ComponentPrimitiveType()
object ComponentPrimitiveU32Type: ComponentPrimitiveType()
object ComponentPrimitiveS64Type: ComponentPrimitiveType()
object ComponentPrimitiveU64Type: ComponentPrimitiveType()
object ComponentPrimitiveF32Type: ComponentPrimitiveType()
object ComponentPrimitiveF64Type: ComponentPrimitiveType()
object ComponentPrimitiveCharType: ComponentPrimitiveType()
object ComponentPrimitiveString: ComponentPrimitiveType()
object ComponentPrimitiveErrorContext: ComponentPrimitiveType()

sealed class ComponentDefValueType: ComponentDefType()
class ComponentRecordType(val fields: List<LabelValueType>): ComponentDefValueType()
class ComponentVariantType(val variants: List<CaseLabelValueType>): ComponentDefValueType()
class ComponentListType(val elementType: ComponentValueType) : ComponentDefValueType()
class ComponentArrayType(val elementType: ComponentValueType, val len: UInt) : ComponentDefValueType()
class ComponentTupleType(val elementTypes: List<ComponentValueType>) : ComponentDefValueType()
class ComponentFlagType(val flags: List<String>) : ComponentDefValueType()
class ComponentEnumType(val entries: List<String>) : ComponentDefValueType()
class ComponentOptionType(val option: ComponentValueType) : ComponentDefValueType()
class ComponentResultType(val result: ComponentValueType?, val error: ComponentValueType? = null) : ComponentDefValueType()
class ComponentOwnType(val idx: UInt) : ComponentDefValueType()
class ComponentBorrowType(val idx: UInt) : ComponentDefValueType()
class ComponentStreamType(val stream: ComponentValueType? = null) : ComponentDefValueType()
class ComponentFutureType(val future: ComponentValueType? = null) : ComponentDefValueType()

/** `defvaltype ::= 0x63 k:<valtype> v:<valtype>` — `(map k v)` 🗺️. */
class ComponentMapType(val key: ComponentValueType, val value: ComponentValueType) : ComponentDefValueType()

/** `defvaltype ::= 0x62 lt*:vec(<labelvaltype>)` — `(union (case "l" t)*)` 💍. */
class ComponentUnionType(val cases: List<LabelValueType>) : ComponentDefValueType()

class LabelValueType(val label: String, val value: ComponentValueType)
class CaseLabelValueType(val label: String, val value: ComponentValueType? = null)

interface ComponentReturnType

sealed class ComponentValueType: ComponentDefValueType(), ComponentReturnType
class ComponentValueIdxType(val idx: UInt) : ComponentValueType()
class ComponentPrimitiveValueType(val type: ComponentPrimitiveType) : ComponentValueType()

object ComponentVoidType: ComponentReturnType

sealed class ComponentRoutineType(val params: List<LabelValueType>, val ret: ComponentReturnType) : ComponentDefType()
class ComponentFunctionType(params: List<LabelValueType>, ret: ComponentReturnType): ComponentRoutineType(params, ret)
class ComponentAsyncFunctionType(params: List<LabelValueType>, ret: ComponentReturnType): ComponentRoutineType(params, ret)

class ComponentType(val cd: List<ComponentDeclaration>): ComponentDefType()

sealed class ComponentDeclaration
class ComponentImportDeclaration(val id: ImportDeclaration): ComponentDeclaration()
class ComponentInstanceDeclaration(val id: InstanceDeclaration): ComponentDeclaration()

class ComponentInstanceType(val cd: List<InstanceDeclaration>): ComponentDefType()

/** `importdecl`; [versionSuffix], [implements] and [externalId] come from the `nameattributes` 0x02 attributes. */
class ImportDeclaration(
    val importName: String,
    val ed: ComponentExternDescription,
    val versionSuffix: String? = null,
    val implements: String? = null,
    val externalId: String? = null,
): ComponentDeclaration()

/** `exportdecl`; [versionSuffix], [implements] and [externalId] come from the `nameattributes` 0x02 attributes. */
class ExportDeclaration(
    val exportName: String,
    val ed: ComponentExternDescription,
    val versionSuffix: String? = null,
    val implements: String? = null,
    val externalId: String? = null,
): InstanceDeclaration

sealed class ComponentExternDescription
class ComponentExternCoreType(val idx: UInt): ComponentExternDescription()
class ComponentExternType(val idx: UInt): ComponentExternDescription()
class ComponentExternValueBound(val bound: ValueBound): ComponentExternDescription()
class ComponentExternTypeBound(val bound: TypeBound): ComponentExternDescription()
class ComponentExternComponent(val idx: UInt): ComponentExternDescription()
class ComponentExternInstance(val idx: UInt): ComponentExternDescription()

sealed class ValueBound
class ValueBoundType(val idx: UInt): ValueBound()
class ValueBoundValue(val type: ComponentValueType): ValueBound()

sealed class TypeBound
class TypeBoundType(val idx: UInt): TypeBound()
class TypeBoundSubResource(): TypeBound()

sealed class ComponentResourceType: ComponentDefValueType()
class ComponentAsyncFuncResourceType(val funcIdx: UInt, val callbackIdx: UInt?): ComponentResourceType()
/**
 * `resourcetype ::= 0x3f t:<core:valtype> f?:<core:funcidx>?`. [funcIdx] is the destructor (`null` = none),
 * [rep] the core valtype byte of the representation (`0x7f` = i32).
 */
class ComponentSyncFuncResourceType(val funcIdx: UInt? = null, val rep: Byte = 0x7f): ComponentResourceType()

interface InstanceDeclaration
fun CommonByteBuffer.componentDefType(): ComponentDefType {
    val byte = get()
    return when (byte) {
        in 0x62.toByte()..0x7f.toByte() -> {
            position(position() - 1)
            componentDefValType()
        }

        0x41.toByte() -> {
            componentType()
        }

        0x42.toByte() -> {
            componentInstantType()
        }

        0x3e.toByte() -> {
            val subByte = get()
            if (subByte == 0x7f.toByte()) {
                componentResourceType(true)
            } else throw WasmParseException("Unsupported component resource type discriminator: 0x${subByte.hex()}")
        }

        0x3f.toByte() -> {
            val repOffset = position()
            val rep = get()
            if (rep !in CORE_NUMERIC_VALTYPES) {
                throw WasmParseException(
                    "Unsupported resource representation 0x${rep.hex()} at offset 0x${repOffset.toString(16)}",
                )
            }
            ComponentSyncFuncResourceType(readOptional("resource destructor") { consumeUnsignedUInt() }, rep)
        }

        0x40.toByte(), 0x43.toByte() -> {
            componentFunctionType(byte == 0x43.toByte())
        }

        else -> throw WasmParseException("Unsupported component definition type discriminator: 0x${byte.toInt().and(0xff).toString(16)}")
    }
}

fun CommonByteBuffer.componentDefValType(): ComponentDefValueType {
    val byte = get()
    return when (byte) {
        in 0x73.toByte() ..0x7f.toByte(),
        0x64.toByte() -> {
            position(position() - 1)
            ComponentPrimitiveValueType(componentPrimitiveType()!!)
        }
        0x62.toByte() -> {
            ComponentUnionType(mutableListOf<LabelValueType>().apply {
                consumeArray {
                    add(labelValueType())
                }
            })
        }
        0x63.toByte() -> {
            val key = componentValueType()
            ComponentMapType(key, componentValueType())
        }
        0x65.toByte() -> ComponentFutureType(readOptional("future payload") { componentValueType() })
        0x66.toByte() -> ComponentStreamType(readOptional("stream payload") { componentValueType() })
        0x67.toByte() -> {
            ComponentArrayType(componentValueType(), consumeUnsignedUInt())
        }
        0x68.toByte() -> {
            ComponentBorrowType(consumeUnsignedUInt())
        }
        0x69.toByte() -> {
            ComponentOwnType(consumeUnsignedUInt())
        }
        0x6a.toByte() -> {
            val result = readOptional("result ok type") { componentValueType() }
            val error = readOptional("result error type") { componentValueType() }
            ComponentResultType(result, error)
        }
        0x6b.toByte() -> {
            ComponentOptionType(componentValueType())
        }
        0x6d.toByte() -> {
            ComponentEnumType(mutableListOf<String>().apply {
                consumeArray {
                    add(consumeString())
                }
            })
        }
        0x6e.toByte() -> {
            ComponentFlagType(mutableListOf<String>().apply {
                consumeArray {
                    add(consumeString())
                }
            })
        }
        0x6f.toByte() -> {
            ComponentTupleType(mutableListOf<ComponentValueType>().apply {
                consumeArray {
                    add(componentValueType())
                }
            })
        }
        0x70.toByte() -> {
            ComponentListType(componentValueType())
        }
        0x71.toByte() -> {
            val variants = mutableListOf<CaseLabelValueType>()
            consumeArray {
                // case ::= l:<labellit> t?:<valtype>? 0x00
                val label = consumeString()
                val caseType = CaseLabelValueType(label, readOptional("variant case type") { componentValueType() })
                val trailerOffset = position()
                val trailer = get()
                if (trailer != 0x00.toByte()) {
                    throw WasmParseException(
                        "Invalid variant case trailer 0x${trailer.hex()} at offset 0x${trailerOffset.toString(16)}",
                    )
                }
                variants.add(caseType)
            }
            ComponentVariantType(variants)
        }
        0x72.toByte() -> {
            val flags = mutableListOf<LabelValueType>()
            consumeArray {
                flags.add(labelValueType())
            }
            ComponentRecordType(flags)
        }
        else -> throw WasmParseException("Unsupported component definition value type discriminator: 0x${byte.toInt().and(0xff).toString(16)}")
    }
}

/** Core numeric valtypes allowed as a resource representation: i32, i64, f32, f64. */
private val CORE_NUMERIC_VALTYPES = setOf<Byte>(0x7f, 0x7e, 0x7d, 0x7c)

fun CommonByteBuffer.componentValueType(): ComponentValueType {
    return componentPrimitiveType()?.let { ComponentPrimitiveValueType(it) } ?: run {
        position(position() - 1)
        ComponentValueIdxType(consumeUnsignedUInt())
    }
}

fun CommonByteBuffer.componentPrimitiveType(): ComponentPrimitiveType? {
    return when (get()) {
        0x64.toByte() -> ComponentPrimitiveErrorContext
        0x73.toByte() -> ComponentPrimitiveString
        0x74.toByte() -> ComponentPrimitiveCharType
        0x75.toByte() -> ComponentPrimitiveF64Type
        0x76.toByte() -> ComponentPrimitiveF32Type
        0x77.toByte() -> ComponentPrimitiveU64Type
        0x78.toByte() -> ComponentPrimitiveS64Type
        0x79.toByte() -> ComponentPrimitiveU32Type
        0x7a.toByte() -> ComponentPrimitiveS32Type
        0x7b.toByte() -> ComponentPrimitiveU16Type
        0x7c.toByte() -> ComponentPrimitiveS16Type
        0x7d.toByte() -> ComponentPrimitiveU8Type
        0x7e.toByte() -> ComponentPrimitiveS8Type
        0x7f.toByte() -> ComponentPrimitiveBoolType
        else -> null
    }
}

fun CommonByteBuffer.componentDeclaration(): ComponentDeclaration {
    return when(get()) {
        0x03.toByte() -> {
            ComponentImportDeclaration(importDeclaration())
        }
        else -> {
            position(position() - 1)
            ComponentInstanceDeclaration(instanceDeclaration())
        }
    }
}

fun CommonByteBuffer.importDeclaration(): ImportDeclaration {
    val name = componentExternName()
    return ImportDeclaration(name.name, externDescription(), name.versionSuffix, name.implements, name.externalId)
}

fun CommonByteBuffer.instanceDeclaration(): InstanceDeclaration {
    val type = get()
    return when (type) {
        0x00.toByte() -> {
            componentCoreType()
        }
        0x01.toByte() -> {
            componentDefType()
        }
        0x02.toByte() -> {
            componentAlias()
        }
        0x04.toByte() -> {
            exportDeclaration()
        }
        else -> throw WasmParseException("Unsupported component instance declaration discriminator: 0x${type.toInt().and(0xff).toString(16)}")
    }
}

fun CommonByteBuffer.exportDeclaration(): ExportDeclaration {
    val name = componentExternName()
    return ExportDeclaration(name.name, externDescription(), name.versionSuffix, name.implements, name.externalId)
}

fun CommonByteBuffer.componentType(): ComponentType {
    val list = mutableListOf<ComponentDeclaration>()
    consumeArray {
        list.add(componentDeclaration())
    }
    return ComponentType(list)
}

fun CommonByteBuffer.componentInstantType(): ComponentInstanceType  {
    val list = mutableListOf<InstanceDeclaration>()
    consumeArray {
        list.add(instanceDeclaration())
    }
    return ComponentInstanceType(list)
}

/**
 * Reads the resource body after the `0x7f` rep byte. [isAsync] = legacy `0x3e` (dtor + optional callback);
 * otherwise `0x3f` with an optional dtor.
 */
fun CommonByteBuffer.componentResourceType(isAsync: Boolean): ComponentResourceType {
    return if (isAsync) {
        val funcIdx = consumeUnsignedUInt()
        val callbackIdx = readOptional("resource callback") { consumeUnsignedUInt() }
        ComponentAsyncFuncResourceType(funcIdx, callbackIdx)
    } else {
        ComponentSyncFuncResourceType(readOptional("resource destructor") { consumeUnsignedUInt() })
    }
}

fun CommonByteBuffer.externDescription(): ComponentExternDescription {
   return when(get()) {
       0x00.toByte() -> {
           if (get() != 0x11.toByte())
               throw WasmParseException("Unsupported component core type discriminator")
           val type = consumeUnsignedUInt()
           ComponentExternCoreType(type)
       }
       0x01.toByte() -> {
           val type = consumeUnsignedUInt()
           ComponentExternType(type)
       }
       0x02.toByte() -> {
           ComponentExternValueBound(valueBound())
       }
       0x03.toByte() -> {
           ComponentExternTypeBound(typeBound())
       }
       0x04.toByte() -> {
           ComponentExternComponent(consumeUnsignedUInt())
       }
       0x05.toByte() -> {
           ComponentExternInstance(consumeUnsignedUInt())
       }
       else -> throw WasmParseException("Unsupported component extern description discriminator")
   }
}

fun CommonByteBuffer.typeBound(): TypeBound {
    return when(val bound = get()) {
        0x00.toByte() -> TypeBoundType(consumeUnsignedUInt())
        0x01.toByte() -> TypeBoundSubResource()
        else -> throw WasmParseException("Invalid type bound discriminant: 0x${bound.hex()}")
    }
}

/**
 * Reads the value case of `externtype` after its `0x02` byte, in either of two forms:
 * - Binary.md at 96da1d4f: `valuebound ::= 0x00 i:<valueidx> | 0x01 t:<valtype>`;
 * - wasm-tools 1.245.1: a bare `t:<valtype>` without the bound byte, read as [ValueBoundValue].
 *
 * A bound begins only with `0x00` or `0x01`, so any other first byte of a `valtype` belongs to the second form.
 * Type indices 0 and 1 in the second form look like a bound and are always read as one. The section then usually
 * fails to decode, but if the bytes happen to fit, the entry is misread without a failure.
 */
fun CommonByteBuffer.valueBound(): ValueBound {
    val offset = position()
    return when (val first = get().toInt() and 0xff) {
        0x00 -> ValueBoundType(consumeUnsignedUInt())
        0x01 -> ValueBoundValue(componentValueType())
        // A valtype index is signed, so the one-byte values from 0x40 are negative and not an index.
        in 0x02..0x3f, 0x64, in 0x73..0xff -> {
            position(offset)
            ValueBoundValue(componentValueType())
        }
        else -> throw WasmParseException(
            "Unsupported component value bound 0x${first.toString(16)} at offset 0x${offset.toString(16)}",
        )
    }
}

fun CommonByteBuffer.componentFunctionType(isAsync: Boolean): ComponentRoutineType {
    val params = mutableListOf<LabelValueType>()
    consumeArray {
        params.add(labelValueType())
    }
    val results = componentResultList()
    return if(isAsync) {
        ComponentAsyncFunctionType(params, results)
    } else {
        ComponentFunctionType(params, results)
    }
}

/** Reads `resultlist ::= 0x00 t:<valtype> | 0x01 0x00`; anything else throws [WasmParseException]. */
fun CommonByteBuffer.componentResultList(): ComponentReturnType {
    val offset = position()
    return when (val v = get()) {
        0x00.toByte() -> componentValueType()
        0x01.toByte() -> {
            val tail = get()
            if (tail != 0x00.toByte()) {
                throw WasmParseException("Invalid empty result list 0x01 0x${tail.hex()} at offset 0x${offset.toString(16)}")
            }
            ComponentVoidType
        }
        else -> throw WasmParseException(
            "Unsupported component function result discriminator 0x${v.hex()} at offset 0x${offset.toString(16)}",
        )
    }
}

fun CommonByteBuffer.labelValueType(): LabelValueType {
    return LabelValueType(consumeString(), componentValueType())
}
