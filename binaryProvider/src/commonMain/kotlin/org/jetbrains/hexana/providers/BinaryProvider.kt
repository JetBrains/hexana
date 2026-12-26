package org.jetbrains.hexana.providers

import org.jetbrains.hexana.parsing.common.NativeByteRange
import org.jetbrains.hexana.providers.elf.debugSectionSpan
import org.jetbrains.hexana.providers.macho.machODebugSectionSpan
import org.jetbrains.hexana.io.readBytes
import org.jetbrains.hexana.io.asLargeBytes
import org.jetbrains.hexana.io.LargeBytes
import org.jetbrains.hexana.io.BytesNotLoadedException
import org.jetbrains.hexana.io.isFullyLoaded
import org.jetbrains.hexana.io.CommonByteBuffer
import org.jetbrains.hexana.io.containsRange
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.parsing.common.NativeBinaryFormat
import org.jetbrains.hexana.parsing.common.NativeBinaryFormatDetector
import org.jetbrains.hexana.parsing.common.NativeParserDiagnostic
import org.jetbrains.hexana.providers.elf.ArmAttributesParser
import org.jetbrains.hexana.providers.elf.ElfDwarfAccessor
import org.jetbrains.hexana.providers.elf.ElfDynamicEntry
import org.jetbrains.hexana.providers.elf.ElfHeader
import org.jetbrains.hexana.providers.elf.ElfParser
import org.jetbrains.hexana.providers.elf.ElfProgramHeader
import org.jetbrains.hexana.providers.elf.ElfRelocation
import org.jetbrains.hexana.providers.elf.ElfSectionHeader
import org.jetbrains.hexana.providers.elf.ElfSymbol
import org.jetbrains.hexana.providers.macho.MachODwarfAccessor
import org.jetbrains.hexana.providers.macho.MachODylibCommand
import org.jetbrains.hexana.providers.macho.MachODysymtabCommand
import org.jetbrains.hexana.providers.macho.MachOFatArch
import org.jetbrains.hexana.providers.macho.MachOFatHeader
import org.jetbrains.hexana.providers.macho.MachOHeader
import org.jetbrains.hexana.providers.macho.MachOLoadCommand
import org.jetbrains.hexana.providers.macho.MachOParser
import org.jetbrains.hexana.providers.macho.MachORelocation
import org.jetbrains.hexana.providers.macho.MachOSection
import org.jetbrains.hexana.providers.macho.MachOSegment
import org.jetbrains.hexana.providers.macho.MachOSymbol
import org.jetbrains.hexana.providers.macho.MachOSymtabCommand
import org.jetbrains.hexana.providers.macho.MachOUuid
import org.jetbrains.hexana.providers.pe.PeArchiveFile
import org.jetbrains.hexana.providers.pe.PeArchiveMember
import org.jetbrains.hexana.providers.pe.PeBaseRelocation
import org.jetbrains.hexana.providers.pe.PeCoffHeader
import org.jetbrains.hexana.providers.pe.PeCoffSymbol
import org.jetbrains.hexana.providers.pe.PeDebugEntry
import org.jetbrains.hexana.providers.pe.PeDosHeader
import org.jetbrains.hexana.providers.pe.PeExportDirectory
import org.jetbrains.hexana.providers.pe.PeImportLibrary
import org.jetbrains.hexana.providers.pe.PeOptionalHeader
import org.jetbrains.hexana.providers.pe.PeParser
import org.jetbrains.hexana.providers.pe.PeSection
import org.jetbrains.hexana.providers.pe.clr.ClrEmbeddedPortablePdb
import org.jetbrains.hexana.providers.pe.clr.ClrMetadata
import org.jetbrains.hexana.providers.pe.clr.ClrMetadataParser
import org.jetbrains.hexana.providers.pe.clr.ClrReadyToRunImage
import org.jetbrains.hexana.providers.pe.clr.ClrPortablePdb
import org.jetbrains.hexana.providers.pe.clr.ClrReadyToRunParser
import kotlin.concurrent.Volatile
import org.jetbrains.hexana.providers.format.WasmSymbolMap
import org.jetbrains.hexana.tar.TarEntry
import org.jetbrains.hexana.tar.TarParser
import org.jetbrains.hexana.zip.ZipEntry
import org.jetbrains.hexana.zip.ZipParser
import org.jetbrains.hexana.wasm.WasmModule
import org.jetbrains.hexana.wasm.WasmNamedRange
import org.jetbrains.hexana.wasm.SectionScanFailure
import org.jetbrains.hexana.wasm.SectionScanFailureKind
import org.jetbrains.hexana.wasm.WasmParseSuccess
import org.jetbrains.hexana.wasm.customSectionByName
import org.jetbrains.hexana.wasm.analysis.GraalJavaSymbol
import org.jetbrains.hexana.wasm.analysis.GraalSymbolDemangler
import org.jetbrains.hexana.wasm.analysis.GraalWebImageDetector
import org.jetbrains.hexana.wasm.analysis.GraalWebImageInfo
import org.jetbrains.hexana.wasm.analysis.KotlinWasmDetector
import org.jetbrains.hexana.wasm.analysis.KotlinWasmInfo
import org.jetbrains.hexana.wasm.analysis.KotlinWasmNameParser
import org.jetbrains.hexana.wasm.analysis.KotlinWasmSymbol
import org.jetbrains.hexana.wasm.analysis.MinificationResult
import org.jetbrains.hexana.wasm.analysis.MonosAnalyzer
import org.jetbrains.hexana.wasm.analysis.MonosResult
import org.jetbrains.hexana.wasm.analysis.WasmMinificationDetector
import org.jetbrains.hexana.wasm.analysis.WasmProposal
import org.jetbrains.hexana.wasm.analysis.WasmProposalDetector
import org.jetbrains.hexana.wasm.analysis.garbage.GarbageAnalyzer
import org.jetbrains.hexana.wasm.analysis.garbage.GarbageResult
import org.jetbrains.hexana.wasm.analysis.BinarySizeNode
import org.jetbrains.hexana.wasm.analysis.SizeAnalysisBuilder
import org.jetbrains.hexana.wasm.analysis.SizeNode
import org.jetbrains.hexana.wasm.analysis.callgraph.CallGraphBuilder
import org.jetbrains.hexana.wasm.analysis.callgraph.CallGraphResult
import org.jetbrains.hexana.wasm.analysis.dispatch.DispatchCandidates
import org.jetbrains.hexana.wasm.analysis.dispatch.DispatchCandidatesBuilder
import org.jetbrains.hexana.wasm.analysis.typegraph.TypeGraphIndex
import org.jetbrains.hexana.wasm.analysis.typegraph.TypeGraphIndexBuilder
import org.jetbrains.hexana.wasm.analysis.exceptions.ExceptionPropagation
import org.jetbrains.hexana.wasm.analysis.exceptions.ExceptionPropagationBuilder
import org.jetbrains.hexana.wasm.analysis.exceptions.WasmExceptionTags
import org.jetbrains.hexana.wasm.analysis.exceptions.WasmExceptionTagsBuilder
import org.jetbrains.hexana.wasm.analysis.graph.DominatorResult
import org.jetbrains.hexana.wasm.analysis.graph.DominatorTree
import org.jetbrains.hexana.wasm.WasmParser
import org.jetbrains.hexana.wasm.components.*
import org.jetbrains.hexana.wasm.dwarf.WasmDwarfAccessor
import org.jetbrains.hexana.wasm.sections.*

sealed interface BinaryProvider {
    /**
     * Returns a buffer view with an independent position cursor on every access.
     * The underlying bytes are shared; the cursor is private to the caller, so concurrent
     * readers (e.g. UI panels triggered on `Dispatchers.IO`) cannot clobber each other.
     *
     * Implementations MUST return `sharedBytes.duplicate()`, never the same instance twice.
     * Callers that need cursor continuity across multiple reads MUST cache the result into
     * a local: `val buf = bytes; buf.position(...); buf.get(...)` — `bytes; bytes` would
     * give two different cursors.
     */
    val bytes: CommonByteBuffer

    /**
     * Hierarchical size breakdown of the binary, or `null` when the format
     * does not (yet) support size profiling.
     */
    val sizeAnalysis: BinarySizeNode? get() = null

    val strings: List<BinaryStringRecord> get() = emptyList()

    /**
     * Top-level structural regions of the binary (e.g. sections, segments),
     * each with a byte offset, size, and human-readable label. Used by the
     * hex viewer to apply very subtle background tinting so the user can
     * visually distinguish structural boundaries without distraction.
     *
     * Returns an empty list when the format is unknown or has no meaningful
     * structure to expose.
     */
    val structureRanges: List<StructureRange> get() = emptyList()

    /**
     * Size of the whole file the provider describes. Larger than [bytes] when the host could
     * load only the head of the file (see [MAX_BINARY_WINDOW_BYTES]); only providers whose
     * format is fully described by its head (GGUF, safetensors) are told the real size and
     * use it to place structures beyond the loaded bytes. Everything else describes [bytes].
     */
    val fileSize: Long get() = bytes.size.toLong()

    /**
     * How much of the [fileLength]-byte file on disk this provider's structures describe; see
     * [ParseCoverage]. By default the provider covers the file when it parsed all of it
     * ([fileSize]); formats that can tell their structures ended inside the bytes they read
     * (PE headers ahead of an overlay, a capture that hit its packet cap) say so.
     */
    fun parseCoverage(fileLength: Long): ParseCoverage = prefixCoverage(fileLength)
}

/**
 * A named byte range representing a top-level structural region of a binary
 * (e.g. a Wasm section, an ELF section, a Mach-O segment).
 */
data class StructureRange(
    val offset: Long,
    val size: Long,
    val label: String,
    /**
     * Optional tab description that this structure range corresponds to in the
     * bottom panel. When non-null, section navigation arrows can switch to the
     * matching tab automatically.
     */
    val tabName: String? = null,
)

/**
 * Builds a [StructureRange] for a region, or `null` when the region is empty or does
 * not lie inside a [fileSize]-byte file.
 *
 * The hex viewers binary-search a sorted list of ranges to find the one covering the
 * caret, so a region a malformed header declares past the end of the file must never
 * make it into the list. Formats whose offsets come straight from unvalidated header
 * fields build their ranges with `mapNotNull { structureRangeOrNull(...) }`.
 *
 * The bound is written as `offset > fileSize - size` rather than
 * `offset + size > fileSize` on purpose: Parquet page offsets and Arrow block offsets
 * are 64-bit values read straight out of the file, and summing two of them overflows
 * into a negative number that would slip past the comparison.
 */
internal fun structureRangeOrNull(
    offset: Long,
    size: Long,
    label: String,
    fileSize: Int,
    tabName: String? = null,
): StructureRange? = structureRangeOrNull(offset, size, label, fileSize.toLong(), tabName)

/** [structureRangeOrNull] for a file of any size. */
internal fun structureRangeOrNull(
    offset: Long,
    size: Long,
    label: String,
    fileSize: Long,
    tabName: String? = null,
): StructureRange? {
    if (size <= 0L || offset < 0L || offset > fileSize - size) return null
    return StructureRange(offset = offset, size = size, label = label, tabName = tabName)
}

object WasmBinaryProviderSelector {
    fun select(bytes: CommonByteBuffer): BinaryProviderType {
        try {
            val byteArray = ByteArray(8)
            bytes.get(byteArray, 0, byteArray.size)
            bytes.position(0)
            if (byteArray[0] != 0x00.toByte() || byteArray[1] != 0x61.toByte() || byteArray[2] != 0x73.toByte() || byteArray[3] != 0x6d.toByte()) {
                return BinaryProviderType.Generic
            }
            when(byteArray[4].toInt().and(0xFF) to byteArray[5].toInt().and(0xFF) ) {
                0x01.toByte().toInt() to 0x00.toByte().toInt() -> return BinaryProviderType.Wasm
                0x0d.toByte().toInt() to 0x00.toByte().toInt() -> return BinaryProviderType.WasmComponent
                else -> return BinaryProviderType.Generic
            }

        } catch (e: Exception) {
            return BinaryProviderType.Generic
        }
    }
}

sealed class BinaryProviderType {
    object Wasm : BinaryProviderType()
    object WasmComponent : BinaryProviderType()
    object Generic : BinaryProviderType()
}

