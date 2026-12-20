package org.jetbrains.hexana.wasm.components

import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.wasm.components.Alias.componentCoreAlias
import org.jetbrains.hexana.wasm.sections.StandardTypesParser.coreRecType
import org.jetbrains.hexana.wasm.sections.StandardTypesParser.subtypeFromCode
import org.jetbrains.hexana.wasm.sections.WasmExternalType
import org.jetbrains.hexana.wasm.sections.WasmImportRecord
import org.jetbrains.hexana.wasm.sections.WasmParseException
import org.jetbrains.hexana.wasm.sections.WasmSection
import org.jetbrains.hexana.wasm.sections.WasmSectionUnresolved
import org.jetbrains.hexana.wasm.sections.consumeArray
import org.jetbrains.hexana.wasm.sections.consumeArrayPartial
import org.jetbrains.hexana.wasm.sections.consumeString
import org.jetbrains.hexana.wasm.sections.coreExternType
import org.jetbrains.hexana.wasm.sections.importRecord

class WasmComponentCoreTypeSection(sectionSize: Int, sectionOffset: Int, contentSize: Int, contentOffset: Int): WasmSection("CoreTypes", sectionSize,
    sectionOffset,
    contentSize,
    contentOffset) {

    companion object {
        const val SECTION_ID: Byte = 3
    }

    constructor(s: WasmSectionUnresolved): this(s.sectionSize, s.sectionOffset, s.contentSize, s.contentOffset)

    fun CommonByteBuffer.scanTypes(): List<WasmComponentCoreType> {
        val types = mutableListOf<WasmComponentCoreType>()
        position(contentOffset)
        consumeArray(contentOffset + contentSize) {
            types.add(componentCoreType())
        }

        return types
    }

    /** Returns the decoded core-type prefix and the first unreadable entry offset. */
    fun CommonByteBuffer.scanTypesPartial(): Pair<List<WasmComponentCoreType>, Int?> = run {
        position(contentOffset)
        consumeArrayPartial(contentOffset + contentSize) { componentCoreType() }
            .let { it.values to it.failureOffset }
    }
}

/**
 * Reads `core:deftype ::= rt:<core:rectype> | 0x00 0x50 x*:vec(<core:typeidx>) ct:<core:comptype>
 * | mt:<core:moduletype>`.
 */
fun CommonByteBuffer.componentCoreType(): WasmComponentCoreType {
    val offset = position()
    return when (get()) {
        0x50.toByte() -> componentCoreModuleTypeBody()
        0x00.toByte() -> {
            val second = get()
            if (second != 0x50.toByte()) {
                throw WasmParseException(
                    "Invalid component core sub type prefix 0x00 0x${second.hex()} at offset 0x${offset.toString(16)}",
                )
            }
            subtypeFromCode(-0x30, offset)
        }
        else -> {
            position(offset)
            coreRecType()
        }
    }
}

/** Reads `core:moduletype ::= 0x50 md*:vec(<core:moduledecl>)` including the `0x50` byte. */
fun CommonByteBuffer.componentCoreModuleType(): WasmComponentCoreModuleType {
    val offset = position()
    val byte = get()
    if (byte != 0x50.toByte()) {
        throw WasmParseException("Invalid component core module type 0x${byte.hex()} at offset 0x${offset.toString(16)}")
    }
    return componentCoreModuleTypeBody()
}

/** Reads `vec(<core:moduledecl>)` of a module type whose `0x50` byte is already consumed. */
private fun CommonByteBuffer.componentCoreModuleTypeBody(): WasmComponentCoreModuleType {
    val list = mutableListOf<ComponentCoreModuleDeclaration>()
    consumeArray {
        val tagOffset = position()
        val declaration = when (val tag = get()) {
            0x00.toByte() -> ComponentCoreModuleImportDeclaration(importRecord())
            0x01.toByte() -> ComponentCoreModuleTypeDeclaration(coreRecType())
            0x02.toByte() -> ComponentCoreModuleAliasDeclaration(componentCoreAlias())
            0x03.toByte() -> {
                val name = consumeString()
                val type = coreExternType()
                ComponentCoreModuleExportDeclaration(tagOffset, position() - tagOffset, name, type)
            }
            else -> throw WasmParseException(
                "Invalid component core module declaration 0x${tag.hex()} at offset 0x${tagOffset.toString(16)}",
            )
        }
        list.add(declaration)
    }
    return WasmComponentCoreModuleType(list)
}

interface WasmComponentCoreType: InstanceDeclaration

sealed class ComponentCoreModuleDeclaration
class ComponentCoreModuleImportDeclaration(val i: WasmImportRecord): ComponentCoreModuleDeclaration()
class ComponentCoreModuleTypeDeclaration(val t: WasmComponentCoreType): ComponentCoreModuleDeclaration()
class ComponentCoreModuleAliasDeclaration(val a: ComponentCoreAliasDef): ComponentCoreModuleDeclaration()

/**
 * `core:exportdecl ::= n:<core:name> t:<core:externtype>` of a module type. [offset]/[size] cover the
 * declaration including its `0x03` tag.
 */
class ComponentCoreModuleExportDeclaration(
    val offset: Int,
    val size: Int,
    val name: String,
    val type: WasmExternalType,
): ComponentCoreModuleDeclaration()

class WasmComponentCoreModuleType(val list: List<ComponentCoreModuleDeclaration>) : WasmComponentCoreType
sealed class ComponentCoreTypeDef: InstanceDeclaration
