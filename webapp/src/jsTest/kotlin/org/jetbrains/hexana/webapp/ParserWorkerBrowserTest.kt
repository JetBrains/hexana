package org.jetbrains.hexana.webapp

import kotlinx.browser.window
import org.jetbrains.hexana.io.toCommonByteBuffer
import org.jetbrains.hexana.providers.WasmComponentBinaryProvider
import org.jetbrains.hexana.shared.TableTabDescriptor
import org.jetbrains.hexana.shared.TableTabsContext
import org.jetbrains.hexana.shared.TableTabsProviderRegistry
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.w3c.fetch.RequestInit
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val REAL_WORKER_TEST_TIMEOUT_MS = 10_000

class ParserWorkerBrowserTest {
    @Test
    fun workerTransferDetachesOnlyTheWorkerCopyAndLeavesUiBytesUsable(): Promise<Unit> =
        Promise { resolve, reject ->
            val uiBytes = Int8Array(additionFixtureBuffer()).unsafeCast<ByteArray>()
            val workerBuffer = copyForParserWorker(uiBytes)
            var guard = 0
            val controller = ParserWorkerController(
                workerFactory = browserParserWorkerFactory,
                scheduler = browserParserWorkerScheduler,
                onStateChanged = { state ->
                    when (state) {
                    is ParserWorkerState.Parsed -> {
                        window.clearTimeout(guard)
                        try {
                            assertEquals(0, workerBuffer.byteLength)
                            assertEquals(55, uiBytes.size)
                            assertEquals(0, uiBytes[0].toInt() and 0xff)
                            assertEquals(0x6d, uiBytes[3].toInt() and 0xff)
                            resolve(Unit)
                        } catch (failure: Throwable) {
                            reject(failure)
                        }
                    }
                    is ParserWorkerState.Failed -> { window.clearTimeout(guard); reject(Throwable("Worker copy proof failed: ${state.code}")) }
                    ParserWorkerState.TimedOut -> { window.clearTimeout(guard); reject(Throwable("Worker copy proof timed out.")) }
                    else -> Unit
                    }
                },
            )
            guard = window.setTimeout({
                controller.dispose()
                reject(Throwable("Worker copy proof did not complete."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            controller.parse(workerBuffer, 5_000)
        }

    @Test
    fun realWorkerProvesDedicatedScopeParsesAdditionAndTransfersOwnership(): Promise<Unit> =
        Promise { resolve, reject ->
            val input = additionFixtureBuffer()
            val beforeTransfer = input.byteLength
            var controller: ParserWorkerController? = null
            val guard = window.setTimeout({
                controller?.dispose()
                reject(Throwable("Real parser worker did not answer within the browser-test deadline."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            controller = ParserWorkerController(
                workerFactory = browserParserWorkerFactory,
                scheduler = browserParserWorkerScheduler,
                onStateChanged = { state ->
                    when (state) {
                        is ParserWorkerState.Parsed -> {
                            window.clearTimeout(guard)
                            try {
                                assertFalse(isDedicatedWorkerScope(window.asDynamic()))
                                assertEquals(55, beforeTransfer)
                                assertEquals(0, input.byteLength)
                                assertEquals("DedicatedWorkerGlobalScope", state.summary.scopeMarker)
                                assertTrue(state.summary.documentAbsent)
                                assertEquals(55, state.summary.inputBytes)
                                assertEquals(5, state.summary.sectionCount)
                                assertEquals(1, state.summary.importCount)
                                assertEquals(1, state.summary.definedFunctionCount)
                                assertEquals(1, state.summary.codeBodyCount)
                                assertEquals(0, state.presentation.summary.exportCount)
                                assertEquals("Core Wasm", state.presentation.displayLabel)
                                assertEquals(
                                    listOf("summary", "structural_ranges", "tables", "diagnostics"),
                                    state.presentation.capabilities,
                                )
                                assertTrue(state.presentation.ranges.isNotEmpty())
                                assertEquals(
                                    listOf("Imports", "Functions"),
                                    state.presentation.tables.map { it.id },
                                )
                                assertEquals(
                                    listOf("Top", "Garbage", "Wat", "WAT (virtualized)"),
                                    state.presentation.legacyTabs,
                                )
                                assertTrue(state.presentation.diagnostics.isEmpty())
                                resolve(Unit)
                            } catch (failure: Throwable) {
                                reject(failure)
                            }
                        }
                        is ParserWorkerState.Failed -> {
                            window.clearTimeout(guard)
                            reject(Throwable("Real parser worker failed safely: ${state.code}: ${state.message}"))
                        }
                        ParserWorkerState.TimedOut -> {
                            window.clearTimeout(guard)
                            reject(Throwable("Real parser worker timed out."))
                        }
                        else -> Unit
                    }
                },
            )
            controller.parse(input, 5_000)
        }

    @Test
    fun realWorkerParsesComponentFixtureAndReturnsDependencyGraph(): Promise<Unit> =
        Promise { resolve, reject ->
            window.fetch("/kotlin/parser-worker-fixtures/composed.wasm", js("({})").unsafeCast<RequestInit>()).then(
                onFulfilled = { fixture ->
                    if (!fixture.ok) {
                        reject(Throwable("Could not fetch the component worker fixture."))
                        return@then
                    }
                    fixture.arrayBuffer().then(
                        onFulfilled = { input ->
                            var controller: ParserWorkerController? = null
                            val guard = window.setTimeout({
                                controller?.dispose()
                                reject(Throwable("Component parser worker did not answer within the browser-test deadline."))
                            }, REAL_WORKER_TEST_TIMEOUT_MS)
                            controller = ParserWorkerController(
                                workerFactory = browserParserWorkerFactory,
                                scheduler = browserParserWorkerScheduler,
                                onStateChanged = { state ->
                                    when (state) {
                                        is ParserWorkerState.Parsed -> {
                                            window.clearTimeout(guard)
                                            try {
                                                assertEquals("wasm_component", state.presentation.format)
                                                assertEquals("Component Model", state.presentation.displayLabel)
                                                assertEquals("DedicatedWorkerGlobalScope", state.summary.scopeMarker)
                                                assertTrue(state.summary.documentAbsent)
                                                assertTrue("component_dependency_graph" in state.presentation.capabilities)
                                                assertTrue(state.presentation.ranges.isNotEmpty())
                                                assertTrue(state.presentation.tables.isNotEmpty())
                                                assertTrue(state.presentation.tables.all { table ->
                                                    table.id in setOf("Imports", "Exports", "Modules")
                                                })
                                                val graph = checkNotNull(state.presentation.componentGraph)
                                                assertTrue(graph.nodes.isNotEmpty())
                                                assertTrue(graph.edges.all { edge ->
                                                    graph.nodes.any { it.id == edge.fromId } &&
                                                        graph.nodes.any { it.id == edge.toId }
                                                })
                                                assertEquals(
                                                    graph.nodes.any { it.kind == "nested_component" },
                                                    "Components" in state.presentation.legacyTabs,
                                                )
                                                assertEquals(
                                                    listOf("Wat", "WAT (virtualized)"),
                                                    state.presentation.legacyTabs.takeLast(2),
                                                )
                                                resolve(Unit)
                                            } catch (failure: Throwable) {
                                                reject(failure)
                                            }
                                        }
                                        is ParserWorkerState.Failed -> {
                                            window.clearTimeout(guard)
                                            reject(Throwable("Component parser worker failed safely: ${state.code}: ${state.message}"))
                                        }
                                        ParserWorkerState.TimedOut -> {
                                            window.clearTimeout(guard)
                                            reject(Throwable("Component parser worker timed out."))
                                        }
                                        else -> Unit
                                    }
                                },
                            )
                            controller.parse(input, 5_000)
                        },
                        onRejected = reject,
                    )
                },
                onRejected = reject,
            )
        }

    @Test
    fun realWorkerReturnsSuccessfulRawPresentationForGenericInput(): Promise<Unit> =
        Promise { resolve, reject ->
            val controller = ParserWorkerController(
                workerFactory = browserParserWorkerFactory,
                scheduler = browserParserWorkerScheduler,
                onStateChanged = { state ->
                    if (state is ParserWorkerState.Parsed) {
                        try {
                            assertEquals("generic", state.presentation.format)
                            assertEquals("Binary", state.presentation.displayLabel)
                            assertEquals(listOf("summary"), state.presentation.capabilities)
                            assertTrue(state.presentation.tables.isEmpty())
                            resolve(Unit)
                        } catch (failure: Throwable) {
                            reject(failure)
                        }
                    } else if (state is ParserWorkerState.Failed) {
                        reject(Throwable("Generic worker input failed: ${state.code}: ${state.message}"))
                    }
                },
            )
            controller.parse(ArrayBuffer(32), 5_000)
        }

    @Test
    fun realWorkerParsesAnApkDescriptorAndKeepsItsOpenActionDeferred(): Promise<Unit> =
        Promise { resolve, reject ->
            val input = apkFixtureBuffer()
            var controller: ParserWorkerController? = null
            val guard = window.setTimeout({
                controller?.dispose()
                reject(Throwable("APK parser worker did not answer within the browser-test deadline."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            controller = ParserWorkerController(
                workerFactory = browserParserWorkerFactory,
                scheduler = browserParserWorkerScheduler,
                onStateChanged = { state ->
                    when (state) {
                        is ParserWorkerState.Parsed -> {
                            window.clearTimeout(guard)
                            try {
                                assertEquals("zip", state.presentation.format)
                                assertEquals("Zip File", state.presentation.displayLabel)
                                assertEquals("DedicatedWorkerGlobalScope", state.summary.scopeMarker)
                                assertTrue(state.summary.documentAbsent)
                                val entries = state.presentation.tables.single { it.id == "Entries" }
                                assertEquals(listOf("Name", "Compressed", "Uncompressed", "Kind"), entries.columns)
                                val entry = entries.records.single()
                                assertEquals("classes.dex", entry.values.first())
                                assertEquals("zip_entry", entry.actions.single().kind)
                                assertEquals("classes.dex", entry.actions.single().name)
                                resolve(Unit)
                            } catch (failure: Throwable) {
                                reject(failure)
                            }
                        }
                        is ParserWorkerState.Failed -> {
                            window.clearTimeout(guard)
                            reject(Throwable("APK worker input failed: ${state.code}: ${state.message}"))
                        }
                        ParserWorkerState.TimedOut -> {
                            window.clearTimeout(guard)
                            reject(Throwable("APK worker input timed out."))
                        }
                        else -> Unit
                    }
                },
            )
            controller.parse(input, 5_000, "application.apk")
        }

    @Test
    fun realWorkerParsesClassFileWithWorkerDerivedLabelAndTables(): Promise<Unit> =
        assertRealWorkerPresentation(minimalClassFileBuffer(), "Class file") { presentation ->
            assertEquals("class", presentation.format)
            assertEquals("Class File", presentation.displayLabel)
            assertTrue("Header" in presentation.tables.map { it.id })
            assertTrue("Methods" in presentation.tables.map { it.id })
        }

    @Test
    fun realWorkerParsesDotNetResourcesWithWorkerDerivedLabelAndTables(): Promise<Unit> =
        assertRealWorkerPresentation(minimalResourcesBuffer(), ".resources", fileName = "Strings.resources") { presentation ->
            assertEquals("dotnet-resources", presentation.format)
            assertEquals(".NET Resources", presentation.displayLabel)
            assertEquals(listOf("Header", "Resources"), presentation.tables.map { it.id }.filter { it == "Header" || it == "Resources" })
        }

    @Test
    fun workerScriptsSeeFormatSpecificRawMembers(): Promise<Unit> = Promise { resolve, reject ->
        // `binary.raw` used to stop at bytes/sizeAnalysis/strings for every non-Wasm provider,
        // though the raw .d.ts declares each provider's own members too.
        val lines = mutableListOf<String>()
        WorkerScriptExecution(minimalResourcesBytes(), "Strings.resources").start(
            scriptContent = """
                print(binary.raw.parsedResources.resources.length);
                print(binary.raw.parsedResources.resources[0].name + "=" + binary.raw.parsedResources.resources[0].value);
                print(binary.raw.strings.length);
            """.trimIndent(),
            onLine = { lines += it },
            onComplete = { error ->
                try {
                    assertEquals(null, error)
                    assertEquals(listOf("1", "Greeting=Hi", "1"), lines)
                    resolve(Unit)
                } catch (failure: Throwable) {
                    reject(failure)
                }
            },
        )
    }

    @Test
    fun realWorkerParsesDexWithWorkerDerivedLabelAndTables(): Promise<Unit> =
        assertRealWorkerPresentation(minimalDexBuffer(), "DEX") { presentation ->
            assertEquals("dex", presentation.format)
            assertEquals("Android DEX File", presentation.displayLabel)
            assertTrue("Header" in presentation.tables.map { it.id })
        }

    @Test
    fun realWorkerParsesPcapAndPcapNgWithDistinctWorkerDerivedLabels(): Promise<Unit> =
        Promise { resolve, reject ->
            assertRealWorkerPresentation(minimalPcapBuffer(), "PCAP") { pcap ->
                assertEquals("pcap", pcap.format)
                assertEquals("PCAP Capture", pcap.displayLabel)
                assertTrue("Header" in pcap.tables.map { it.id })
            }.then(
                onFulfilled = {
                    assertRealWorkerPresentation(minimalPcapNgBuffer(), "PCAP-NG") { pcapNg ->
                        assertEquals("pcap", pcapNg.format)
                        assertEquals("PCAP-NG Capture", pcapNg.displayLabel)
                        assertTrue("Header" in pcapNg.tables.map { it.id })
                    }.then(
                        onFulfilled = { resolve(Unit) },
                        onRejected = reject,
                    )
                },
                onRejected = reject,
            )
        }

    @Test
    fun realWorkerParsesProtobufDescriptorWithGenericWorkerLabel(): Promise<Unit> =
        assertRealWorkerPresentation(protobufDescriptorSetBuffer(), "Protobuf descriptor") { presentation ->
            assertEquals("protobuf", presentation.format)
            assertEquals("Binary", presentation.displayLabel)
            assertTrue("Files" in presentation.tables.map { it.id })
        }

    @Test
    fun realWorkerJoinsComponentVersionSuffixToNames(): Promise<Unit> =
        assertRealWorkerPresentation(binaryBuffer(versionSuffixComponent()), "Component version suffix") { presentation ->
            val names = listOf("wasi:http/types@0.2.6", "a:b/c@1.0.0", "plain")
            val nodes = presentation.componentGraph?.nodes.orEmpty()
            for (kind in listOf("import", "export")) {
                val table = presentation.tables.single { it.id == if (kind == "import") "Imports" else "Exports" }
                assertEquals(names, table.records.map { it.values.first() })
                assertEquals(names, nodes.filter { it.kind == kind }.map { it.label })
            }
        }

    @Test
    fun realWorkerKeepsComponentWithBrokenImport(): Promise<Unit> =
        assertPartialComponent("I", PartialComponentSamples.IMPORTS) { presentation ->
            assertTable(presentation, "Imports", listOf("a"), prologue = "Some imports could not be read. See the Problems tab.")
            assertTable(presentation, "Exports", listOf("a2", "b2", "c2"))
            assertEquals(1, presentation.tables.single { it.id == "Modules" }.records.size)
            assertEquals(listOf("a", "a2", "b2", "c2"), entryLabels(presentation))
            assertSingleProblem(presentation, "ComponentImport", "import entry could not be decoded at offset 26")
            assertEquals(26, problemRecords(presentation).single().offset)
        }

    @Test
    fun realWorkerKeepsComponentWithBrokenExport(): Promise<Unit> =
        assertPartialComponent("E", PartialComponentSamples.EXPORTS) { presentation ->
            assertTable(presentation, "Exports", listOf("d"), prologue = "Some exports could not be read. See the Problems tab.")
            assertSingleProblem(presentation, "ComponentExport", "export entry could not be decoded at offset 17")
        }

    @Test
    fun realWorkerSaysThatNoImportIsReadable(): Promise<Unit> =
        assertPartialComponent("Z", PartialComponentSamples.NO_IMPORT_READABLE) { presentation ->
            assertTable(presentation, "Imports", emptyList(), empty = "No imports could be read. See the Problems tab.")
            assertSingleProblem(presentation, "ComponentImport", "import entry could not be decoded at offset 11")
        }

    /** The problem starts where the file ends, so its row has no bytes to select. */
    @Test
    fun realWorkerSendsNoRangeForProblemAtTheEndOfTheFile(): Promise<Unit> =
        assertPartialComponent("T", PartialComponentSamples.TRUNCATED) { presentation ->
            assertTable(presentation, "Imports", listOf("a"), prologue = "Some imports could not be read. See the Problems tab.")
            assertSingleProblem(presentation, "ComponentImport", "import entry could not be decoded at offset 17")
            val problem = problemRecords(presentation).single()
            assertEquals(null to null, problem.offset to problem.size)
        }

    @Test
    fun realWorkerLabelsNestedComponentWithBrokenExport(): Promise<Unit> =
        assertPartialComponent("N", PartialComponentSamples.NESTED) { presentation ->
            assertTable(presentation, "Imports", listOf("f"))
            assertTable(presentation, "Exports", listOf("f2", "i2"))
            assertTrue("exports incomplete" in presentation.componentGraph?.nodes.orEmpty().map { it.sublabel })
            assertNoProblems(presentation)
        }

    @Test
    fun realWorkerNamesNoRunnableExportNextToBrokenImport(): Promise<Unit> =
        assertPartialComponent("R", PartialComponentSamples.RUN_WITH_BROKEN_IMPORT) { presentation ->
            assertNull(presentation.toolbar.runnableExportName)
            assertTable(presentation, "Exports", listOf("wasi:cli/run@0.2.0", "g"))
            assertSingleProblem(presentation, "ComponentImport", "import entry could not be decoded at offset 11")
        }

    @Test
    fun realWorkerNamesWasiCliRunOfReadableComponent(): Promise<Unit> =
        assertPartialComponent("C", PartialComponentSamples.RUN_READABLE) { presentation ->
            assertEquals("wasi:cli/run", presentation.toolbar.runnableExportName)
            assertTable(presentation, "Imports", listOf("f"))
            assertTable(presentation, "Exports", listOf("wasi:cli/run@0.2.0", "g"))
            assertNoProblems(presentation)
        }

    @Test
    fun realWorkerNamesWasiCliRunNextToBrokenExport(): Promise<Unit> =
        assertPartialComponent("X", PartialComponentSamples.RUN_WITH_BROKEN_EXPORT) { presentation ->
            assertEquals("wasi:cli/run", presentation.toolbar.runnableExportName)
            assertTable(
                presentation, "Exports", listOf("wasi:cli/run@0.2.0"),
                prologue = "Some exports could not be read. See the Problems tab.",
            )
            assertSingleProblem(presentation, "ComponentExport", "export entry could not be decoded at offset 34")
        }

    @Test
    fun realWorkerNamesWasiCliRunNextToReadableImportAndBrokenExport(): Promise<Unit> =
        assertPartialComponent("Y", PartialComponentSamples.RUN_WITH_IMPORT_AND_BROKEN_EXPORT) { presentation ->
            assertEquals("wasi:cli/run", presentation.toolbar.runnableExportName)
            assertTable(presentation, "Imports", listOf("f"))
            assertSingleProblem(presentation, "ComponentExport", "export entry could not be decoded at offset 49")
        }

    @Test
    fun realWorkerSendsNoTextAndNoProblemsForReadableComponent(): Promise<Unit> =
        assertPartialComponent("S", PartialComponentSamples.SOUND) { presentation ->
            assertTable(presentation, "Imports", listOf("a", "b"))
            assertTable(presentation, "Exports", listOf("a2", "b2", "c2"))
            assertNoProblems(presentation)
        }

    @Test
    fun realWorkerGivesNoNumberAfterBrokenImport(): Promise<Unit> =
        assertPartialComponent("P", PartialComponentSamples.COMPONENT_IMPORT_AFTER_BROKEN) { presentation ->
            assertNestedNodes(
                presentation,
                listOf("unnumbered-component:0", "component @0000001c", "number unknown, 0 exports", 28, 8),
                listOf("unnumbered-component:1", "component @00000026", "number unknown, 0 exports", 38, 8),
            )
            assertEquals(emptyList(), graphEdges(presentation))
        }

    @Test
    fun realWorkerKeepsNumberBeforeBrokenAlias(): Promise<Unit> =
        assertPartialComponent("V", PartialComponentSamples.BROKEN_ALIAS_BETWEEN_COMPONENTS) { presentation ->
            assertNestedNodes(
                presentation,
                listOf("component:0", "component 0", "0 exports", 10, 8),
                listOf("unnumbered-component:1", "component @0000001d", "number unknown, 0 exports", 29, 8),
            )
            assertEquals(listOf(Triple("component:0", "instance:0", null)), graphEdges(presentation))
        }

    @Test
    fun realWorkerKeepsNumbersOfReadableComponent(): Promise<Unit> =
        assertPartialComponent("Q", PartialComponentSamples.COMPONENT_IMPORT_READABLE) { presentation ->
            assertNestedNodes(
                presentation,
                listOf("component:1", "component 1", "0 exports", 29, 8),
                listOf("component:2", "component 2", "0 exports", 39, 8),
            )
            assertEquals(
                listOf(
                    Triple("component:1", "instance:0", null),
                    Triple("component:1", "instance:0", "p"),
                    Triple("component:1", "export:0", null),
                ),
                graphEdges(presentation),
            )
        }

    @Test
    fun realWorkerParsesNativeElfFixtureWithExactWorkerDerivedLabelAndTables(): Promise<Unit> =
        assertFixtureWorkerPresentation("sample.elf", "ELF") { presentation ->
            assertEquals("elf", presentation.format)
            assertEquals("ELF64", presentation.displayLabel)
            assertTrue("Headers" in presentation.tables.map { it.id })
            assertTrue("Sections" in presentation.tables.map { it.id })
        }

    @Test
    fun realWorkerParsesStaticArchiveFixtureWithWorkerDerivedLabelAndTables(): Promise<Unit> =
        assertFixtureWorkerPresentation("sample.lib", "static archive") { presentation ->
            assertEquals("archive", presentation.format)
            assertEquals("Archive", presentation.displayLabel)
            assertTrue("Members" in presentation.tables.map { it.id })
        }

    @Test
    fun arrowAndParquetMagicStayGenericInTheWorker(): Promise<Unit> =
        Promise { resolve, reject ->
            assertRealWorkerPresentation(binaryBuffer("ARROW1".encodeToByteArray()), "Arrow magic") { arrow ->
                assertEquals("generic", arrow.format)
                assertEquals("Binary", arrow.displayLabel)
            }.then(
                onFulfilled = {
                    assertRealWorkerPresentation(binaryBuffer("PAR1".encodeToByteArray()), "Parquet magic") { parquet ->
                        assertEquals("generic", parquet.format)
                        assertEquals("Binary", parquet.displayLabel)
                    }.then(
                        onFulfilled = { resolve(Unit) },
                        onRejected = reject,
                    )
                },
                onRejected = reject,
            )
        }

    @Test
    fun rawRealWorkerRejectsMalformedWireRequestWithFixedSafeError(): Promise<Unit> =
        Promise { resolve, reject ->
            val worker = BrowserParserWorkerPort()
            val input = ArrayBuffer(1)
            var finished = false
            var guard = 0

            fun cleanup() {
                if (finished) return
                finished = true
                window.clearTimeout(guard)
                worker.clearHandlers()
                worker.terminate()
            }

            guard = window.setTimeout({
                cleanup()
                reject(Throwable("Raw malformed worker request did not answer within the browser-test deadline."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            worker.setHandlers(
                onMessage = { message ->
                    cleanup()
                    try {
                        assertEquals(PARSER_WORKER_PROTOCOL_VERSION, message.protocolVersion)
                        assertEquals("error", message.kind)
                        assertEquals("raw-malformed-request", message.requestId)
                        assertEquals("INVALID_REQUEST", message.code)
                        assertEquals("Parser worker request is invalid.", message.message)
                        assertEquals(0, input.byteLength)
                        resolve(Unit)
                    } catch (failure: Throwable) {
                        reject(failure)
                    }
                },
                onError = {
                    cleanup()
                    reject(Throwable("Raw malformed worker request raised a worker error."))
                },
                onMessageError = {
                    cleanup()
                    reject(Throwable("Raw malformed worker response could not be decoded."))
                },
            )

            val request = js("({})")
            request.protocolVersion = PARSER_WORKER_PROTOCOL_VERSION
            request.kind = "malformed-kind"
            request.requestId = "raw-malformed-request"
            request.buffer = input
            worker.postParse(request, input)
        }

    @Test
    fun rawRealWorkerBoundsTheErrorForAnOversizedRequestId(): Promise<Unit> =
        Promise { resolve, reject ->
            val worker = BrowserParserWorkerPort()
            val input = ArrayBuffer(1)
            var finished = false
            var guard = 0

            fun cleanup() {
                if (finished) return
                finished = true
                window.clearTimeout(guard)
                worker.clearHandlers()
                worker.terminate()
            }

            guard = window.setTimeout({
                cleanup()
                reject(Throwable("Raw oversized request-ID worker request did not answer within the browser-test deadline."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            worker.setHandlers(
                onMessage = { message ->
                    cleanup()
                    try {
                        assertEquals(PARSER_WORKER_PROTOCOL_VERSION, message.protocolVersion)
                        assertEquals("error", message.kind)
                        assertEquals("", message.requestId)
                        assertEquals("INVALID_REQUEST", message.code)
                        assertEquals("Parser worker request is invalid.", message.message)
                        assertTrue(utf8WireBytes(message) <= MAX_PARSER_WORKER_WIRE_BYTES)
                        resolve(Unit)
                    } catch (failure: Throwable) {
                        reject(failure)
                    }
                },
                onError = {
                    cleanup()
                    reject(Throwable("Raw oversized request-ID worker request raised a worker error."))
                },
                onMessageError = {
                    cleanup()
                    reject(Throwable("Raw oversized request-ID worker response could not be decoded."))
                },
            )

            val request = js("({})")
            request.protocolVersion = PARSER_WORKER_PROTOCOL_VERSION
            request.kind = "parse"
            request.requestId = "x".repeat(MAX_PARSER_WORKER_REQUEST_ID_CHARS + 1)
            request.buffer = input
            worker.postParse(request, input)
        }

    @Test
    fun rawRealWorkerRejectsOversizedAndNonStringFileNames(): Promise<Unit> =
        Promise { resolve, reject ->
            rawWorkerRejectsInvalidFileName("x".repeat(MAX_PARSER_WORKER_FILE_NAME_CHARS + 1)).then(
                onFulfilled = {
                    rawWorkerRejectsInvalidFileName(42).then(
                        onFulfilled = { resolve(Unit) },
                        onRejected = reject,
                    )
                },
                onRejected = reject,
            )
        }

    @Test
    fun nonresponsiveWorkerTimesOutByTerminationAndNextRealWorkerRecovers(): Promise<Unit> =
        Promise { resolve, reject ->
            val blob = js("new Blob(['self.onmessage = function () {}'], { type: 'text/javascript' })")
            val workerUrl = window.asDynamic().URL.createObjectURL(blob).unsafeCast<String>()
            val nonresponsiveWorker = TrackingParserWorkerPort(BrowserParserWorkerPort(workerUrl))
            val workers = ArrayDeque<ParserWorkerFactory>().apply {
                add(ParserWorkerFactory { nonresponsiveWorker })
                add(browserParserWorkerFactory)
            }
            val startedAt = window.performance.now()
            var timeoutOvershootMs = -1.0
            var controller: ParserWorkerController? = null
            val guard = window.setTimeout({
                controller?.dispose()
                window.asDynamic().URL.revokeObjectURL(workerUrl)
                reject(Throwable("Timeout recovery test exceeded its browser-test deadline."))
            }, REAL_WORKER_TEST_TIMEOUT_MS)
            controller = ParserWorkerController(
                workerFactory = ParserWorkerFactory { workers.removeFirst().create() },
                scheduler = browserParserWorkerScheduler,
                onStateChanged = { state ->
                    when (state) {
                        ParserWorkerState.TimedOut -> {
                            timeoutOvershootMs = window.performance.now() - startedAt - 25.0
                            controller?.parse(additionFixtureBuffer(), 5_000)
                        }
                        is ParserWorkerState.Parsed -> {
                            window.clearTimeout(guard)
                            window.asDynamic().URL.revokeObjectURL(workerUrl)
                            try {
                                assertTrue(timeoutOvershootMs >= 0.0)
                                assertEquals(1, nonresponsiveWorker.terminateCalls)
                                assertEquals(55, state.summary.inputBytes)
                                resolve(Unit)
                            } catch (failure: Throwable) {
                                reject(failure)
                            }
                        }
                        is ParserWorkerState.Failed -> {
                            window.clearTimeout(guard)
                            window.asDynamic().URL.revokeObjectURL(workerUrl)
                            reject(Throwable("Timeout recovery failed: ${state.code}: ${state.message}"))
                        }
                        else -> Unit
                    }
                },
            )
            controller.parse(ArrayBuffer(1), 25)
        }
}

internal fun additionFixtureBuffer(): ArrayBuffer {
    val bytes = intArrayOf(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02,
        0x60, 0x01, 0x7f, 0x00, 0x60, 0x00, 0x00, 0x02, 0x0f, 0x01, 0x07,
        0x63, 0x6f, 0x6e, 0x73, 0x6f, 0x6c, 0x65, 0x03, 0x6c, 0x6f, 0x67,
        0x00, 0x00, 0x03, 0x02, 0x01, 0x01, 0x08, 0x01, 0x01, 0x0a, 0x0b,
        0x01, 0x09, 0x00, 0x41, 0x0a, 0x41, 0x03, 0x6a, 0x10, 0x00, 0x0b,
    )
    return Uint8Array(bytes.map(Int::toDouble).toTypedArray()).buffer
}

private fun apkFixtureBuffer(): ArrayBuffer {
    val output = mutableListOf<Byte>()
    val name = "classes.dex".encodeToByteArray()
    val data = byteArrayOf(0)

    fun u2(value: Int) {
        output += (value and 0xff).toByte()
        output += ((value ushr 8) and 0xff).toByte()
    }
    fun u4(value: Int) {
        output += (value and 0xff).toByte()
        output += ((value ushr 8) and 0xff).toByte()
        output += ((value ushr 16) and 0xff).toByte()
        output += ((value ushr 24) and 0xff).toByte()
    }
    fun bytes(value: ByteArray) {
        value.forEach(output::add)
    }

    u4(0x04034B50)
    u2(20); u2(0); u2(0); u2(0); u2(0)
    u4(0); u4(data.size); u4(data.size)
    u2(name.size); u2(0)
    bytes(name); bytes(data)

    val centralDirectoryOffset = output.size
    u4(0x02014B50)
    u2(20); u2(20); u2(0); u2(0); u2(0); u2(0)
    u4(0); u4(data.size); u4(data.size)
    u2(name.size); u2(0); u2(0); u2(0); u2(0); u4(0); u4(0)
    bytes(name)

    val centralDirectorySize = output.size - centralDirectoryOffset
    u4(0x06054B50)
    u2(0); u2(0); u2(1); u2(1)
    u4(centralDirectorySize); u4(centralDirectoryOffset); u2(0)

    return Uint8Array(output.map { it.toInt().and(0xff).toDouble() }.toTypedArray()).buffer
}

private fun assertRealWorkerPresentation(
    input: ArrayBuffer,
    description: String,
    fileName: String? = null,
    assertion: (ParserWorkerPresentation) -> Unit,
): Promise<Unit> = Promise { resolve, reject ->
    var controller: ParserWorkerController? = null
    val guard = window.setTimeout({
        controller?.dispose()
        reject(Throwable("$description parser worker did not answer within the browser-test deadline."))
    }, REAL_WORKER_TEST_TIMEOUT_MS)
    controller = ParserWorkerController(
        workerFactory = browserParserWorkerFactory,
        scheduler = browserParserWorkerScheduler,
        onStateChanged = { state ->
            when (state) {
                is ParserWorkerState.Parsed -> {
                    window.clearTimeout(guard)
                    try {
                        assertion(state.presentation)
                        resolve(Unit)
                    } catch (failure: Throwable) {
                        reject(failure)
                    }
                }
                is ParserWorkerState.Failed -> {
                    window.clearTimeout(guard)
                    reject(Throwable("$description worker input failed: ${state.code}: ${state.message}"))
                }
                ParserWorkerState.TimedOut -> {
                    window.clearTimeout(guard)
                    reject(Throwable("$description parser worker timed out."))
                }
                else -> Unit
            }
        },
    )
    controller.parse(input, 5_000, fileName)
}

/**
 * Sends [bytes] to the real worker. Whatever the sample, its answer must agree with the tables which the other
 * products build from the same bytes: rows, texts, counts and problem messages.
 */
private fun assertPartialComponent(
    sample: String,
    bytes: ByteArray,
    assertion: (ParserWorkerPresentation) -> Unit,
): Promise<Unit> = assertRealWorkerPresentation(binaryBuffer(bytes), "Component $sample") { presentation ->
    assertEquals("wasm_component", presentation.format)
    assertion(presentation)
    assertAgreesWithSharedTables(presentation, bytes)
}

private fun assertAgreesWithSharedTables(presentation: ParserWorkerPresentation, bytes: ByteArray) {
    val provider = WasmComponentBinaryProvider(bytes.toCommonByteBuffer())
    val shared = TableTabsProviderRegistry.providers.flatMap { it.tableTabs(provider, TableTabsContext()) }.associateBy { it.name }
    fun cells(tab: TableTabDescriptor?, column: String): List<String> {
        if (tab == null) return emptyList()
        val cell = tab.columns.single { it.name == column }.cellProvider
        return List(tab.rowCount) { cell(it).representation }
    }

    for (name in listOf("Imports", "Exports")) {
        val table = presentation.tables.singleOrNull { it.id == name }
        val tab = shared[name]
        assertEquals(cells(tab, "Name"), table?.records.orEmpty().map { it.values.first() }, "$name rows")
        assertEquals(tab?.prologueText, table?.prologueText, "$name text above the rows")
        assertEquals(tab?.emptyMessage, table?.emptyMessage, "$name text without rows")
    }
    assertEquals(shared["Imports"]?.rowCount ?: 0, presentation.summary.importCount)
    assertEquals(shared["Exports"]?.rowCount ?: 0, presentation.summary.exportCount)
    assertEquals(cells(shared["Problems"], "Message"), problemRecords(presentation).map { it.values.last() })
}

private fun assertTable(
    presentation: ParserWorkerPresentation,
    id: String,
    names: List<String>,
    prologue: String? = null,
    empty: String? = null,
) {
    val table = presentation.tables.single { it.id == id }
    assertEquals(names, table.records.map { it.values.first() }, "$id rows")
    assertEquals(prologue, table.prologueText, "$id text above the rows")
    assertEquals(empty, table.emptyMessage, "$id text without rows")
}

private fun assertSingleProblem(presentation: ParserWorkerPresentation, location: String, message: String) {
    val table = presentation.tables.single { it.id == "Problems" }
    assertEquals(listOf("Severity", "Kind", "Location", "Message"), table.columns)
    assertEquals(listOf(location to message), table.records.map { it.values[2] to it.values[3] })
    assertEquals(listOf(message), presentation.diagnostics.map { it.message })
    assertTrue("diagnostics" in presentation.capabilities)
}

private fun assertNoProblems(presentation: ParserWorkerPresentation) {
    assertTrue(problemRecords(presentation).isEmpty())
    assertTrue(presentation.tables.none { it.id == "Problems" })
    assertTrue(presentation.diagnostics.isEmpty())
    assertFalse("diagnostics" in presentation.capabilities)
}

private fun problemRecords(presentation: ParserWorkerPresentation): List<ParserWorkerRecord> =
    presentation.tables.singleOrNull { it.id == "Problems" }?.records.orEmpty()

private fun entryLabels(presentation: ParserWorkerPresentation): List<String> =
    presentation.componentGraph?.nodes.orEmpty().filter { it.kind == "import" || it.kind == "export" }.map { it.label }

/** Each of [expected] is the id, label, second line, offset and size of a nested component. */
private fun assertNestedNodes(presentation: ParserWorkerPresentation, vararg expected: List<Any?>) {
    val nodes = presentation.componentGraph?.nodes.orEmpty().filter { it.kind == "nested_component" }
    assertEquals(expected.toList(), nodes.map { listOf(it.id, it.label, it.sublabel, it.offset, it.size) })
}

private fun graphEdges(presentation: ParserWorkerPresentation): List<Triple<String, String, String?>> =
    presentation.componentGraph?.edges.orEmpty().map { Triple(it.fromId, it.toId, it.label) }

private fun assertFixtureWorkerPresentation(
    fixtureName: String,
    description: String,
    assertion: (ParserWorkerPresentation) -> Unit,
): Promise<Unit> = Promise { resolve, reject ->
    window.fetch("/kotlin/parser-worker-fixtures/$fixtureName", js("({})").unsafeCast<RequestInit>()).then(
        onFulfilled = { fixture ->
            if (!fixture.ok) {
                reject(Throwable("Could not fetch the $description parser-worker fixture."))
                return@then
            }
            fixture.arrayBuffer().then(
                onFulfilled = { input ->
                    assertRealWorkerPresentation(input, description, fixtureName, assertion).then(
                        onFulfilled = { resolve(Unit) },
                        onRejected = reject,
                    )
                },
                onRejected = reject,
            )
        },
        onRejected = reject,
    )
}

/**
 * A component importing and exporting the instances `wasi:http/types@0.2` with version-suffix `.6`,
 * `a:b/c@1.0.0` and `plain`.
 * ```
 * externname ::= 0x00 len name | 0x02 len name 0x01 (0x01 len version-suffix)
 * import     ::= externname 0x05 0x00           (instance (type 0))
 * export     ::= externname 0x05 0x00 0x00      (instance 0), no extern type
 * ```
 */
private fun versionSuffixComponent(): ByteArray {
    fun name(value: String) = byteArrayOf(value.length.toByte()) + value.encodeToByteArray()
    val names = listOf(
        byteArrayOf(0x02) + name("wasi:http/types@0.2") + byteArrayOf(0x01, 0x01) + name(".6"),
        byteArrayOf(0x00) + name("a:b/c@1.0.0"),
        byteArrayOf(0x00) + name("plain"),
    )
    fun section(id: Int, vararg tail: Byte): ByteArray {
        val content = names.fold(byteArrayOf(names.size.toByte())) { bytes, name -> bytes + name + tail }
        return byteArrayOf(id.toByte(), content.size.toByte()) + content
    }
    return byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x0D, 0x00, 0x01, 0x00) + section(10, 0x05, 0x00) + section(11, 0x05, 0x00, 0x00)
}

private fun minimalClassFileBuffer(): ArrayBuffer = binaryBuffer(
    byteArrayOf(
        0xca.toByte(), 0xfe.toByte(), 0xba.toByte(), 0xbe.toByte(),
        0x00, 0x00, 0x00, 0x34, 0x00, 0x05,
        0x01, 0x00, 0x06, 0x48, 0x65, 0x78, 0x61, 0x6e, 0x61,
        0x07, 0x00, 0x01,
        0x01, 0x00, 0x10, 0x6a, 0x61, 0x76, 0x61, 0x2f, 0x6c, 0x61, 0x6e, 0x67, 0x2f, 0x4f, 0x62, 0x6a, 0x65, 0x63, 0x74,
        0x07, 0x00, 0x03,
        0x00, 0x21, 0x00, 0x02, 0x00, 0x04,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    ),
)

/**
 * A `.resources` file holding one string, `Greeting` = `Hi`, laid out as `ResourceWriter` writes it:
 * ResourceManager header, reader header padded to 8 bytes, one hash and name offset, the data
 * section offset, the UTF-16 name with its value offset, then the type-coded value.
 */
private fun minimalResourcesBuffer(): ArrayBuffer = binaryBuffer(minimalResourcesBytes())

private fun minimalResourcesBytes(): ByteArray {
    val out = ArrayList<Byte>()
    fun u32(value: Int) = repeat(4) { out += (value ushr (8 * it)).toByte() }
    fun string(value: String) = value.encodeToByteArray().let { out += it.size.toByte(); out += it.toList() }
    u32(0xBEEFCACE.toInt()); u32(1)
    val readerType = "System.Resources.ResourceReader, mscorlib"
    val setType = "System.Resources.RuntimeResourceSet"
    u32(2 + readerType.length + setType.length)
    string(readerType); string(setType)
    u32(2); u32(1); u32(0) // version, one resource, no user types
    while (out.size % 8 != 0) out += 'P'.code.toByte()
    u32(0x12345678) // name hash
    u32(0) // name offset in the name section
    val name = "Greeting"
    val nameEntrySize = 1 + name.length * 2 + 4
    u32(out.size + 4 + nameEntrySize) // data section offset, absolute
    out += (name.length * 2).toByte()
    name.forEach { out += it.code.toByte(); out += 0 }
    u32(0) // value offset in the data section
    out += 1 // ResourceTypeCode.String
    string("Hi")
    return out.toByteArray()
}

private fun minimalDexBuffer(): ArrayBuffer {
    val bytes = ByteArray(112)
    bytes[0] = 'd'.code.toByte(); bytes[1] = 'e'.code.toByte(); bytes[2] = 'x'.code.toByte(); bytes[3] = '\n'.code.toByte()
    bytes[4] = '0'.code.toByte(); bytes[5] = '3'.code.toByte(); bytes[6] = '5'.code.toByte()
    putU32Le(bytes, 32, 112)
    putU32Le(bytes, 36, 112)
    putU32Le(bytes, 40, 0x12345678)
    return binaryBuffer(bytes)
}

private fun minimalPcapBuffer(): ArrayBuffer {
    val bytes = ByteArray(24)
    bytes[0] = 0xd4.toByte(); bytes[1] = 0xc3.toByte(); bytes[2] = 0xb2.toByte(); bytes[3] = 0xa1.toByte()
    bytes[4] = 2; bytes[6] = 4
    putU32Le(bytes, 16, 65_535)
    putU32Le(bytes, 20, 1)
    return binaryBuffer(bytes)
}

private fun minimalPcapNgBuffer(): ArrayBuffer {
    val sectionHeader = ByteArray(28)
    sectionHeader[0] = 0x0a; sectionHeader[1] = 0x0d; sectionHeader[2] = 0x0d; sectionHeader[3] = 0x0a
    putU32Le(sectionHeader, 4, 28)
    sectionHeader[8] = 0x4d; sectionHeader[9] = 0x3c; sectionHeader[10] = 0x2b; sectionHeader[11] = 0x1a
    sectionHeader[12] = 1
    for (index in 16..23) sectionHeader[index] = 0xff.toByte()
    putU32Le(sectionHeader, 24, 28)

    val interfaceDescription = ByteArray(20)
    putU32Le(interfaceDescription, 0, 1)
    putU32Le(interfaceDescription, 4, 20)
    interfaceDescription[8] = 1
    putU32Le(interfaceDescription, 12, 65_535)
    putU32Le(interfaceDescription, 16, 20)
    return binaryBuffer(sectionHeader + interfaceDescription)
}

private fun protobufDescriptorSetBuffer(): ArrayBuffer = binaryBuffer(
    byteArrayOf(0x0a, 12, 0x0a, 10) + "test.proto".encodeToByteArray(),
)

private fun putU32Le(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = value.toByte()
    bytes[offset + 1] = (value ushr 8).toByte()
    bytes[offset + 2] = (value ushr 16).toByte()
    bytes[offset + 3] = (value ushr 24).toByte()
}

private fun binaryBuffer(bytes: ByteArray): ArrayBuffer =
    Uint8Array(bytes.map { byte -> (byte.toInt() and 0xff).toDouble() }.toTypedArray()).buffer

private fun rawWorkerRejectsInvalidFileName(fileName: dynamic): Promise<Unit> =
    Promise { resolve, reject ->
        val worker = BrowserParserWorkerPort()
        val input = ArrayBuffer(1)
        var finished = false
        var guard = 0

        fun cleanup() {
            if (finished) return
            finished = true
            window.clearTimeout(guard)
            worker.clearHandlers()
            worker.terminate()
        }

        guard = window.setTimeout({
            cleanup()
            reject(Throwable("Raw invalid file-name worker request did not answer within the browser-test deadline."))
        }, REAL_WORKER_TEST_TIMEOUT_MS)
        worker.setHandlers(
            onMessage = { message ->
                cleanup()
                try {
                    assertEquals(PARSER_WORKER_PROTOCOL_VERSION, message.protocolVersion)
                    assertEquals("error", message.kind)
                    assertEquals("raw-invalid-file-name", message.requestId)
                    assertEquals("INVALID_REQUEST", message.code)
                    assertEquals("Parser worker request is invalid.", message.message)
                    resolve(Unit)
                } catch (failure: Throwable) {
                    reject(failure)
                }
            },
            onError = {
                cleanup()
                reject(Throwable("Raw invalid file-name worker request raised a worker error."))
            },
            onMessageError = {
                cleanup()
                reject(Throwable("Raw invalid file-name worker response could not be decoded."))
            },
        )

        val request = js("({})")
        request.protocolVersion = PARSER_WORKER_PROTOCOL_VERSION
        request.kind = "parse"
        request.requestId = "raw-invalid-file-name"
        request.fileName = fileName
        request.buffer = input
        worker.postParse(request, input)
    }

internal class TrackingParserWorkerPort(
    private val delegate: ParserWorkerPort,
) : ParserWorkerPort by delegate {
    var terminateCalls: Int = 0
        private set

    override fun terminate() {
        terminateCalls++
        delegate.terminate()
    }
}