open class GenericBinaryProvider(private val sharedBytes: CommonByteBuffer) : BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()

    // A file of no known format has no structures to miss; the subclasses are formats.
    override fun parseCoverage(fileLength: Long): ParseCoverage =
        if (this::class == GenericBinaryProvider::class) ParseCoverage.WholeFile else prefixCoverage(fileLength)

    val nativeFormat: NativeBinaryFormat? by lazy {
        NativeBinaryFormatDetector.detect(bytes)
    }
}

/**
 * Provider for ZIP / JAR archives.
 *
 * Lazily parses the central directory once and caches the entry list so that
 * table-tab providers and enrichers can reuse it without re-parsing.
 */
class ZipBinaryProvider(
    private val sharedBytes: CommonByteBuffer,
    /**
     * The whole archive. Larger than [sharedBytes] for an archive past 2 GiB, whose central
     * directory sits at its end; entries are listed from this and extracted from it.
     */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()

    override val fileSize: Long get() = source.size

    /** All entries from the ZIP central directory, or empty on parse failure. */
    val zipEntries: List<ZipEntry> by lazy {
        try {
            ZipParser.parse(source)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Non-directory entries suitable for display in the entries table. */
    val displayEntries: List<ZipEntry> by lazy {
        zipEntries.filter { !it.isDirectory }
    }

    /**
     * One range per entry, spanning the local file header and the compressed bytes
     * that follow it, so the record shows up in the hex view as a single region.
     */
    override val structureRanges: List<StructureRange> by lazy {
        val total = source.size
        zipEntries.mapNotNull { entry ->
            structureRangeOrNull(
                offset = entry.localHeaderOffset,
                size = entry.dataOffset - entry.localHeaderOffset + entry.compressedSize,
                label = entry.name,
                fileSize = total,
                tabName = "Entries",
            )
        }
    }

    companion object {
        /** PK\x03\x04 local file header magic. */
        fun isZip(buffer: CommonByteBuffer): Boolean {
            if (buffer.size < 4) return false
            return buffer[0] == 0x50.toByte() &&
                buffer[1] == 0x4B.toByte() &&
                buffer[2] == 0x03.toByte() &&
                buffer[3] == 0x04.toByte()
        }
    }
}

/**
 * Provider for TAR archives (plain `.tar` and decompressed `.tar.gz` / `.tgz`).
 *
 * Lazily parses the tar header chain once and caches the entry list so that
 * table-tab providers and enrichers can reuse it without re-parsing.
 */
class TarBinaryProvider(
    private val sharedBytes: CommonByteBuffer,
    /** The whole archive; larger than [sharedBytes] past 2 GiB. Entries are listed and extracted from it. */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()

    override val fileSize: Long get() = source.size

    /** All entries from the TAR archive, or empty on parse failure. */
    val tarEntries: List<TarEntry> by lazy {
        try {
            TarParser.parse(source)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Non-directory entries suitable for display in the entries table. */
    val displayEntries: List<TarEntry> by lazy {
        tarEntries.filter { !it.isDirectory }
    }

    /**
     * One range per entry, spanning its header block and its data. An entry's own
     * header block always sits immediately before its data — GNU long-name entries
     * put their extra blocks before that header, not between it and the data — so
     * `dataOffset - 512` is the start of the record. Trailing block padding is left
     * out; it belongs to no entry and is zero-filled.
     */
    override val structureRanges: List<StructureRange> by lazy {
        val total = source.size
        tarEntries.mapNotNull { entry ->
            structureRangeOrNull(
                offset = entry.dataOffset - TAR_BLOCK_SIZE,
                size = TAR_BLOCK_SIZE + entry.size,
                label = entry.name,
                fileSize = total,
                tabName = "Entries",
            )
        }
    }

    companion object {
        /** Delegates to [TarParser.isTar]. */
        fun isTar(buffer: CommonByteBuffer): Boolean = TarParser.isTar(buffer)
    }
}

/** Size of a TAR header block; every entry's data starts one block after its header. */
private const val TAR_BLOCK_SIZE = 512L

sealed class NativeBinaryProvider(
    private val sharedBytes: CommonByteBuffer,
    val sourcePath: String? = null,
) : BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()
    abstract val nativeFormat: NativeBinaryFormat

    override val strings: List<BinaryStringRecord> by lazy {
        NativeStringScanner.scanAscii(bytes)
    }

    open val nativeFunctions: List<NativeFunctionRecord>? get() = null
    open val nativeSourceLocationProvider: NativeSourceLocationProvider? get() = null

    /**
     * GraalVM Native Image fingerprint for this binary, or `null` when it is not
     * (or cannot be confirmed to be) a native-image-produced executable. See
     * [NativeImageDetector]. Format-specific subclasses override this with the
     * signals available to them (strings, sections, symbols, exports).
     */
    open val nativeImageInfo: NativeImageInfo? get() = null

    /**
     * Diagnostics from the format's whole-file parser: why a header or table could not be
     * read, which the per-table lazies drop when they answer `null`. `null` for a format
     * without such a parser (archives); for a failed parse, the fatal diagnostic.
     *
     * It re-walks every table the parser knows, so it is lazy in each subclass and meant
     * for the binary inspections rather than for rendering a tab.
     */
    open val parseDiagnostics: List<NativeParserDiagnostic>? get() = null
}

/**
 * The whole file this native provider describes: for ELF, (universal) Mach-O and `ar`, the 64-bit source
 * it was parsed from (larger than [BinaryProvider.bytes] for a file past 2 GiB); for the other
 * formats, their bytes.
 */
val NativeBinaryProvider.wholeFile: LargeBytes
    get() = when (this) {
        is ElfBinaryProvider -> source
        is MachOBinaryProvider -> source
        is FatMachOBinaryProvider -> source
        is ArchiveBinaryProvider -> source
        else -> bytes.asLargeBytes()
    }

class ElfBinaryProvider(
    sharedBytes: CommonByteBuffer,
    override val nativeFormat: NativeBinaryFormat.Elf,
    sourcePath: String? = null,
    /**
     * The whole file. Larger than [sharedBytes] for a file past 2 GiB, whose head is all a
     * `CommonByteBuffer` holds; the ELF tables are parsed from this, so sections and segments
     * anywhere in the file are found.
     */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : NativeBinaryProvider(sharedBytes, sourcePath) {

    override val fileSize: Long get() = source.size

    val header: ElfHeader? by lazy { ElfParser.parseHeader(source) }

    override val parseDiagnostics: List<NativeParserDiagnostic> by lazy { ElfParser.parse(source).diagnostics }

    val sections: List<ElfSectionHeader>? by lazy {
        header?.let { ElfParser.parseSectionHeaders(source, it) }
    }

    val programHeaders: List<ElfProgramHeader>? by lazy {
        header?.let { ElfParser.parseProgramHeaders(source, it) }
    }

    val symbols: List<ElfSymbol>? by lazy {
        val h = header ?: return@lazy null
        val s = sections ?: return@lazy null
        ElfParser.parseSymbols(source, h, s)
    }

    val relocations: List<ElfRelocation>? by lazy {
        val h = header ?: return@lazy null
        val s = sections ?: return@lazy null
        val sym = symbols ?: return@lazy null
        ElfParser.parseRelocations(source, h, s, sym)
    }

    val dynamicEntries: List<ElfDynamicEntry>? by lazy {
        val h = header ?: return@lazy null
        val s = sections ?: return@lazy null
        ElfParser.parseDynamicEntries(source, h, s)
    }

    /**
     * [section]'s content in a buffer an `Int`-addressed decoder can read, with the section's
     * range rebased onto it: the file's own buffer when the section lies inside it, else a window
     * of the [source]. `null` for a section without content or one too large for a buffer.
     */
    fun sectionView(section: ElfSectionHeader): Pair<CommonByteBuffer, ElfSectionHeader>? {
        val range = section.contentRange ?: return null
        if (range.end <= bytes.size) return bytes to section
        if (range.length > Int.MAX_VALUE) return null
        // A host still fetching the file (see SparseLargeBytes) may not have a large section yet.
        val window = try {
            source.window(range.start, range.length.toInt())
        } catch (_: BytesNotLoadedException) {
            return null
        }
        return window to section.copy(contentRange = NativeByteRange(0, range.length.toInt()))
    }

    override val nativeFunctions: List<NativeFunctionRecord>? by lazy {
        val sym = symbols ?: return@lazy null
        val sec = sections ?: return@lazy null
        val ph = programHeaders ?: return@lazy null
        NativeFunctionDiscovery.fromElf(sym, sec, ph, machine = nativeFormat.machine)
    }

    override val nativeSourceLocationProvider: NativeSourceLocationProvider? by lazy {
        val sec = sections ?: return@lazy null
        if (sec.none { it.name == ".debug_line" } || sec.none { it.name == ".debug_info" }) return@lazy null
        val span = debugSectionSpan(sec) ?: return@lazy null
        if (span.last < bytes.size) {
            NativeDwarfSourceLocationProvider(bytes, ElfDwarfAccessor(sec))
        } else {
            // The debug sections of a file past 2 GiB: one window over them, since the DWARF
            // decoder is Int-addressed. Debug info larger than a window is not resolved.
            val length = span.last - span.first + 1
            if (length > Int.MAX_VALUE) return@lazy null
            // A host still fetching the file (see SparseLargeBytes) may not have them yet.
            val window = try {
                source.window(span.first, length.toInt())
            } catch (_: BytesNotLoadedException) {
                return@lazy null
            }
            NativeDwarfSourceLocationProvider(window, ElfDwarfAccessor(sec, base = span.first))
        }
    }

    override val nativeImageInfo: NativeImageInfo? by lazy {
        val sec = sections ?: return@lazy null
        val sym = symbols ?: return@lazy null
        val ph = programHeaders ?: return@lazy null
        NativeImageDetector.fromElf(strings, sec, sym, ph, bytes).takeIf { it !== NativeImageInfo.NONE }
    }

    override val sizeAnalysis: BinarySizeNode? by lazy {
        // Size nodes describe [bytes]; a file larger than them has no size tree rather than a wrong one.
        if (source.size > bytes.size) return@lazy null
        val secs = sections?.takeIf { it.isNotEmpty() } ?: return@lazy null
        val totalSize = bytes.size
        val children = secs.map { sec ->
            BinarySizeNode(
                name = sec.name.ifEmpty { "<unnamed>" },
                size = sec.size.toInt(),
                offset = sec.fileOffset.toInt(),
            )
        }
        BinarySizeNode(name = "ELF", size = totalSize, offset = 0, children = children)
    }

    /**
     * CPU arch profile from the aeabi `.ARM.attributes` section, or null if the section is absent,
     * the file is not EM_ARM, or the section is malformed. See [ArmAttributesParser].
     * Relevant values: 'M' = Microcontroller (Thumb-2 / Cortex-M), 'A' = Application, 'R' = Real-time.
     */
    val armProfile: Char? by lazy {
        if (nativeFormat.machine != 0x28) return@lazy null
        val sec = sections?.firstOrNull { it.name == ".ARM.attributes" } ?: return@lazy null
        val (buffer, view) = sectionView(sec) ?: return@lazy null
        ArmAttributesParser.parseCpuArchProfile(buffer, view)
    }

    /**
     * NT_GNU_BUILD_ID from the ELF note section, as a lowercase hex string,
     * or null when the section is absent or malformed.
     */
    val buildId: String? by lazy {
        val h = header ?: return@lazy null
        val s = sections ?: return@lazy null
        ElfParser.parseGnuBuildId(source, s, h)
    }


    override val structureRanges: List<StructureRange> by lazy {
        val secs = sections?.takeIf { it.isNotEmpty() } ?: return@lazy emptyList()
        secs.filter { it.size > 0uL }.map { sec ->
            StructureRange(
                offset = sec.fileOffset.toLong(),
                size = sec.size.toLong(),
                label = sec.name.ifEmpty { "<unnamed>" },
            )
        }
    }
}

class MachOBinaryProvider(
    sharedBytes: CommonByteBuffer,
    override val nativeFormat: NativeBinaryFormat.MachO,
    sourcePath: String? = null,
    /**
     * The whole file. Larger than [sharedBytes] for a file past 2 GiB, whose head is all a
     * `CommonByteBuffer` holds; the Mach-O tables are parsed from this, so segments, sections,
     * symbols and relocations anywhere in the file are found.
     */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : NativeBinaryProvider(sharedBytes, sourcePath) {

    override val fileSize: Long get() = source.size

    val header: MachOHeader? by lazy { MachOParser.parseHeader(source) }

    override val parseDiagnostics: List<NativeParserDiagnostic> by lazy { MachOParser.parse(source).diagnostics }

    val loadCommands: List<MachOLoadCommand>? by lazy {
        header?.let { MachOParser.parseLoadCommands(source, it) }
    }

    val segments: List<MachOSegment>? by lazy {
        val h = header ?: return@lazy null
        val c = loadCommands ?: return@lazy null
        MachOParser.parseSegments(source, h, c)
    }

    val sections: List<MachOSection>? by lazy { segments?.flatMap { it.sections } }

    val uuid: MachOUuid? by lazy {
        val c = loadCommands ?: return@lazy null
        MachOParser.parseUuid(source, c)
    }

    val symtab: MachOSymtabCommand? by lazy {
        val h = header ?: return@lazy null
        val c = loadCommands ?: return@lazy null
        MachOParser.parseSymtab(source, h, c)
    }

    val dysymtab: MachODysymtabCommand? by lazy {
        val h = header ?: return@lazy null
        val c = loadCommands ?: return@lazy null
        MachOParser.parseDysymtab(source, h, c)
    }

    val symbols: List<MachOSymbol>? by lazy {
        val h = header ?: return@lazy null
        val s = symtab ?: return@lazy emptyList()
        MachOParser.parseSymbols(source, h, s)
    }

    val dylibs: List<MachODylibCommand>? by lazy {
        val h = header ?: return@lazy null
        val c = loadCommands ?: return@lazy null
        MachOParser.parseDylibs(source, h, c)
    }

    val relocations: List<MachORelocation>? by lazy {
        val h = header ?: return@lazy null
        val sec = sections ?: return@lazy null
        MachOParser.parseRelocations(source, h, sec, symbols.orEmpty())
    }

    override val nativeFunctions: List<NativeFunctionRecord>? by lazy {
        val sym = symbols ?: return@lazy null
        val sec = sections ?: return@lazy null
        NativeFunctionDiscovery.fromMachO(sym, sec)
    }

    override val nativeSourceLocationProvider: NativeSourceLocationProvider? by lazy {
        val sec = sections ?: return@lazy null
        if (sec.none { it.name == "__debug_line" } || sec.none { it.name == "__debug_info" }) return@lazy null
        val span = machODebugSectionSpan(sec) ?: return@lazy null
        if (span.last < bytes.size) {
            NativeDwarfSourceLocationProvider(bytes, MachODwarfAccessor(sec))
        } else {
            // The debug sections of a file past 2 GiB: one window over them, since the DWARF
            // decoder is Int-addressed. Debug info larger than a window is not resolved.
            val length = span.last - span.first + 1
            if (length > Int.MAX_VALUE) return@lazy null
            // A host still fetching the file (see SparseLargeBytes) may not have them yet.
            val window = try {
                source.window(span.first, length.toInt())
            } catch (_: BytesNotLoadedException) {
                return@lazy null
            }
            NativeDwarfSourceLocationProvider(window, MachODwarfAccessor(sec, base = span.first))
        }
    }

    // Section-scoped string scan: the VM identity properties live in __DATA,__data (not near
    // the start of the file), so a full-file scan with maxStrings=5_000 silently misses them
    // on large binaries. Scanning only the sections that conventionally hold string data avoids
    // the cap entirely and keeps the scan bounded. String records carry Int offsets, so only
    // sections inside [bytes] are scanned; one past 2 GiB is skipped.
    override val strings: List<BinaryStringRecord> by lazy {
        val sec = sections ?: return@lazy NativeStringScanner.scanAscii(bytes)
        val stringDataRanges = sec.filter { it.name in STRING_DATA_SECTIONS }
            .mapNotNull { it.contentRange?.takeIf { range -> range.end <= bytes.size } }
        if (stringDataRanges.isEmpty()) return@lazy NativeStringScanner.scanAscii(bytes)
        NativeStringScanner.scanSections(
            bytes = bytes,
            sections = stringDataRanges.map { it.offset to it.size },
        )
    }

    override val nativeImageInfo: NativeImageInfo? by lazy {
        val sec = sections ?: return@lazy null
        val sym = symbols ?: return@lazy null
        NativeImageDetector.fromMachO(strings, sec, sym, bytes).takeIf { it !== NativeImageInfo.NONE }
    }

    override val sizeAnalysis: BinarySizeNode? by lazy {
        // Size nodes describe [bytes]; a file larger than them has no size tree rather than a wrong one.
        if (source.size > bytes.size) return@lazy null
        val segs = segments?.takeIf { it.isNotEmpty() } ?: return@lazy null
        val totalSize = bytes.size
        val children = segs.map { seg ->
            val sectionChildren = seg.sections.map { sec ->
                BinarySizeNode(
                    name = sec.name.ifBlank { "<unnamed>" },
                    size = sec.size.toInt(),
                    offset = sec.fileOffset.toInt(),
                )
            }
            BinarySizeNode(
                name = seg.name.ifBlank { "<unnamed>" },
                size = seg.fileSize.toInt(),
                offset = seg.fileOffset.toInt(),
                children = sectionChildren,
            )
        }
        BinarySizeNode(name = "Mach-O", size = totalSize, offset = 0, children = children)
    }

    override val structureRanges: List<StructureRange> by lazy {
        val segs = segments?.takeIf { it.isNotEmpty() } ?: return@lazy emptyList()
        segs.filter { it.fileSize > 0uL }.map { seg ->
            StructureRange(
                offset = seg.fileOffset.toLong(),
                size = seg.fileSize.toLong(),
                label = seg.name.ifBlank { "<unnamed>" },
            )
        }
    }

    companion object {
        // Mach-O section names (short name only, without segment prefix) that conventionally
        // hold string data. These are scanned for NativeImage identity strings instead of the
        // full file to avoid a fixed maxStrings cap silently truncating the scan on large binaries.
        private val STRING_DATA_SECTIONS = setOf("__cstring", "__data", "__const")
    }
}

class FatMachOBinaryProvider(
    sharedBytes: CommonByteBuffer,
    override val nativeFormat: NativeBinaryFormat.FatMachO,
    sourcePath: String? = null,
    /**
     * The whole file. Larger than [sharedBytes] for a universal binary past 2 GiB; the slice
     * table is checked against it, so a slice placed past 2 GiB by a `fat_arch_64` is listed.
     */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : NativeBinaryProvider(sharedBytes, sourcePath) {

    override val fileSize: Long get() = source.size

    val fatHeader: MachOFatHeader? by lazy { MachOParser.parseFatHeader(source) }

    override val parseDiagnostics: List<NativeParserDiagnostic> by lazy { MachOParser.parse(source).diagnostics }

    val architectures: List<MachOFatArch>? by lazy {
        fatHeader?.let { MachOParser.parseFatArchitectures(source, it) }
    }

    /**
     * [arch]'s slice as a buffer, read from the whole file, for opening it on its own; `null`
     * for a slice without a valid range, one larger than a buffer holds, or one a host that is
     * still fetching the file does not have.
     */
    fun sliceBytes(arch: MachOFatArch): CommonByteBuffer? {
        val range = arch.sliceRange ?: return null
        if (range.length > Int.MAX_VALUE) return null
        // A host still fetching the file (see SparseLargeBytes) may not have the slice.
        if (!source.isFullyLoaded(range.start, range.end)) return null
        return try {
            source.window(range.start, range.length.toInt())
        } catch (_: BytesNotLoadedException) {
            null
        }
    }

    /**
     * The Mach-O header at the start of [arch]'s slice. Only the header and its load commands are
     * read, so this works for a slice anywhere in the file and of any size.
     */
    fun sliceHeader(arch: MachOFatArch): MachOHeader? {
        val range = arch.sliceRange ?: return null
        val prefixLength = minOf(range.length, MACH_HEADER_64_BYTES).toInt()
        if (prefixLength < MACH_HEADER_SIZEOFCMDS_OFFSET + 4) return null
        val prefix = source.readBytes(range.start, prefixLength)
        // sizeofcmds (u32 at +20) says how much follows the header; a big-endian magic starts 0xFE.
        val bigEndian = (prefix[0].toInt() and 0xFF) == 0xFE
        var commandsSize = 0L
        for (i in 0 until 4) {
            val b = prefix[MACH_HEADER_SIZEOFCMDS_OFFSET + if (bigEndian) i else 3 - i].toLong() and 0xFF
            commandsSize = (commandsSize shl 8) or b
        }
        val needed = minOf(range.length, MACH_HEADER_64_BYTES + commandsSize)
        if (needed > Int.MAX_VALUE) return null
        return MachOParser.parseHeader(source.window(range.start, needed.toInt()))
    }

    override val sizeAnalysis: BinarySizeNode? by lazy {
        // Size nodes describe [bytes]; a file larger than them has no size tree rather than a wrong one.
        if (source.size > bytes.size) return@lazy null
        val archs = architectures?.takeIf { it.isNotEmpty() } ?: return@lazy null
        val totalSize = bytes.size
        val children = archs.map { arch ->
            BinarySizeNode(
                name = "Slice ${arch.index}",
                size = arch.size.toInt(),
                offset = arch.offset.toInt(),
            )
        }
        BinarySizeNode(name = "Universal", size = totalSize, offset = 0, children = children)
    }

    override val structureRanges: List<StructureRange> by lazy {
        val archs = architectures?.takeIf { it.isNotEmpty() } ?: return@lazy emptyList()
        archs.map { arch ->
            StructureRange(
                offset = arch.offset.toLong(),
                size = arch.size.toLong(),
                label = "Slice ${arch.index}",
            )
        }
    }

    private companion object {
        /** Size of `mach_header_64`, the larger header; a 32-bit one is 4 bytes shorter. */
        const val MACH_HEADER_64_BYTES = 32L

        /** Offset of `sizeofcmds` in both headers. */
        const val MACH_HEADER_SIZEOFCMDS_OFFSET = 20
    }
}

class PeBinaryProvider(
    sharedBytes: CommonByteBuffer,
    override val nativeFormat: NativeBinaryFormat.Pe,
    sourcePath: String? = null,
) : NativeBinaryProvider(sharedBytes, sourcePath), ClrAssemblySource {

    val dosHeader: PeDosHeader? by lazy { PeParser.parseDosHeader(bytes) }

    override val parseDiagnostics: List<NativeParserDiagnostic> by lazy { PeParser.parse(bytes).diagnostics }

    val coffHeader: PeCoffHeader? by lazy {
        dosHeader?.let { PeParser.parseCoffHeader(bytes, it) }
    }

    val optionalHeader: PeOptionalHeader? by lazy {
        val d = dosHeader ?: return@lazy null
        val c = coffHeader ?: return@lazy null
        PeParser.parseOptionalHeader(bytes, d, c)
    }

    val sections: List<PeSection>? by lazy {
        val d = dosHeader ?: return@lazy null
        val c = coffHeader ?: return@lazy null
        PeParser.parseSections(bytes, d, c)
    }

    val imports: List<PeImportLibrary>? by lazy {
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        PeParser.parseImports(bytes, o, s)
    }

    val exports: PeExportDirectory? by lazy {
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        PeParser.parseExports(bytes, o, s)
    }

    val baseRelocations: List<PeBaseRelocation>? by lazy {
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        PeParser.parseBaseRelocations(bytes, o, s)
    }

    val debugEntries: List<PeDebugEntry>? by lazy {
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        PeParser.parseDebugEntries(bytes, o, s)
    }

    val coffSymbols: List<PeCoffSymbol>? by lazy {
        val c = coffHeader ?: return@lazy null
        PeParser.parseCoffSymbols(bytes, c)
    }

    /** The PDB the image's CodeView record names, if any. */
    val pdbReference: PePdbReference? by lazy { PePdbReference.of(debugEntries.orEmpty()) }

    /** The Portable PDB embedded in the debug directory (`-debug:embedded`), inflated on first use. */
    val embeddedPortablePdb: ClrPortablePdb? by lazy {
        ClrEmbeddedPortablePdb.entry(debugEntries.orEmpty())?.let { ClrEmbeddedPortablePdb.decode(bytes, it)?.portablePdb }
    }

    private class Attachment(val symbols: PeDebugSymbols.File, val sourceLocations: Lazy<NativeSourceLocationProvider?>)

    @Volatile
    private var attachment: Attachment? = null

    /**
     * Uses [symbols] for this image when they match its CodeView record; hosts call this with a
     * `.pdb` found next to the image, before building the tabs. Returns why it was or was not accepted.
     */
    fun attachDebugSymbols(symbols: PdbSymbolsBinaryProvider, path: String?): PdbMatch {
        val match = pdbMatch(pdbReference, symbols)
        if (match != PdbMatch.Matches) {
            debugSymbolsRejection = PeDebugSymbolsRejection(path, match)
            return match
        }
        val windows = (symbols as? PdbBinaryProvider)?.parsedPdb
        attachment = Attachment(
            PeDebugSymbols.File(symbols, path),
            lazy {
                val o = optionalHeader ?: return@lazy null
                val s = sections ?: return@lazy null
                windows?.let { pdbNativeSourceLocations(it, o.imageBase, s) }
            },
        )
        return match
    }

    /** The last `.pdb` that was turned down, so debug tabs can say why. */
    @Volatile
    var debugSymbolsRejection: PeDebugSymbolsRejection? = null
        private set

    /** Records that the file at [path] could not be used at all (unreadable, too large, not a PDB). */
    fun rejectDebugSymbols(path: String?, reason: PdbMatch) {
        debugSymbolsRejection = PeDebugSymbolsRejection(path, reason)
    }

    /**
     * Whether [debugSymbols] is likely non-null, without inflating an embedded PDB: reads only the
     * debug directory, so tab discovery can ask. Optimistic for an embedded PDB that turns out to be
     * corrupt; use [debugSymbols] where the answer must be exact.
     */
    val hasDebugSymbols: Boolean
        get() = attachment != null || ClrEmbeddedPortablePdb.entry(debugEntries.orEmpty()) != null

    /** The debug symbols in use: an attached `.pdb` file, else an embedded Portable PDB. */
    val debugSymbols: PeDebugSymbols?
        get() = attachment?.symbols ?: embeddedPortablePdb?.let { PeDebugSymbols.Embedded(it) }

    /** Sequence points of managed methods, from an attached or embedded Portable PDB. */
    override val portablePdb: ClrPortablePdb?
        get() = when (val symbols = debugSymbols) {
            is PeDebugSymbols.File -> (symbols.symbols as? PortablePdbBinaryProvider)?.metadata?.portablePdb
            is PeDebugSymbols.Embedded -> symbols.pdb
            null -> null
        }

    /** Native code line info, from an attached Windows PDB. */
    override val nativeSourceLocationProvider: NativeSourceLocationProvider?
        get() = attachment?.sourceLocations?.value

    /** Managed (.NET) metadata; null for native images without a CLR runtime header. */
    override val clrMetadata: ClrMetadata? by lazy {
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        ClrMetadataParser.parse(bytes, o, s)
    }

    override val clrMachine: Int? get() = coffHeader?.machine

    /** Cheap check that does not decode metadata: true when the image declares a CLR runtime header. */
    val isManaged: Boolean by lazy { optionalHeader?.let(ClrMetadataParser::hasClrHeader) == true }

    /**
     * True for a managed image whose code all belongs to managed methods: either IL-only, or
     * ReadyToRun, whose native code is precompiled from that IL. Native disassembly of such an
     * image has no symbols to anchor on and sweeps metadata and IL as if they were code. Only
     * mixed-mode (C++/CLI) images, with hand-written or C++ native code, report false.
     *
     * Reads only the CLI header and the ReadyToRun signature, so it is cheap enough for tab discovery.
     */
    val hasOnlyManagedCode: Boolean by lazy {
        val o = optionalHeader ?: return@lazy false
        val s = sections ?: return@lazy false
        val header = ClrMetadataParser.parseCliHeader(bytes, o, s) ?: return@lazy false
        // ReadyToRun clears the IL-only flag, so it has to be recognized by its own header.
        !header.hasNativeEntryPoint && (header.isIlOnly || ClrMetadataParser.isReadyToRun(bytes, header, o, s))
    }

    override val nativeImageInfo: NativeImageInfo? by lazy {
        val sec = sections ?: return@lazy null
        NativeImageDetector.fromPe(strings, sec, exports, bytes).takeIf { it !== NativeImageInfo.NONE }
    }

    /**
     * Native code of a ReadyToRun image mapped back to the methods it was compiled from; null for
     * IL-only and native images. Decodes the ReadyToRun entry point tables on first use.
     */
    val readyToRunImage: ClrReadyToRunImage? by lazy {
        val metadata = clrMetadata?.takeIf { it.readyToRun } ?: return@lazy null
        val o = optionalHeader ?: return@lazy null
        val s = sections ?: return@lazy null
        val machine = coffHeader?.machine ?: return@lazy null
        ClrReadyToRunParser.parse(bytes, metadata, machine, o, s)
    }

    override val sizeAnalysis: BinarySizeNode? by lazy {
        val secs = sections?.takeIf { it.isNotEmpty() } ?: return@lazy null
        val metadata = clrMetadata
        val o = optionalHeader
        if (metadata != null && o != null) {
            return@lazy clrSizeAnalysis(bytes, secs, o, debugEntries.orEmpty(), metadata, readyToRunImage)
        }
        val children = secs.map { sec ->
            BinarySizeNode(
                name = sec.name.ifBlank { "<unnamed>" },
                size = sec.rawDataSize.toInt(),
                offset = sec.rawDataPointer.toInt(),
            )
        }
        BinarySizeNode(name = "PE", size = bytes.size, offset = 0, children = children)
    }

    /**
     * A PE file's tables all sit in its headers and sections, so when the last section, the
     * certificate table and the debug data end within the parsed bytes, what follows — an
     * installer's overlay, say — is a blob the tabs would not list anyway.
     */
    override fun parseCoverage(fileLength: Long): ParseCoverage {
        val secs = sections
        val header = coffHeader
        val end = if (secs == null || header == null) {
            null
        } else {
            val certificates = optionalHeader?.dataDirectories?.getOrNull(PE_CERTIFICATE_DIRECTORY_INDEX)
                // The certificate table's "RVA" is a file offset.
                ?.takeIf { it.rva != 0u && it.size != 0u }
                ?.let { it.rva.toLong() + it.size.toLong() } ?: 0L
            val debugData = debugEntries.orEmpty()
                .filter { it.pointerToRawData != 0u }
                .maxOfOrNull { it.pointerToRawData.toLong() + it.sizeOfData.toLong() } ?: 0L
            maxOf(peSectionsEnd(secs, withRelocations = false), certificates, debugData, coffSymbolTableEnd(header, bytes))
        }
        return coverageByStructuresEnd(fileLength, end, "PE sections and tables")
    }

    override val structureRanges: List<StructureRange> by lazy {
        val secs = sections?.takeIf { it.isNotEmpty() } ?: return@lazy emptyList()
        secs.filter { it.rawDataSize > 0u }.map { sec ->
            StructureRange(
                offset = sec.rawDataPointer.toLong(),
                size = sec.rawDataSize.toLong(),
                label = sec.name.ifBlank { "<unnamed>" },
            )
        }
    }
}

class CoffBinaryProvider(
    sharedBytes: CommonByteBuffer,
    override val nativeFormat: NativeBinaryFormat.Coff,
    sourcePath: String? = null,
) : NativeBinaryProvider(sharedBytes, sourcePath) {

    val coffHeader: PeCoffHeader? by lazy { PeParser.parseCoffObjectHeader(bytes) }

    override val parseDiagnostics: List<NativeParserDiagnostic> by lazy { PeParser.parse(bytes).diagnostics }

    val sections: List<PeSection>? by lazy {
        val h = coffHeader ?: return@lazy null
        PeParser.parseCoffObjectSections(bytes, h)
    }

    val coffSymbols: List<PeCoffSymbol>? by lazy {
        val h = coffHeader ?: return@lazy null
        PeParser.parseCoffSymbols(bytes, h)
    }

    override val nativeFunctions: List<NativeFunctionRecord>? by lazy {
        val syms = coffSymbols ?: return@lazy null
        val secs = sections ?: return@lazy null
        NativeFunctionDiscovery.fromCoff(syms, secs)
    }

    override val structureRanges: List<StructureRange> by lazy {
        val secs = sections?.takeIf { it.isNotEmpty() } ?: return@lazy emptyList()
        val total = bytes.size
        secs.mapNotNull { sec ->
            structureRangeOrNull(
                offset = sec.rawDataPointer.toLong(),
                size = sec.rawDataSize.toLong(),
                label = sec.name.ifBlank { "<unnamed>" },
                fileSize = total,
            )
        }
    }

    // An object file's tables are placed by its headers: section data, relocations, and the
    // symbol table followed by its string table.
    override fun parseCoverage(fileLength: Long): ParseCoverage {
        val header = coffHeader
        val secs = sections
        val end = if (header == null || secs == null) {
            null
        } else {
            maxOf(peSectionsEnd(secs, withRelocations = true), coffSymbolTableEnd(header, bytes))
        }
        return coverageByStructuresEnd(fileLength, end, "COFF sections and symbols")
    }
}

class ArchiveBinaryProvider(
    sharedBytes: CommonByteBuffer,
    sourcePath: String? = null,
    /**
     * The whole archive; larger than [bytes] for a static library past 2 GiB. Members are
     * listed, classified and extracted from it.
     */
    val source: LargeBytes = sharedBytes.asLargeBytes(),
) : NativeBinaryProvider(sharedBytes, sourcePath) {
    override val nativeFormat: NativeBinaryFormat get() = NativeBinaryFormat.Archive

    override val fileSize: Long get() = source.size

    override fun parseCoverage(fileLength: Long): ParseCoverage = prefixCoverage(fileLength, "archive members")

    /**
     * Lazily enumerated archive (Unix `ar` / Windows COFF import library).
     * Header-only walk — member bodies are never read here; [PeArchiveMember.contentRange]
     * records each member's byte range so a single member can be sliced on demand.
     */
    val archiveFile: PeArchiveFile? by lazy { PeParser.parseArchive(source) }

    /** All parsed members, including bookkeeping entries (see [PeArchiveMember.isBookkeeping]). */
    val members: List<PeArchiveMember> get() = archiveFile?.members.orEmpty()

    /**
     * The payload of [member], or `null` when it is too large for one buffer (past 2 GiB) or the
     * host has not fetched it ([isFullyLoaded]; VS Code then has its extension read it from disk).
     * A view where the source allows, so classifying or opening a member copies nothing.
     */
    fun memberBytes(member: PeArchiveMember): CommonByteBuffer? {
        val range = member.contentRange
        if (range.length > MAX_BINARY_WINDOW_BYTES || !source.containsRange(range.start, range.length)) return null
        if (!source.isFullyLoaded(range.start, range.end)) return null
        return source.window(range.start, range.length.toInt())
    }

    /** What [member] is, read from its leading bytes; see [classifyArchiveMember]. */
    fun classifyMember(member: PeArchiveMember): ArchiveMemberClassification {
        val range = member.contentRange
        if (range.length < 4 || !source.containsRange(range.start, range.length)) return ArchiveMemberClassification.UNKNOWN
        memberBytes(member)?.let { return classifyArchiveMember(it, NativeByteRange(0, it.size)) }
        // Too large to view whole, or not fetched: classified from its head, which is all the
        // ELF, Mach-O and PE headers need (COFF objects, checked against their size, may not be
        // recognized). A member over the buffer limit cannot be opened.
        val prefix = minOf(range.length, MAX_CLASSIFIED_PREFIX).toInt()
        val classification = classifyArchiveMember(source.window(range.start, prefix), NativeByteRange(0, prefix))
        return if (range.length > MAX_BINARY_WINDOW_BYTES) classification.copy(openable = false) else classification
    }

    /**
     * One range per member, spanning its `ar` header and its payload — the two are
     * adjacent, so each member reads as a single region in the hex view. Bookkeeping
     * members are kept: they occupy real bytes the user can see.
     */
    override val structureRanges: List<StructureRange> by lazy {
        val total = source.size
        members.mapNotNull { member ->
            structureRangeOrNull(
                offset = member.headerRange.start,
                size = member.headerRange.length + member.contentRange.length,
                label = member.name,
                fileSize = total,
                tabName = "Members",
            )
        }
    }
}

/** How much of a member [ArchiveBinaryProvider.classifyMember] reads when it cannot view all of it. */
private const val MAX_CLASSIFIED_PREFIX = 64L * 1024

/** Coarse classification of a static-library member, derived from its leading magic bytes. */
enum class ArchiveMemberKind {
    ELF,
    MACH_O,
    FAT_MACH_O,
    PE,
    COFF,
    ARCHIVE,
    SHORT_IMPORT,
    UNKNOWN,
}

data class ArchiveMemberClassification(
    val kind: ArchiveMemberKind,
    val displayName: String,
    /** Whether extracting this member yields a file Hexana can open in a binary view. */
    val openable: Boolean,
) {
    companion object {
        val UNKNOWN: ArchiveMemberClassification = ArchiveMemberClassification(ArchiveMemberKind.UNKNOWN, "unknown", openable = false)
    }
}

/**
 * Classifies a single archive member by its own format, reading only the member's leading
 * header fields. [archiveBytes] is the whole-archive buffer; [contentRange] is the member's
 * payload range within it. A zero-copy [CommonByteBuffer.slice] view is used so the COFF
 * detector (which validates section/symbol-table offsets against the buffer size) sees the
 * member's true length without materializing the member into the heap.
 */
fun classifyArchiveMember(
    archiveBytes: CommonByteBuffer,
    contentRange: org.jetbrains.hexana.parsing.common.NativeByteRange,
): ArchiveMemberClassification {
    val unknown = ArchiveMemberClassification(ArchiveMemberKind.UNKNOWN, "unknown", openable = false)
    if (contentRange.offset < 0 || contentRange.size < 4) return unknown
    if (contentRange.offset + contentRange.size > archiveBytes.size) return unknown

    val view = archiveBytes.slice(contentRange.offset, contentRange.size)

    // Windows short-import record: Sig1 = IMAGE_FILE_MACHINE_UNKNOWN (0x0000),
    // Sig2 = 0xFFFF (both little-endian u16). A real member, but it carries no
    // full object file to open.
    val b0 = view[0].toInt() and 0xFF
    val b1 = view[1].toInt() and 0xFF
    val b2 = view[2].toInt() and 0xFF
    val b3 = view[3].toInt() and 0xFF
    if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFF && b3 == 0xFF) {
        return ArchiveMemberClassification(ArchiveMemberKind.SHORT_IMPORT, "Short import", openable = false)
    }

    return when (val fmt = NativeBinaryFormatDetector.detect(view)) {
        is NativeBinaryFormat.Elf -> ArchiveMemberClassification(ArchiveMemberKind.ELF, fmt.displayName, openable = true)
        is NativeBinaryFormat.MachO -> ArchiveMemberClassification(ArchiveMemberKind.MACH_O, fmt.displayName, openable = true)
        is NativeBinaryFormat.FatMachO -> ArchiveMemberClassification(ArchiveMemberKind.FAT_MACH_O, fmt.displayName, openable = true)
        is NativeBinaryFormat.Pe -> ArchiveMemberClassification(ArchiveMemberKind.PE, fmt.displayName, openable = true)
        is NativeBinaryFormat.Coff -> ArchiveMemberClassification(ArchiveMemberKind.COFF, fmt.displayName, openable = true)
        NativeBinaryFormat.Archive -> ArchiveMemberClassification(ArchiveMemberKind.ARCHIVE, fmt.displayName, openable = true)
        null -> unknown
    }
}

/** Index of the certificate table among a PE image's data directories. */
private const val PE_CERTIFICATE_DIRECTORY_INDEX = 4

private const val COFF_RELOCATION_SIZE = 10L
private const val COFF_SYMBOL_SIZE = 18L

/** Where the last section's raw data (and, for object files, its relocations) ends. */
private fun peSectionsEnd(sections: List<PeSection>, withRelocations: Boolean): Long = sections.maxOfOrNull { sec ->
    val data = if (sec.rawDataSize != 0u) sec.rawDataPointer.toLong() + sec.rawDataSize.toLong() else 0L
    val relocations = if (withRelocations && sec.relocationCount > 0 && sec.relocationPointer != 0u) {
        sec.relocationPointer.toLong() + sec.relocationCount * COFF_RELOCATION_SIZE
    } else {
        0L
    }
    maxOf(data, relocations)
} ?: 0L

/**
 * Where the COFF symbol table and the string table after it end. The string table starts with its
 * own size (which counts those 4 bytes); when that field lies within [bytes] its contents are
 * counted too, else the table ends past the field, which is already past what [bytes] cover.
 */
private fun coffSymbolTableEnd(header: PeCoffHeader, bytes: CommonByteBuffer): Long {
    if (header.symbolTableOffset == 0u || header.symbolCount == 0u) return 0L
    val stringTable = header.symbolTableOffset.toLong() + header.symbolCount.toLong() * COFF_SYMBOL_SIZE
    if (stringTable + 4 > bytes.size) return stringTable + 4
    val at = stringTable.toInt()
    val declared = (0 until 4).fold(0L) { acc, i -> acc or ((bytes[at + i].toLong() and 0xFF) shl (8 * i)) }
    // A size below 4 is malformed; the field itself is still there.
    return stringTable + maxOf(declared, 4L)
}

/**
 * Resolves what magic bytes alone can identify. [fileSize] is the size of the whole file when
 * [sharedBytes] is only its head (a file too large to load); the model providers, whose
 * structure all sits in the head, use it to place tensors past the loaded bytes.
 */
fun nativeOrGenericBinaryProvider(
    sharedBytes: CommonByteBuffer,
    sourcePath: String? = null,
    fileSize: Long? = null,
    /**
     * The whole file when [sharedBytes] is only its head and the host can read all of it; the
     * formats migrated to 64-bit offsets (ELF, Mach-O, ZIP, tar) parse from it. Implies [fileSize].
     */
    source: LargeBytes? = null,
): BinaryProvider {
    val totalSize = source?.size ?: fileSize ?: sharedBytes.size.toLong()
    // Only computed when the formats checked before it did not match.
    val safetensorsHeader = lazy { SafetensorsBinaryProvider.headerBytes(sharedBytes, source) }
    return when {
        ZipBinaryProvider.isZip(sharedBytes) -> ZipBinaryProvider(sharedBytes, source ?: sharedBytes.asLargeBytes())
        TarBinaryProvider.isTar(sharedBytes) -> TarBinaryProvider(sharedBytes, source ?: sharedBytes.asLargeBytes())
        ClassFileBinaryProvider.isClassFile(sharedBytes) -> ClassFileBinaryProvider(sharedBytes.duplicate().position(0))
        DexBinaryProvider.isDexFile(sharedBytes) -> DexBinaryProvider(sharedBytes.duplicate().position(0))
        ArscBinaryProvider.isArscFile(sharedBytes) -> ArscBinaryProvider(sharedBytes.duplicate().position(0))
        ClrResourcesBinaryProvider.isResourcesFile(sharedBytes) -> ClrResourcesBinaryProvider(sharedBytes.duplicate().position(0))
        GgufBinaryProvider.isGgufFile(sharedBytes) -> GgufBinaryProvider(sharedBytes.duplicate().position(0), totalSize)
        safetensorsHeader.value != null ->
            SafetensorsBinaryProvider(sharedBytes.duplicate().position(0), totalSize, safetensorsHeader.value!!)
        PdbBinaryProvider.isPdbFile(sharedBytes) -> PdbBinaryProvider(sharedBytes.duplicate().position(0), source ?: sharedBytes.asLargeBytes())
        PortablePdbBinaryProvider.isPortablePdbFile(sharedBytes) -> PortablePdbBinaryProvider(sharedBytes.duplicate().position(0))
        PcapBinaryProvider.isPcapFile(sharedBytes) ->
            PcapBinaryProvider(sharedBytes.duplicate().position(0), sourcePath)
        ProtobufBinaryProvider.isFileDescriptorSet(sharedBytes) -> ProtobufBinaryProvider(sharedBytes.duplicate().position(0))
        else -> {
            when (val fmt = NativeBinaryFormatDetector.detect(sharedBytes)) {
                is NativeBinaryFormat.Elf -> ElfBinaryProvider(sharedBytes, fmt, sourcePath, source ?: sharedBytes.asLargeBytes())
                is NativeBinaryFormat.MachO -> MachOBinaryProvider(sharedBytes, fmt, sourcePath, source ?: sharedBytes.asLargeBytes())
                is NativeBinaryFormat.FatMachO -> FatMachOBinaryProvider(sharedBytes, fmt, sourcePath, source ?: sharedBytes.asLargeBytes())
                is NativeBinaryFormat.Pe -> PeBinaryProvider(sharedBytes, fmt, sourcePath)
                is NativeBinaryFormat.Coff -> CoffBinaryProvider(sharedBytes, fmt, sourcePath)
                NativeBinaryFormat.Archive -> ArchiveBinaryProvider(sharedBytes, sourcePath, source ?: sharedBytes.asLargeBytes())
                null -> GenericBinaryProvider(sharedBytes)
            }
        }
    }
}

open class WasmComponentBinaryProvider(private val sharedBytes: CommonByteBuffer): BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()

    // Sections run back to back up to the end of the file, so any cut can hide more of them.
    override fun parseCoverage(fileLength: Long): ParseCoverage = prefixCoverage(fileLength, "Wasm sections")

    private val parseResult = WasmParser().parse(bytes)

    val wasmModule = when (parseResult) {
        is WasmParseSuccess -> parseResult.wasmModule as? WasmComponent
        else -> null
    }

    private val sectionScanFailures: List<SectionScanFailure> = when (parseResult) {
        is WasmParseSuccess -> parseResult.sectionScanFailures
        else -> emptyList()
    }

    /**
     * True when a section, or the header of one, runs past the end of the file. The parser drops such a section, so
     * the lists of this component can be shorter than those of the whole file without any read failing.
     */
    val hasTruncatedSections: Boolean
        get() = sectionScanFailures.any { it.kind == SectionScanFailureKind.TRUNCATED }

    fun canProvideWasmModule() = wasmModule != null
    open val sourceLocationProvider: HexanaSourceLocationProvider = HexanaSourceLocationProvider.EMPTY

    val imports: List<WasmComponentImport> by lazy {
        val importSections = wasmModule?.importSection ?: return@lazy emptyList()
        importSections.flatMap {
            with(it) {
                bytes.scan()
            }
        }
    }

    val exports: List<WasmComponentExport> by lazy {
        val exportSections = wasmModule?.exportSection ?: return@lazy emptyList()
        exportSections.flatMap {
            with(it) {
                bytes.scan()
            }
        }
    }
    val modules: List<WasmComponentCoreModule> by lazy {
        val moduleSections = wasmModule?.moduleSection ?: return@lazy emptyList()
        moduleSections.map {
            with(it) {
                bytes.scan()
            }
        }
    }

    override val sizeAnalysis: SizeNode.Module? by lazy {
        wasmModule?.let { SizeAnalysisBuilder(bytes, it).buildTree() }
    }

    override val structureRanges: List<StructureRange> by lazy {
        val module = wasmModule ?: return@lazy emptyList()
        module.sections.map { section ->
            StructureRange(
                offset = section.sectionOffset.toLong(),
                size = section.sectionSize.toLong(),
                label = section.name,
            )
        }
    }

    val instances: List<InstanceExpression> by lazy {
        val instanceSections = wasmModule?.instanceSection ?: return@lazy emptyList()
        instanceSections.flatMap {
            with(it) {
                bytes.parseInstances()
            }
        }
    }

    val coreInstances: List<InstanceCoreExpression> by lazy {
        val coreInstanceSections = wasmModule?.coreInstanceSection ?: return@lazy emptyList()
        coreInstanceSections.flatMap {
            with(it) {
                bytes.parseCoreInstances()
            }
        }
    }

    /**
     * Parse problems found in this component, including entries whose decoded
     * prefix is retained and a nested component whose header is not identified.
     * Capped to keep malformed inputs from producing an unbounded diagnostic list.
     */
    val parseProblems: List<ParseProblem> by lazy {
        val module = wasmModule ?: return@lazy emptyList()
        val problems = mutableListOf<ParseProblem>()
        var nextFailure = 0

        fun addFailuresThrough(offset: Int) {
            while (nextFailure < sectionScanFailures.size &&
                sectionScanFailures[nextFailure].byteOffset <= offset &&
                problems.size < MAX_PARSE_PROBLEMS
            ) {
                problems.add(sectionScanFailures[nextFailure++].toParseProblem())
            }
        }

        for (section in module.sections) {
            addFailuresThrough(section.sectionOffset)
            if (problems.size >= MAX_PARSE_PROBLEMS) break
            when (section) {
                is WasmCoreInstanceSection -> {
                    val entries = with(section) { bytes.parseCoreInstanceProblems(MAX_PARSE_PROBLEMS - problems.size) }
                    for (entry in entries) {
                        entry.toComponentParseProblem()?.let(problems::add)
                        if (problems.size >= MAX_PARSE_PROBLEMS) break
                    }
                }
                is WasmInstanceSection -> with(section) { bytes.parseInstancesPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "instance entry")) }
                is WasmComponentTypesSection -> with(section) { bytes.scanTypesPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "type entry")) }
                is WasmComponentCoreTypeSection -> with(section) { bytes.scanTypesPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "core type entry")) }
                is WasmAliasSection -> with(section) { bytes.scanAliasesPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "alias entry")) }
                is WasmComponentImportSection -> with(section) { bytes.scanPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "import entry")) }
                is WasmComponentExportSection -> with(section) { bytes.scanPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "export entry")) }
                is WasmCanonSection -> with(section) { bytes.scanCanonsPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "canon entry")) }
                is WasmComponentStartSection -> with(section) { bytes.parseStartPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "start function")) }
                is WasmValueSection -> with(section) { bytes.scanValuesPartial().second }
                    ?.let { problems.add(section.parseProblemAt(it, "value entry")) }
                is WasmComponentSection -> {
                    if (!sharedBytes.containsRange(section.contentOffset, section.contentSize)) continue
                    val nested = try {
                        with(section) { bytes.parseNestedComponent() }
                    } catch (_: Exception) {
                        null
                    }
                    if (nested == null) problems.add(section.parseProblemAt(section.contentOffset, "nested component"))
                }
            }
            if (problems.size >= MAX_PARSE_PROBLEMS) break
        }
        while (nextFailure < sectionScanFailures.size && problems.size < MAX_PARSE_PROBLEMS) {
            problems.add(sectionScanFailures[nextFailure++].toParseProblem())
        }
        problems.sortedBy { it.byteOffset }
    }

    /**
     * Every nested component that parses, in definition order. Enumerated from the raw section
     * list, not `componentSection`: the parser keeps only the LAST component section there, and a
     * composed component (e.g. composed.wasm) keeps its code in several.
     *
     * Each entry records its index in the component index space, which edges and exports refer
     * to (`instantiate component N`). That space also counts component imports and component
     * aliases, in section order, and definitions that fail to parse, so it can differ from the
     * list position.
     *
     * When an import or alias before a component cannot be read, its index is only a lower bound:
     * the unreadable part can hide more components. Views use `nestedComponentNodes` in
     * `plugins-shared`, which shows no number then; its rule must change together with this count.
     *
     * The payloads are views over [bytes], not copies: for a memory-mapped file, copying every
     * nested component would put another file's worth of bytes on the heap.
     */
    val nestedComponents: List<NestedComponentData> by lazy {
        val module = wasmModule ?: return@lazy emptyList()
        val buf = bytes
        var componentIndex = 0
        buildList {
            for (section in module.sections) {
                when (section) {
                    is WasmComponentImportSection -> componentIndex +=
                        with(section) { buf.scanPartial().first }.count { it.externDescription is ComponentExternComponent }
                    is WasmAliasSection -> componentIndex +=
                        with(section) { buf.scanAliasesPartial().first }
                            .count { it is ComponentAlias && it.componentSort is ComponentSort.Component }
                    is WasmComponentSection -> nestedComponentData(buf, section, componentIndex++)?.let(::add)
                    else -> {}
                }
            }
        }
    }

    private fun nestedComponentData(buf: CommonByteBuffer, section: WasmComponentSection, componentIndex: Int): NestedComponentData? {
        if (section.contentSize <= 0 || !buf.containsRange(section.contentOffset, section.contentSize)) return null
        val view = buf.slice(section.contentOffset, section.contentSize)
        // Parse through a duplicate so the kept view's cursor is untouched.
        val component = (WasmParser().parse(view.duplicate().position(0)) as? WasmParseSuccess)
            ?.wasmModule as? WasmComponent ?: return null
        return NestedComponentData(component, view, section, componentIndex)
    }

    val types: List<ComponentDefType> by lazy {
        wasmModule ?: return@lazy emptyList()
        buildComponentTypeIndex(wasmModule.sections, bytes)
    }

    fun nestedComponentExports(componentIndex: Int): List<WasmComponentExport> {
        val data = nestedComponents.getOrNull(componentIndex) ?: return emptyList()
        return data.component.exportSection.flatMap {
            with(it) {
                data.buffer.scan()
            }
        }
    }

    fun nestedComponentTypes(componentIndex: Int): List<ComponentDefType> {
        val data = nestedComponents.getOrNull(componentIndex) ?: return emptyList()
        return buildComponentTypeIndex(data.component.sections, data.buffer)
    }

    private companion object {
        const val MAX_PARSE_PROBLEMS = 1000
    }
}

