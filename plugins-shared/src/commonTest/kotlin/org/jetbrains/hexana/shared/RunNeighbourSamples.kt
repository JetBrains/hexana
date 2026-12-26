package org.jetbrains.hexana.shared

/**
 * Components for the tests of the dependency search, in addition to [PartialComponentSamples].
 * [CONSUMER] and [PROVIDER] are the files of the same name in `vscode-plugin/test/fixtures/run/`: valid components
 * that `wasm-tools compose` accepts. `RunNeighbourSampleFilesTest` compares them with the files.
 */
internal object RunNeighbourSamples {
    private const val HEADER = "00 61 73 6d 0d 00 01 00 "

    /** Imports the interface `x:y/f`, exports `wasi:cli/run@0.2.0`. */
    val CONSUMER: ByteArray = bytes(
        HEADER +
            "07 10 01 42 02 01 40 00 00 79 04 00 03 67 65 74 01 00 " +
            "0a 0a 01 00 05 78 3a 79 2f 66 05 00 " +
            "06 08 01 01 00 00 03 67 65 74 " +
            "08 05 01 01 00 00 00 " +
            "01 45 00 61 73 6d 01 00 00 00 01 05 01 60 00 01 7f 02 0c 01 04 68 6f 73 74 03 67 65 74 00 00 " +
            "03 02 01 00 07 07 01 03 72 75 6e 00 01 0a 06 01 04 00 10 00 0b " +
            "00 11 04 6e 61 6d 65 00 02 01 6d 01 06 01 00 03 67 65 74 " +
            "02 13 02 01 01 03 67 65 74 00 00 00 00 01 04 68 6f 73 74 12 00 " +
            "07 08 02 6a 00 00 40 00 00 01 " +
            "06 09 01 00 00 01 01 03 72 75 6e " +
            "08 06 01 00 00 01 00 02 " +
            "05 0a 01 01 01 00 03 72 75 6e 01 01 " +
            "0b 18 01 00 12 77 61 73 69 3a 63 6c 69 2f 72 75 6e 40 30 2e 32 2e 30 05 01 00 " +
            "00 3c 0e 63 6f 6d 70 6f 6e 65 6e 74 2d 6e 61 6d 65 " +
            "01 08 00 00 01 00 03 67 65 74 01 06 00 11 01 00 01 6d 01 06 00 12 01 01 01 69 " +
            "01 07 01 01 01 03 72 75 6e 01 08 05 02 00 01 78 01 01 72",
    )

    /** Exports the interface `x:y/f`. Its export section is at [PROVIDER_EXPORT_SECTION]. */
    val PROVIDER: ByteArray = bytes(
        HEADER +
            "01 2f 00 61 73 6d 01 00 00 00 01 05 01 60 00 01 7f 03 02 01 00 07 07 01 03 67 65 74 00 00 " +
            "0a 06 01 04 00 41 00 0b 00 09 04 6e 61 6d 65 00 02 01 6d " +
            "02 04 01 00 00 00 " +
            "07 05 01 40 00 00 79 " +
            "06 09 01 00 00 01 00 03 67 65 74 " +
            "08 06 01 00 00 00 00 00 " +
            "05 0a 01 01 01 00 03 67 65 74 01 00 " +
            "0b 0b 01 00 05 78 3a 79 2f 66 05 00 00 " +
            "00 2f 0e 63 6f 6d 70 6f 6e 65 6e 74 2d 6e 61 6d 65 " +
            "01 06 00 11 01 00 01 6d 01 06 00 12 01 00 01 69 01 07 01 01 00 03 67 65 74 01 05 05 01 00 01 78",
    )

    val PROVIDER_EXPORT_SECTION: IntRange = 0x65 until 0x72

    /** Offsets at which a section of [PROVIDER] ends. A file cut there has no broken section. */
    val PROVIDER_SECTION_ENDS: Set<Int> = setOf(0x39, 0x3f, 0x46, 0x51, 0x59, 0x65, 0x72, PROVIDER.size)

    /** U: the only export, `u`, has the unknown sort byte `07`. */
    val UNKNOWN_EXPORT_SORT: ByteArray = bytes(HEADER + "0b 07 01 00 01 75 07 00 00")

    /** H: [PROVIDER], cut in the middle of its export section. */
    val HALF_COPIED: ByteArray = PROVIDER.copyOf(PROVIDER_EXPORT_SECTION.first + 6)

    /** Exports `f`; the name of a custom section before it cannot be decoded. The lists are whole. */
    val BAD_CUSTOM_SECTION_NAME: ByteArray = bytes(HEADER + "00 02 01 ff 0b 07 01 00 01 66 05 00 00")

    private fun bytes(hex: String): ByteArray =
        hex.trim().split(' ').map { it.toInt(16).toByte() }.toByteArray()
}
