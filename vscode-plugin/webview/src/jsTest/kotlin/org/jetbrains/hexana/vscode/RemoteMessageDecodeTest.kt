package org.jetbrains.hexana.vscode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The webview half of the messages for a document served by the language server. The bus is untyped, so this pins the
 * field names `WasmEditorProvider.ts` and the remote session post.
 */
class RemoteMessageDecodeTest {
    private fun decode(type: String, message: dynamic): VscodeMessage {
        message.type = type
        return decodeVscodeMessage(type, message)
    }

    @Test
    fun remoteStatusCarriesThePhaseAndTheFileName() {
        val decoded = decode("remote-status", js("({phase: 'starting', fileName: 'app.elf'})"))
        assertEquals("remote-status", decoded.type)
        assertEquals(RemoteHostEvent.Status("starting", "app.elf"), decoded.remote)

        val opening = decode("remote-status", js("({phase: 'opening', fileName: 'app.elf'})"))
        assertEquals(RemoteHostEvent.Status("opening", "app.elf"), opening.remote)
    }

    @Test
    fun loadRemoteCarriesTheNamesAndTheOpenResult() {
        val message = js(
            "({fileName: 'app.elf', filePath: '/work/app.elf'," +
                " open: {docId: 'd1', fileName: 'app.elf', fileSize: 3221225472, format: {label: 'ELF 64-bit'}}})",
        )
        val decoded = decode("load-remote", message)
        assertEquals("load-remote", decoded.type)
        assertEquals(
            RemoteHostEvent.Loaded("app.elf", "/work/app.elf", RemoteOpenResult(3_221_225_472L, "ELF 64-bit")),
            decoded.remote,
        )
    }

    @Test
    fun loadRemoteCarriesTheStructureTabFlag() {
        val wasm = js(
            "({fileName: 'm.wasm', filePath: '/m.wasm'," +
                " open: {docId: 'd2', fileName: 'm.wasm', fileSize: 120, format: {label: 'WebAssembly', structureTab: true}}})",
        )
        val loaded = assertIs<RemoteHostEvent.Loaded>(decode("load-remote", wasm).remote)
        assertEquals(RemoteOpenResult(120L, "WebAssembly", structureTab = true), loaded.open)

        val elf = js(
            "({fileName: 'a.elf', filePath: '/a.elf'," +
                " open: {docId: 'd3', fileName: 'a.elf', fileSize: 64, format: {label: 'ELF 64-bit', structureTab: false}}})",
        )
        assertEquals(false, assertIs<RemoteHostEvent.Loaded>(decode("load-remote", elf).remote).open.structureTab)
    }

    @Test
    fun aMissingStructureTabFlagMeansNoFixedSectionsTab() {
        val message = js("({fileName: 'a', filePath: '/a', open: {fileSize: 10, format: {label: 'Binary'}}})")
        assertEquals(false, assertIs<RemoteHostEvent.Loaded>(decode("load-remote", message).remote).open.structureTab)
    }

    @Test
    fun aFileSizeBelowTwoToThe53IsExact() {
        val message = js(
            "({fileName: 'a', filePath: '/a', open: {fileSize: 9007199254740991, format: {label: 'Binary'}}})",
        )
        val loaded = assertIs<RemoteHostEvent.Loaded>(decode("load-remote", message).remote)
        assertEquals(9_007_199_254_740_991L, loaded.open.fileSize)
    }

    @Test
    fun anEmptyFileHasSizeZero() {
        val message = js("({fileName: 'e', filePath: '/e', open: {fileSize: 0, format: {label: 'Binary'}}})")
        assertEquals(0L, assertIs<RemoteHostEvent.Loaded>(decode("load-remote", message).remote).open.fileSize)
    }