/**
 * A parsed nested component, a view of its own bytes, the section of the outer component it
 * came from, and its index in the outer component's component index space.
 *
 * [componentIndex] is only a lower bound when an import or alias before the component cannot be
 * read. For display use `nestedComponentNodes` in `plugins-shared`, which must change together with
 * the count in [WasmComponentBinaryProvider.nestedComponents].
 */
class NestedComponentData(
    val component: WasmComponent,
    private val view: CommonByteBuffer,
    val section: WasmComponentSection,
    val componentIndex: Int,
) {
    /** A fresh cursor over the component's bytes per call; callers position it themselves. */
    val buffer: CommonByteBuffer get() = view.duplicate()
}

fun buildComponentTypeIndex(sections: List<WasmSection>, buffer: CommonByteBuffer): List<ComponentDefType> {
    return buildComponentTypeIndex(
        sections,
        { section -> with(section) { buffer.scanTypes() } },
        { section -> with(section) { buffer.scanAliases() } },
        { section -> with(section) { buffer.scan() } },
    )
}

fun buildComponentTypeIndexPartial(sections: List<WasmSection>, buffer: CommonByteBuffer): List<ComponentDefType> {
    return buildComponentTypeIndex(
        sections,
        { section -> with(section) { buffer.scanTypesPartial().first } },
        { section -> with(section) { buffer.scanAliasesPartial().first } },
        { section -> with(section) { buffer.scanPartial().first } },
    )
}

