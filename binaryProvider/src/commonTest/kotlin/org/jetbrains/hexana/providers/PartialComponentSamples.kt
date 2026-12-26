package org.jetbrains.hexana.providers

/**
 * Hand-written components for the tests of incomplete import and export lists. A broken entry has the extern
 * description byte `02` (value) and then `40`, an unknown value bound; in [TRUNCATED] the file ends where the
 * second entry should start.
 *
 * The same object exists in the tests of `binaryProvider`, `plugins-shared`, `idea-plugin`, `mcp/core`, `web-ui`
 * and `webapp`, because test sources are not shared between these modules. Change all copies together.
 */
internal object PartialComponentSamples {
    private const val HEADER = "00 61 73 6d 0d 00 01 00 "

    /** Component type section with one type, `future<string>`. */
    private const val STRING_TYPE = "07 07 03 70 7d 70 79 70 73 "

    /** One empty core module, one empty nested component, then the exports `a2`, `b2` and `c2`. */
    private const val MODULE_COMPONENT_THREE_EXPORTS =
        "01 08 00 61 73 6d 01 00 00 00 " +
            "04 08 00 61 73 6d 0d 00 01 00 " +
            "0b 16 03 00 02 61 32 02 00 00 00 02 62 32 02 01 00 00 02 63 32 02 02 00 "

    /** Exports `d` (readable) and `e` (broken, entry at 17). */
    private const val BROKEN_EXPORTS_COMPONENT = HEADER + "0b 0f 02 00 01 64 05 00 00 00 01 65 05 00 01 02 40 "

    /** Function type 0 without parameters, and the import `f` of that type (function 0). */
    private const val FUNCTION_IMPORT = "07 05 01 40 00 01 00 0a 06 01 00 01 66 01 00 "

    /** The readable export `wasi:cli/run@0.2.0`, an instance, without the section header. */
    private const val RUN_EXPORT = "00 12 77 61 73 69 3a 63 6c 69 2f 72 75 6e 40 30 2e 32 2e 30 05 00 00 "

    /** Exports `wasi:cli/run@0.2.0` and the function `g`, both readable. */
    private const val RUN_AND_FUNCTION_EXPORTS = "0b 1e 02 " + RUN_EXPORT + "00 01 67 01 00 00"

    /** Exports `wasi:cli/run@0.2.0` (readable) and `e` (broken). */
    private const val RUN_AND_BROKEN_EXPORTS = "0b 20 02 " + RUN_EXPORT + "00 01 65 05 00 01 02 40"

    /** Section with one empty nested component. */
    private const val EMPTY_COMPONENT = "04 08 00 61 73 6d 0d 00 01 00 "

    /** Type section with component type 0, which is empty. */
    private const val COMPONENT_TYPE = "07 03 01 41 00 "

    /** Two empty nested components, instance 0 = component 1 with the argument `p` = component 1, export `x` = component 1. */
    private const val TWO_COMPONENTS_AND_USERS =
        EMPTY_COMPONENT + EMPTY_COMPONENT + "05 08 01 00 01 01 01 70 04 01 " + "0b 07 01 00 01 78 04 01 00"

    /** I: imports `a` (readable) and `b` (broken, entry at 26); everything after the import section is readable. */
    val IMPORTS: ByteArray =
        bytes(HEADER + STRING_TYPE + "0a 0c 02 00 01 61 02 01 73 00 01 62 02 40 " + MODULE_COMPONENT_THREE_EXPORTS)

    /** S: the same as [IMPORTS] with a readable import `b`. */
    val SOUND: ByteArray =
        bytes(HEADER + STRING_TYPE + "0a 0d 02 00 01 61 02 01 73 00 01 62 02 01 73 " + MODULE_COMPONENT_THREE_EXPORTS)

    /** [SOUND] with a second import section after the first one; its only entry, `c`, is broken. */
    val TWO_IMPORT_SECTIONS: ByteArray =
        bytes(
            HEADER + STRING_TYPE + "0a 0d 02 00 01 61 02 01 73 00 01 62 02 01 73 " + "0a 06 01 00 01 63 02 40 " +
                MODULE_COMPONENT_THREE_EXPORTS,
        )

