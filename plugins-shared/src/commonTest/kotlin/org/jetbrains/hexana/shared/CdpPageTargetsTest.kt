package org.jetbrains.hexana.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class CdpPageTargetsTest {

    private val json = """
        [
          {"id": "A", "type": "page", "title": "Wasm demo", "url": "http://localhost:8080/demo.html",
           "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/A"},
          {"id": "B", "type": "service_worker", "title": "sw", "url": "http://localhost:8080/sw.js",
           "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/B"},
          {"id": "C", "type": "page", "title": "New Tab", "url": "chrome://newtab/",
           "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/C"},
          {"id": "D", "type": "page", "title": "", "url": "https://example.com/app",
           "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/D"},
          {"id": "E", "type": "page", "title": "Held by DevTools", "url": "https://example.com/other"},
          {"id": "F", "type": "iframe", "title": "frame", "url": "https://ads.example/",
           "webSocketDebuggerUrl": "ws://127.0.0.1:9222/devtools/page/F"}
        ]
    """.trimIndent()

    @Test
    fun keepsDebuggableNonInternalPagesInBrowserOrder() {
        val pages = CdpPageTargets.debuggablePages(json)
        assertEquals(listOf("A", "D"), pages.map { it.id })
        assertEquals("Wasm demo", pages[0].label)
        assertEquals("https://example.com/app", pages[1].label)
        assertEquals("ws://127.0.0.1:9222/devtools/page/D", pages[1].webSocketDebuggerUrl)
    }

    @Test
    fun internalPagesAreKeptWhenNothingElseIsOpen() {
        val only = """[{"id":"C","type":"page","title":"New Tab","url":"chrome://newtab/","webSocketDebuggerUrl":"ws://x/C"}]"""
        assertEquals(listOf("C"), CdpPageTargets.debuggablePages(only).map { it.id })
    }

    @Test
    fun malformedBodiesYieldNoPages() {
        assertEquals(emptyList(), CdpPageTargets.debuggablePages(""))
        assertEquals(emptyList(), CdpPageTargets.debuggablePages("""{"type":"page"}"""))
        assertEquals(emptyList(), CdpPageTargets.debuggablePages("""[1, "x", {"type": 3}]"""))
    }

    @Test
    fun matchesUrlOrTitleCaseInsensitively() {
        val pages = CdpPageTargets.debuggablePages(json)
        assertEquals(listOf("A"), CdpPageTargets.matchingPages(pages, "LOCALHOST:8080").map { it.id })
        assertEquals(listOf("A"), CdpPageTargets.matchingPages(pages, "wasm demo").map { it.id })
        assertEquals(listOf("A", "D"), CdpPageTargets.matchingPages(pages, "  ").map { it.id })
        assertEquals(emptyList(), CdpPageTargets.matchingPages(pages, "nothing"))
    }
}