private fun buildComponentTypeIndex(
    sections: List<WasmSection>,
    scanTypes: (WasmComponentTypesSection) -> List<ComponentDefType>,
    scanAliases: (WasmAliasSection) -> List<ComponentAliasDef>,
    scanImports: (WasmComponentImportSection) -> List<WasmComponentImport>,
): List<ComponentDefType> {
    val types = mutableListOf<ComponentDefType>()
    for (section in sections) {
        when (section) {
            is WasmComponentTypesSection -> {
                val sectionTypes = scanTypes(section)
                types.addAll(sectionTypes)
            }
            is WasmAliasSection -> {
                val aliases = scanAliases(section)
                for (alias in aliases) {
                    if (alias is ComponentAlias && alias.componentSort is ComponentSort.Type) {
                        types.add(ComponentAliasedType(alias))
                    }
                }
            }
            is WasmComponentImportSection -> {
                val imports = scanImports(section)
                for (import in imports) {
                    if (import.externDescription is ComponentExternTypeBound) {
                        types.add(ComponentImportedType(import))
                    }
                }
            }
            else -> { /* other sections don't contribute to the type index space */ }
        }
    }
    return types
}

private fun WasmSection.parseProblemAt(offset: Int, entryName: String) = ParseProblem(
    kind = ParseProblemKind.SECTION_ENTRY_CORRUPT,
    sectionId = when (this) {
        is WasmComponentCoreTypeSection -> WasmComponentCoreTypeSection.SECTION_ID.toInt()
        is WasmComponentTypesSection -> WasmComponentTypesSection.SECTION_ID.toInt()
        is WasmInstanceSection -> WasmInstanceSection.SECTION_ID.toInt()
        is WasmAliasSection -> WasmAliasSection.SECTION_ID.toInt()
        is WasmComponentImportSection -> WasmComponentImportSection.SECTION_ID.toInt()
        is WasmComponentExportSection -> WasmComponentExportSection.SECTION_ID.toInt()
        is WasmComponentSection -> WasmComponentSection.SECTION_ID.toInt()
        is WasmCanonSection -> WasmCanonSection.SECTION_ID.toInt()
        is WasmComponentStartSection -> WasmComponentStartSection.SECTION_ID.toInt()
        is WasmValueSection -> WasmValueSection.SECTION_ID.toInt()
        else -> 0
    },
    sectionName = name,
    funcIdx = null,
    typeIdx = null,
    byteOffset = offset,
    byteSize = (sectionOffset + sectionSize - offset).coerceAtLeast(1),
    message = "$entryName could not be decoded at offset $offset",
)