    @Test
    fun aResponseCarriesItsResultAsJson() {
        val message = js("({requestId: 'r7', result: {tabs: [{id: '0:Symbols', rowCount: 3}]}})")
        val decoded = decode("remote-response", message)
        assertEquals("remote-response", decoded.type)
        val response = assertIs<RemoteHostEvent.Response>(decoded.remote)
        assertEquals("r7", response.requestId)
        assertNull(response.error)
        assertEquals(
            Json.parseToJsonElement("""{"tabs":[{"id":"0:Symbols","rowCount":3}]}"""),
            response.result,
        )
    }

    @Test
    fun aResultKeepsSortKeyStringsOfAnyLength() {
        val message = js(
            "({requestId: 'r1', result: {rows: [{cells: [{text: 'x', sort: {t: 'l', v: '9007199254740993'}}]}]}})",
        )
        val response = assertIs<RemoteHostEvent.Response>(decode("remote-response", message).remote)
        val sort = assertNotNull(response.result).jsonObject.getValue("rows").jsonArray[0].jsonObject
            .getValue("cells").jsonArray[0].jsonObject.getValue("sort").jsonObject
        assertEquals("l", sort.getValue("t").jsonPrimitive.content)
        assertEquals("9007199254740993", sort.getValue("v").jsonPrimitive.content)
    }

    @Test
    fun aResponseCarriesItsError() {
        val message = js("({requestId: 'r8', error: {kind: 'tabFailed', message: 'boom'}})")
        val response = assertIs<RemoteHostEvent.Response>(decode("remote-response", message).remote)
        assertEquals("r8", response.requestId)
        assertNull(response.result)
        assertEquals(RemoteError("tabFailed", "boom"), response.error)
    }

    @Test
    fun aResultThatIsAnEmptyObjectIsKept() {
        val response = assertIs<RemoteHostEvent.Response>(decode("remote-response", js("({requestId: 'r2', result: {}})")).remote)
        assertEquals(JsonObject(emptyMap()), response.result)
    }

    @Test
    fun documentChangedCarriesTheReason() {
        for (reason in listOf("modified", "truncated", "deleted")) {
            val message = js("({})")
            message.reason = reason
            val decoded = decode("remote-document-changed", message)
            assertEquals("remote-document-changed", decoded.type)
            assertEquals(RemoteHostEvent.DocumentChanged(reason), decoded.remote)
        }
    }

    @Test
    fun serverStoppedCarriesFinal() {
        assertEquals(RemoteHostEvent.ServerStopped(true), decode("remote-server-stopped", js("({final: true})")).remote)
        assertEquals(RemoteHostEvent.ServerStopped(false), decode("remote-server-stopped", js("({final: false})")).remote)
        assertEquals("remote-server-stopped", decode("remote-server-stopped", js("({final: false})")).type)
    }

    @Test
    fun openFailedCarriesKindAndMessage() {
        val decoded = decode("remote-open-failed", js("({kind: 'ioError', message: 'Permission denied'})"))
        assertEquals("remote-open-failed", decoded.type)
        assertEquals(RemoteHostEvent.OpenFailed("ioError", "Permission denied"), decoded.remote)
    }

    /**
     * The built-in path posts `editor-timing` only when the host asks for it. The host asks only with the language
     * server setting on, so with the setting off the webview posts no timing message at all.
     */
    @Test
    fun loadWasmWithoutEditorTimingAsksForNoTimingMessages() {
        val decoded = decode("load-wasm", js("({fileName: 'a.wasm', filePath: '/a.wasm', fileSize: 8})"))
        assertEquals(false, decoded.editorTiming)
    }

    @Test
    fun loadWasmWithEditorTimingAsksForTimingMessages() {
        val decoded = decode("load-wasm", js("({fileName: 'a.wasm', filePath: '/a.wasm', fileSize: 8, editorTiming: true})"))
        assertEquals(true, decoded.editorTiming)
    }

    @Test
    fun otherMessagesCarryNoRemoteEvent() {
        val message = js("({key: 'x', value: true})")
        assertNull(decode("update-setting", message).remote)
    }
}