    /** E: exports `d` (readable) and `e` (broken, entry at 17). */
    val EXPORTS: ByteArray = bytes(BROKEN_EXPORTS_COMPONENT)

    /** Z: the only import is broken (entry at 11), so no import is readable. */
    val NO_IMPORT_READABLE: ByteArray = bytes(HEADER + "0a 06 01 00 01 61 02 40")

    /** T: the import section promises two entries, but the file ends at 17, after the first one. */
    val TRUNCATED: ByteArray = bytes(HEADER + "0a 07 02 00 01 61 02 01 73")

    /**
     * N: function type 0, import `f` (function 0), nested component 0 = [EXPORTS], instance 0 = that component,
     * export `f2` = function 0, export `i2` = instance 0. The outer component itself has no broken entry.
     */
    val NESTED: ByteArray =
        bytes(
            HEADER + FUNCTION_IMPORT +
                "04 19 " + BROKEN_EXPORTS_COMPONENT +
                "05 04 01 00 00 00 " +
                "0b 0f 02 00 02 66 32 01 00 00 00 02 69 32 05 00 00",
        )

    /** R: the only import is broken (entry at 11); exports the instance `wasi:cli/run@0.2.0` and the function `g`. */
    val RUN_WITH_BROKEN_IMPORT: ByteArray = bytes(HEADER + "0a 06 01 00 01 61 02 40 " + RUN_AND_FUNCTION_EXPORTS)

    /** C: [RUN_WITH_BROKEN_IMPORT] made readable, with the function import `f`. */
    val RUN_READABLE: ByteArray = bytes(HEADER + FUNCTION_IMPORT + RUN_AND_FUNCTION_EXPORTS)

    /** X: no imports; exports `wasi:cli/run@0.2.0` (readable) and `e` (broken, entry at 34). */
    val RUN_WITH_BROKEN_EXPORT: ByteArray = bytes(HEADER + RUN_AND_BROKEN_EXPORTS)

    /** Y: the function import `f`, then the exports of [RUN_WITH_BROKEN_EXPORT] (broken entry at 49). */
    val RUN_WITH_IMPORT_AND_BROKEN_EXPORT: ByteArray = bytes(HEADER + FUNCTION_IMPORT + RUN_AND_BROKEN_EXPORTS)

    /**
     * P: import `a` (broken, entry at 16) and the component import `c` after it, then two nested components with their
     * bytes at 28 and 38. The file does not tell their numbers, because `a` could be a component too.
     */
    val COMPONENT_IMPORT_AFTER_BROKEN: ByteArray =
        bytes(HEADER + COMPONENT_TYPE + "0a 0b 02 00 01 61 02 40 00 01 63 04 00 " + TWO_COMPONENTS_AND_USERS)

    /** Q: [COMPONENT_IMPORT_AFTER_BROKEN] with a readable import `a`, a value; the nested components are 1 and 2. */
    val COMPONENT_IMPORT_READABLE: ByteArray =
        bytes(HEADER + COMPONENT_TYPE + "0a 0c 02 00 01 61 02 01 73 00 01 63 04 00 " + TWO_COMPONENTS_AND_USERS)

    /**
     * V: nested component 0 (bytes at 10), an alias section with a broken entry at 21, a second nested component (bytes
     * at 29) without a known number, instance 0 = component 0, instance 1 = component 1.
     */
    val BROKEN_ALIAS_BETWEEN_COMPONENTS: ByteArray =
        bytes(HEADER + EMPTY_COMPONENT + "06 07 02 04 07 04 02 01 00 " + EMPTY_COMPONENT + "05 07 02 00 00 00 00 01 00")

    /** W: the only import is broken (entry at 11); then a nested component (bytes at 18) equal to [EXPORTS]. */
    val BROKEN_EXPORTS_AFTER_BROKEN_IMPORT: ByteArray =
        bytes(HEADER + "0a 06 01 00 01 61 02 40 " + "04 19 " + BROKEN_EXPORTS_COMPONENT)

    private fun bytes(hex: String): ByteArray =
        hex.trim().split(' ').map { it.toInt(16).toByte() }.toByteArray()
}