private fun InstanceCoreExpression.toComponentParseProblem(): ParseProblem? = when (this) {
    is UnknownInstanceCoreExpression -> ParseProblem(
        kind = ParseProblemKind.UNKNOWN_CORE_INSTANCE_TAG,
        sectionId = WasmCoreInstanceSection.SECTION_ID.toInt(),
        sectionName = "Instance",
        funcIdx = null,
        typeIdx = null,
        byteOffset = offset,
        byteSize = 1,
        message = "unknown core-instance tag 0x${tag.toHexString()}",
    )
    is CorruptInstanceCoreExpression -> ParseProblem(
        kind = ParseProblemKind.CORE_INSTANCE_ENTRY_CORRUPT,
        sectionId = WasmCoreInstanceSection.SECTION_ID.toInt(),
        sectionName = "Instance",
        funcIdx = null,
        typeIdx = null,
        byteOffset = offset,
        byteSize = size,
        message = message,
    )
    else -> null
}

private fun SectionScanFailure.toParseProblem() = ParseProblem(
    kind = toParseProblemKind(),
    sectionId = 0,
    sectionName = when (kind) {
        SectionScanFailureKind.TRUNCATED -> "Section header"
        SectionScanFailureKind.RESOLVER_FAILURE -> "Custom section"
    },
    funcIdx = null,
    typeIdx = null,
    byteOffset = byteOffset,
    byteSize = 1,
    message = message,
)

