package org.jetbrains.hexana.providers.svmheap

import kotlin.test.Test
import kotlin.test.assertEquals

/** Checks the test helper itself, so a parsing slip cannot hide a wrong heap reading. */
class BuildHistogramTest {
    @Test
    fun `reads only the total section and merges repeated names`() {
        val text = """
            === Partition: readOnlyPrimitive ===
               Count     Size   Size%    Cum% Class
                   5      160  50.00%  50.00% byte[]
            === Total ===
               Count     Size   Size%    Cum% Class
                  12      384  60.00%  60.00% byte[]
                   3       72  30.00%  90.00% java.lang.String
                   1       24  10.00% 100.00% java.lang.String
            [7/8] Creating image...
            === Partition: other ===
                   9      999  50.00%  50.00% byte[]
        """.trimIndent()
        assertEquals(
            mapOf(
                "byte[]" to SvmTypeStatistics("byte[]", 12, 384),
                "java.lang.String" to SvmTypeStatistics("java.lang.String", 4, 96),
            ),
            parseTotalHistogram(text),
        )
    }

    @Test
    fun `maps hub names to histogram names`() {
        assertEquals("byte[]", histogramName("[B"))
        assertEquals("long[][]", histogramName("[[J"))
        assertEquals("java.lang.String[]", histogramName("[Ljava.lang.String;"))
        assertEquals("HeapMarker", histogramName("HeapMarker"))
    }
}
