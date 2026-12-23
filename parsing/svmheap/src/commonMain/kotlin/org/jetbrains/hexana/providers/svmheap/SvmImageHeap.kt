package org.jetbrains.hexana.providers.svmheap

import org.jetbrains.hexana.parsing.common.NativeByteRange

/** Objects found in the image heap of a GraalVM native image, grouped by type. */
data class SvmImageHeap(
    val sectionRange: NativeByteRange,
    val layout: SvmHeapLayout,
    /** Sorted by [SvmTypeStatistics.shallowBytes] descending, then by name. */
    val types: List<SvmTypeStatistics>,
    val objectCount: Long,
    /** Chunk headers, card tables, padding and unrecognized data. */
    val unattributedBytes: Long,
)

/**
 * Totals of one type. [typeName] is the hub name as stored (`[B`, `java.lang.String`); types with the same name are merged.
 *
 * With 5 reserved header bits, [shallowBytes] can be 8 bytes short per object for a type without evidence of where its identity
 * hash is stored.
 */
data class SvmTypeStatistics(val typeName: String, val count: Long, val shallowBytes: Long)

/** Object layout calibrated from the image itself. */
data class SvmHeapLayout(
    /** 4 or 8. */
    val headerBytes: Int,
    /** 3 or 5. */
    val reservedHeaderBits: Int,
    /** 4 or 8. */
    val referenceBytes: Int,
    /** 0 or 3. */
    val referenceShift: Int,
    /** Heap-base-relative offset of the first section byte. */
    val heapBaseGap: Long,
    /** Section-relative offset of the `java.lang.Class` hub. */
    val classHubOffset: Long,
    val hubNameOffset: Int,
    val hubLayoutEncodingOffset: Int,
    /** Also the vtable length offset in hubs. */
    val arrayLengthOffset: Int,
)