private fun SectionScanFailure.toParseProblemKind() = when (kind) {
    SectionScanFailureKind.TRUNCATED -> ParseProblemKind.SECTION_TRUNCATED
    SectionScanFailureKind.RESOLVER_FAILURE -> ParseProblemKind.SECTION_RESOLVE_FAILURE
}

open class WasmBinaryProvider(private val sharedBytes: CommonByteBuffer) : BinaryProvider {
    override val bytes: CommonByteBuffer get() = sharedBytes.duplicate()

    // Sections run back to back up to the end of the file, so any cut can hide more of them.
    override fun parseCoverage(fileLength: Long): ParseCoverage = prefixCoverage(fileLength, "Wasm sections")

    private val parseResult = WasmParser().parse(bytes)

    val parsedModule = when (parseResult) {
        is WasmParseSuccess -> parseResult.wasmModule
        else -> null
    }

    /** Section-header / custom-section-name failures recorded during parse; cheap (no lazy forcing). */
    val hasSectionScanFailures: Boolean
        get() = sectionScanFailures.isNotEmpty()

    private val sectionScanFailures: List<SectionScanFailure> = when (parseResult) {
        is WasmParseSuccess -> parseResult.sectionScanFailures
        else -> emptyList()
    }

    val wasmModule = parsedModule as? WasmModule

    fun canProvideWasmModule() = wasmModule != null

    /**
     * Payload of the `sourceMappingURL` custom section — a single string
     * holding the source map's URL or path (Kotlin/Wasm and Emscripten emit
     * it) — or null when the section is absent or unreadable.
     */
    val sourceMappingUrl: String? by lazy {
        val section = wasmModule?.customSectionByName("sourceMappingURL") ?: return@lazy null
        runCatching {
            val buf = bytes
            buf.position(section.contentOffset)
            buf.consumeString()
        }.getOrNull()
    }

    // Cached (not a fresh instance per access): the provider builds its merged
    // line-row table lazily on first query, and per-access construction would
    // rebuild it for every lookup. Queries take module-absolute offsets; wasm
    // DWARF addresses are code-section-content-relative, hence the base.
    open val sourceLocationProvider: HexanaSourceLocationProvider by lazy {
        wasmModule?.let {
            DwarfSourceLocationProvider(
                bytes,
                WasmDwarfAccessor(it),
                addressBase = it.codeSection?.contentOffset?.toLong() ?: 0L,
            )
        } ?: HexanaSourceLocationProvider.EMPTY
    }

    val imports: List<WasmImportRecord> by lazy {
        val importSection = wasmModule?.importSection ?: return@lazy emptyList()
        try {
            with (importSection) {
                bytes.getImportRecords()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    val exports: List<WasmExportRecordEntry> by lazy {
        val exportsSection = wasmModule?.exportSection ?: return@lazy emptyList()
        try {
            with (exportsSection) {
                bytes.scan()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    val data: List<WasmDataRecord> by lazy {
        val dataSection = wasmModule?.dataSection ?: return@lazy emptyList()
        try {
            with (dataSection) {
                bytes.scan()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * The .NET assembly inside a Blazor WebAssembly (Webcil) wrapper module, or null for any other
     * module. Detection reads only the import list and the data segment headers; metadata is decoded
     * when [WebcilAssembly.clrMetadata] is first read.
     */
    val webcil: WebcilAssembly? by lazy {
        try {
            WebcilAssembly.locate(bytes, imports) { data }
        } catch (_: Exception) {
            null
        }
    }

    private val parsedNameSection: WasmNameSection? by lazy {
        if (wasmModule == null) return@lazy null
        with (wasmModule) {
            val customSection = getCustomSectionByName("name") ?: return@lazy null
            with (customSection) {
                bytes.parseAsNameSection()
            }
        }
    }

    @Volatile
    private var symbolMapOverlay: WasmNameSection? = null

    /**
     * The module's `name` section, with function names from an attached symbol map
     * ([attachSymbolMap]) filling the indices it does not name. Everything that names functions —
     * tables, WAT, structure view, scripts, MCP — reads this, so an attached map reaches all of them.
     */
    val nameSection: WasmNameSection? get() = symbolMapOverlay ?: parsedNameSection

    /** Where the attached symbol map came from, for the UI to say so; null when none is attached. */
    @Volatile
    var symbolMapPath: String? = null
        private set

    /** Imported plus defined functions: the size of the function index space. */
    val functionIndexSpaceSize: Int by lazy {
        val importedFunctions = imports.count { it.type is WasmTypeIndexExternalType }
        val section = wasmModule?.functionSection ?: return@lazy importedFunctions
        importedFunctions + (readUleb32(bytes, section.contentOffset) ?: 0)
    }

    /**
     * Uses the `funcIndex:name` entries of [map] (Emscripten / Binaryen `--emit-symbol-map`, e.g.
     * .NET's `dotnet.native.js.symbols`) as function names. Hosts call this with a map found next to
     * the module, before building the tabs. Rejected — returns false and changes nothing — when the
     * map cannot belong to this module: its last index is not the module's last function (Emscripten
     * names every function, so a map of another build of the same code almost always differs in
     * count), or its import entries disagree with the import section's field names.
     */
    fun attachSymbolMap(map: WasmSymbolMap, path: String?): Boolean {
        if (map.byIndex.isEmpty() || wasmModule == null) return false
        if (map.byIndex.keys.any { it < 0 } || map.byIndex.keys.max() != functionIndexSpaceSize - 1) return false
        val importNames = imports.filter { it.type is WasmTypeIndexExternalType }.map { it.name }
        val checked = importNames.indices.mapNotNull { index -> map.byIndex[index]?.let { it == importNames[index] } }
        // Emscripten names an import after its field; most of them must agree.
        if (checked.isNotEmpty() && checked.count { it } * 2 < checked.size) return false
        val parsed = parsedNameSection
        val own = parsed?.functionSubsection?.namemap.orEmpty()
        val merged = map.byIndex.filterKeys { it !in own } + own
        symbolMapOverlay = WasmNameSection(
            moduleSubsection = parsed?.moduleSubsection,
            functionSubsection = WasmFunctionsNameSection(merged),
            localsSection = parsed?.localsSection,
            labelsSection = parsed?.labelsSection,
            typesSection = parsed?.typesSection,
            tablesNameSection = parsed?.tablesNameSection,
            memoriesNameSection = parsed?.memoriesNameSection,
            globalsNameSection = parsed?.globalsNameSection,
            elemsNameSection = parsed?.elemsNameSection,
            dataSegmentsNameSection = parsed?.dataSegmentsNameSection,
            fieldsNameSection = parsed?.fieldsNameSection,
            tagsNameSection = parsed?.tagsNameSection,
        )
        symbolMapPath = path
        return true
    }

    /**
     * Whether this module was produced by GraalVM Web Image (Java→WASM), detected via the
     * `interop`/`jsbody`/`compat` import-module fingerprint. See [GraalWebImageDetector].
     */
    val graalWebImageInfo: GraalWebImageInfo by lazy {
        val module = wasmModule ?: return@lazy GraalWebImageInfo.NOT_WEB_IMAGE
        try {
            GraalWebImageDetector.detect(module, bytes)
        } catch (_: Exception) {
            GraalWebImageInfo.NOT_WEB_IMAGE
        }
    }

    /**
     * Best-effort Java symbol for a global function index (imports first, then defined functions),
     * available only when this is a Web Image module that retained function names. Returns `null`
     * for non-Web-Image modules, stripped names, or names that are not compiled Java methods.
     */
    fun graalSymbolFor(functionIndex: Int): GraalJavaSymbol? {
        if (!graalWebImageInfo.canResolveSymbols) return null
        val mangled = nameSection?.functionSubsection?.namemap?.get(functionIndex) ?: return null
        return GraalSymbolDemangler.demangle(mangled)
    }

    /**
     * Whether this module was produced by the Kotlin/Wasm (`wasmJs`) backend, detected via the
     * `js_code` import-module fingerprint. See [KotlinWasmDetector].
     */
    val kotlinWasmInfo: KotlinWasmInfo by lazy {
        val module = wasmModule ?: return@lazy KotlinWasmInfo.NOT_KOTLIN_WASM
        try {
            KotlinWasmDetector.detect(module, bytes)
        } catch (_: Exception) {
            KotlinWasmInfo.NOT_KOTLIN_WASM
        }
    }

    /**
     * Structured Kotlin symbol for a global function index (imports first, then defined functions),
     * available only when this is a Kotlin/Wasm module that retained function names. Returns `null`
     * for non-Kotlin/Wasm modules, stripped names, or names that are not Kotlin declarations.
     */
    fun kotlinSymbolFor(functionIndex: Int): KotlinWasmSymbol? {
        if (!kotlinWasmInfo.canResolveSymbols) return null
        val name = nameSection?.functionSubsection?.namemap?.get(functionIndex) ?: return null
        return KotlinWasmNameParser.parse(name)
    }

    val codeRecords: List<WasmCodeRecord> by lazy {
        val functionSection = wasmModule?.codeSection ?: return@lazy emptyList()
        with (functionSection) {
            bytes.scan()
        }
    }

    /** Lightweight offset index — only byte positions, no opcode parsing. */
    val codeOffsets: List<CodeEntryOffset> by lazy {
        val codeSection = wasmModule?.codeSection ?: return@lazy emptyList()
        with(codeSection) { bytes.scanOffsets() }
    }

    /** Parse a single code record by its index in the code section (0-based). */
    fun parseCodeRecord(codeIndex: Int): WasmCodeRecord? {
        val offset = codeOffsets.getOrNull(codeIndex) ?: return null
        return bytes.parseCodeEntry(offset.offset)
    }

    val functions: List<WasmTypeRecord> by lazy {
        wasmModule ?: return@lazy emptyList()
        val functionSection = wasmModule.functionSection ?: return@lazy emptyList()
        val typesSection = wasmModule.typesSection ?: return@lazy emptyList()

        try {
            val funs = with(functionSection) {
                 bytes.parseFunctions()
            }

            val types = with(typesSection) {
                bytes.parseTypes()
            }

            // TODO: Investigate when this can be a case and how this is better to be approached
            funs.mapNotNull { types.getOrNull(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override val sizeAnalysis: SizeNode.Module? by lazy {
        try {
            parsedModule?.let { SizeAnalysisBuilder(bytes, it).buildTree() }
        } catch (_: Exception) {
            null
        }
    }

    override val structureRanges: List<StructureRange> by lazy {
        val module = parsedModule ?: return@lazy emptyList()
        module.sections.map { section ->
            StructureRange(
                offset = section.sectionOffset.toLong(),
                size = section.sectionSize.toLong(),
                label = section.name,
                tabName = wasmSectionTabName(section.name),
            )
        }
    }

    val sizeAnalysisBuilder: SizeAnalysisBuilder? by lazy {
        parsedModule?.let { SizeAnalysisBuilder(bytes, it) }
    }

    val callGraphResult: CallGraphResult? by lazy {
        try {
            wasmModule?.let { CallGraphBuilder(bytes, it).build() }
        } catch (_: Exception) {
            null
        }
    }

    val callGraphDominators: DominatorResult? by lazy {
        try {
            callGraphResult?.let { DominatorTree.compute(it.graph) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Statically known `call_indirect` candidates grouped by canonical
     * signature. Lazy and cheap (one pass over type/import/function/element
     * sections, no code decoding) but still built off the EDT by UI callers.
     */
    val dispatchCandidates: DispatchCandidates? by lazy {
        try {
            wasmModule?.let { DispatchCandidatesBuilder(bytes, it).build() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reverse index of the WasmGC type hierarchy: supertype/subtype edges,
     * field-ref edges, and per-function references. Null for non-GC modules
     * and on parse error. Built lazily off the EDT; the code pass walks the
     * whole code section so callers must not invoke this on the EDT.
     */
    val typeGraphIndex: TypeGraphIndex? by lazy {
        try {
            wasmModule?.let { TypeGraphIndexBuilder(bytes, it).build() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Flattened list of type records in type-index order (rec-group entries
     * expanded). Index i corresponds to typeGraphIndex type index i.
     */
    val leafTypeRecords: List<WasmTypeRecord> by lazy {
        val section = wasmModule?.typesSection ?: return@lazy emptyList()
        val records = try { with(section) { bytes.parseTypes() } } catch (_: Exception) { return@lazy emptyList() }
        buildList {
            for (record in records) {
                when (record) {
                    is WasmRecursiveTypeRecord -> addAll(record.entries)
                    else -> add(record)
                }
            }
        }
    }

    /**
     * Exception tags resolved to display signatures, for the exception-flow
     * (handler-resolution) popup. Lazy; one pass over the type/import/tag
     * sections, no code decoding.
     */
    val exceptionTags: WasmExceptionTags? by lazy {
        try {
            wasmModule?.let { WasmExceptionTagsBuilder.build(bytes, it) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Interprocedural exception propagation: per-function effective
     * uncaught-throw sets and the module's panic surface (exported entries
     * whose exceptions escape to the host). One opcode walk per function plus
     * a call-graph fixed point — heavier than [exceptionTags], so lazy and
     * built off the EDT by UI callers, like [callGraphResult].
     */
    val exceptionPropagation: ExceptionPropagation? by lazy {
        val module = wasmModule ?: return@lazy null
        try {
            val names = nameSection?.functionSubsection?.namemap ?: emptyMap()
            ExceptionPropagationBuilder.build(bytes, module, names)
        } catch (_: Exception) {
            null
        }
    }

    val importFuncCount: Int by lazy {
        try {
            val importRecords = wasmModule?.importSection?.let { section ->
                with(section) { bytes.getImportRecords() }
            } ?: emptyList()
            importRecords.count { it.type is org.jetbrains.hexana.wasm.sections.WasmTypeIndexExternalType }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * All parse problems found in this module: unparsed opcode tails, corrupt code entries,
     * type-section failures, section-header truncations, init-expression failures, etc.
     * Derived without extra parse passes where possible. Capped at 1000 entries.
     * This lazy never throws.
     */
    val parseProblems: List<ParseProblem> by lazy {
        try {
            buildParseProblems()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun buildParseProblems(): List<ParseProblem> {
        val problems = mutableListOf<ParseProblem>()
        val module = wasmModule

        // Section-header / custom-section-name truncation failures recorded during parse.
        for (failure in sectionScanFailures) {
            if (problems.size >= 1000) break
            problems.add(ParseProblem(
                kind = ParseProblemKind.SECTION_TRUNCATED,
                sectionId = 0,
                sectionName = "Section header",
                funcIdx = null,
                typeIdx = null,
                byteOffset = failure.byteOffset,
                byteSize = 1,
                message = failure.message,
            ))
        }

        // Code section: scan codeRecords for UnparsedOpCode occurrences.
        val codeSection = module?.codeSection
        if (codeSection != null) {
            val base = importFuncCount
            for ((codeIdx, record) in codeRecords.withIndex()) {
                if (problems.size >= 1000) break
                val funcIdx = base + codeIdx
                val unparsed = record.opCodes.filterIsInstance<UnparsedOpCode>()
                if (unparsed.isEmpty()) continue
                val hasPrefix = record.opCodes.size > 1
                for (u in unparsed) {
                    if (problems.size >= 1000) break
                    val kind = when {
                        record.locals.isEmpty() && !hasPrefix -> ParseProblemKind.CODE_ENTRY_CORRUPT
                        !hasPrefix -> ParseProblemKind.LOCALS_PARSE_FAILURE
                        else -> ParseProblemKind.UNKNOWN_OPCODE
                    }
                    problems.add(ParseProblem(
                        kind = kind,
                        sectionId = WasmSectionCode.SECTION_ID.toInt(),
                        sectionName = codeSection.name,
                        funcIdx = funcIdx,
                        typeIdx = null,
                        byteOffset = u.value.offset,
                        byteSize = u.value.size,
                        message = u.e.message ?: "unknown error",
                    ))
                }
            }
        }

        // Type section: check for partial parse failure.
        val typesSection = module?.typesSection
        if (typesSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(typesSection) { bytes.parseTypesPartial() }
            if (failedOffset != null) {
                val failedSize = typesSection.sectionOffset + typesSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.UNKNOWN_TYPE_BYTE,
                    sectionId = WasmSectionTypes.SECTION_ID.toInt(),
                    sectionName = typesSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "unknown type byte at offset $failedOffset",
                ))
            }
        }

        // Import section: check for partial parse failure.
        val importSection = module?.importSection
        if (importSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(importSection) { bytes.getImportRecordsPartial() }
            if (failedOffset != null) {
                val failedSize = importSection.sectionOffset + importSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.IMPORT_ENTRY_CORRUPT,
                    sectionId = WasmSectionImport.SECTION_ID.toInt(),
                    sectionName = importSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "import entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Export section: check for partial parse failure.
        val exportSection = module?.exportSection
        if (exportSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(exportSection) { bytes.scanPartial() }
            if (failedOffset != null) {
                val failedSize = exportSection.sectionOffset + exportSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.EXPORT_ENTRY_CORRUPT,
                    sectionId = WasmSectionExport.SECTION_ID.toInt(),
                    sectionName = exportSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "export entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Table section: check for partial parse failure.
        val tableSection = module?.tableSection
        if (tableSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(tableSection) { bytes.scanTablePartial() }
            if (failedOffset != null) {
                val failedSize = tableSection.sectionOffset + tableSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.SECTION_ENTRY_CORRUPT,
                    sectionId = WasmSectionTable.SECTION_ID.toInt(),
                    sectionName = tableSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "table entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Memory section: check for partial parse failure.
        val memorySection = module?.memorySection
        if (memorySection != null && problems.size < 1000) {
            val (_, failedOffset) = with(memorySection) { bytes.scanPartial() }
            if (failedOffset != null) {
                val failedSize = memorySection.sectionOffset + memorySection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.SECTION_ENTRY_CORRUPT,
                    sectionId = WasmSectionMemory.SECTION_ID.toInt(),
                    sectionName = memorySection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "memory entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Function section: check for partial parse failure.
        val functionSection = module?.functionSection
        if (functionSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(functionSection) { bytes.parseFunctionsPartial() }
            if (failedOffset != null) {
                val failedSize = functionSection.sectionOffset + functionSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.SECTION_ENTRY_CORRUPT,
                    sectionId = WasmSectionFunctions.SECTION_ID.toInt(),
                    sectionName = functionSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "function entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Exception (tag) section: check for partial parse failure.
        val exceptionSection = module?.exceptionSection
        if (exceptionSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(exceptionSection) { bytes.scanTagsPartial() }
            if (failedOffset != null) {
                val failedSize = exceptionSection.sectionOffset + exceptionSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.SECTION_ENTRY_CORRUPT,
                    sectionId = WasmSectionException.SECTION_ID.toInt(),
                    sectionName = exceptionSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "tag entry could not be decoded at offset $failedOffset",
                ))
            }
        }

        // Global section: detect init-expression parse failures.
        val globalSection = module?.globalSection
        if (globalSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(globalSection) { bytes.scanPartial() }
            if (failedOffset != null) {
                val failedSize = globalSection.sectionOffset + globalSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.INIT_EXPR_PARSE_FAILURE,
                    sectionId = WasmSectionGlobal.SECTION_ID.toInt(),
                    sectionName = globalSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "global section init-expr failure at offset $failedOffset",
                ))
            }
        }

        // Element section: detect init-expression parse failures.
        val elementSection = module?.elementSection
        if (elementSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(elementSection) { bytes.scanElementsPartial() }
            if (failedOffset != null) {
                val failedSize = elementSection.sectionOffset + elementSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.INIT_EXPR_PARSE_FAILURE,
                    sectionId = WasmSectionElement.SECTION_ID.toInt(),
                    sectionName = elementSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "element section init-expr failure at offset $failedOffset",
                ))
            }
        }

        // Data section: detect init-expression parse failures.
        val dataSection = module?.dataSection
        if (dataSection != null && problems.size < 1000) {
            val (_, failedOffset) = with(dataSection) { bytes.scanPartial() }
            if (failedOffset != null) {
                val failedSize = dataSection.sectionOffset + dataSection.sectionSize - failedOffset
                problems.add(ParseProblem(
                    kind = ParseProblemKind.INIT_EXPR_PARSE_FAILURE,
                    sectionId = WasmSectionData.SECTION_ID.toInt(),
                    sectionName = dataSection.name,
                    funcIdx = null,
                    typeIdx = null,
                    byteOffset = failedOffset,
                    byteSize = failedSize.coerceAtLeast(1),
                    message = "data section init-expr failure at offset $failedOffset",
                ))
            }
        }

        return problems.take(1000)
    }

    val monosAnalysis: MonosResult? by lazy {
        val names = nameSection?.functionSubsection?.namemap ?: return@lazy null
        try {
            val sizes = mutableMapOf<Int, Int>()
            codeOffsets.forEachIndexed { codeIdx, entry ->
                sizes[importFuncCount + codeIdx] = entry.size
            }
            MonosAnalyzer.analyze(names, sizes)
        } catch (_: Exception) {
            null
        }
    }

    val garbageAnalysis: GarbageResult? by lazy {
        val cg = callGraphResult ?: return@lazy null
        val dom = callGraphDominators ?: return@lazy null
        try {
            GarbageAnalyzer(cg, dom, codeOffsets, importFuncCount, bytes, wasmModule).analyze()
        } catch (_: Exception) {
            null
        }
    }

    val usedProposals: Set<WasmProposal> by lazy {
        val module = wasmModule ?: return@lazy emptySet()
        try {
            WasmProposalDetector.detect(module, bytes)
        } catch (_: Exception) {
            emptySet()
        }
    }

    /**
     * Whether this module's import/export names appear minified (Binaryen
     * `--minify-imports-and-exports`). When true, cross-module name anchoring is
     * unreliable and a diff should treat function matches as structural.
     */
    val minification: MinificationResult by lazy {
        wasmModule ?: return@lazy MinificationResult.NONE
        try {
            val funcImports = imports.filter { it.type is WasmTypeIndexExternalType }
            WasmMinificationDetector.detect(
                importModules = funcImports.map { it.prefix },
                importFields = funcImports.map { it.name },
                exportNames = exports.filterIsInstance<WasmFunctionExportRecordEntry>().map { it.name },
            )
        } catch (_: Exception) {
            MinificationResult.NONE
        }
    }

    fun getCodeRecordByIndex(index: Int): WasmCodeRecord? {
        return parseCodeRecord(index)
    }

    fun getCodeRecordIndexAtByteOffset(byteOffset: Long): Int {
        return codeOffsets.indexOfFirst { entry ->
            entry.offset <= byteOffset && byteOffset < entry.offset + entry.size.toLong()
        }
    }

    fun getDataRecordIndexAtByteOffset(byteOffset: Long): Int {
        return data.indexOfFirst { record ->
            record.offset <= byteOffset && byteOffset < record.offset + record.recordLength.toLong()
        }
    }

    fun getRecords(section: WasmSection): List<WasmNamedRange> {
        return try {
            section.getRecordRanges(bytes)
        } catch (_: Throwable) {
            // we throw exception on unknown op-codes
            emptyList()
        }
    }

    fun readContent(section: WasmSection, size: Int): ByteArray {
        if (wasmModule == null) {
            return ByteArray(0)
        }
        return with (wasmModule) {
            bytes.readContent(section, size)
        }
    }
}

/**
 * Maps a Wasm section name to the corresponding bottom-panel tab description,
 * or `null` when no direct tab correspondence exists.
 */
private fun wasmSectionTabName(sectionName: String): String? = when (sectionName) {
    "Code", "Functions" -> "Functions"
    "Data" -> "Data"
    "Exports" -> "Exports"
    "Imports" -> "Imports"
    else -> if (sectionName.startsWith(".debug_")) sectionName else null
}


interface HexanaSourceLocationProvider {

    companion object {
        val EMPTY = object : HexanaSourceLocationProvider {
            override fun getSourceLocationForOffset(byteOffset: Int): HexanaSourceLocation? = null
        }
    }

    fun getSourceLocationForOffset(byteOffset: Int): HexanaSourceLocation?

    /**
     * First mapped location in `[startOffset, endOffset)` (module-absolute),
     * for function-level lookups: a function body's first bytes (size field,
     * locals) usually precede its first line-program row, so a point query at
     * the body start misses. Default: no result.
     */
    fun getFirstSourceLocationInRange(startOffset: Int, endOffset: Int): HexanaSourceLocation? = null
}

/**
 * A resolved source position. [line] and [column] are 1-BASED across all
 * backends: DWARF line programs are natively 1-based, and the source-map
 * backend shifts its 0-based VLQ fields on construction. Consumers
 * navigating via editor APIs that count from 0 (OpenFileDescriptor)
 * subtract 1.
 */
data class HexanaSourceLocation(
    val filePath: String,
    val line: Int,
    val column: Int,
)

/** A ULEB128 `u32` at [offset], or null when it runs past the buffer or overflows 32 bits. */
private fun readUleb32(bytes: CommonByteBuffer, offset: Int): Int? {
    var result = 0L
    var shift = 0
    var position = offset
    while (position < bytes.size && shift < 35) {
        val byte = bytes[position++].toInt() and 0xFF
        result = result or ((byte and 0x7F).toLong() shl shift)
        if (byte and 0x80 == 0) return result.takeIf { it <= Int.MAX_VALUE }?.toInt()
        shift += 7
    }
    return null
}
