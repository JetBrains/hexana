package org.jetbrains.hexana.run

import com.intellij.openapi.editor.EditorFactory
import com.intellij.testFramework.PlatformTestUtil

/**
 * For the `tearDown` of a test that started a debug session. The session opened a Debug tab whose console and watch
 * editors are created asynchronously (the split debugger builds the tab in a coroutine), sometimes after the session
 * already stopped. One pass over the event queue is not enough on a loaded CI agent, so keep dispatching and releasing
 * until no editor has appeared for [EDITORS_QUIET_MS], then let the light fixture run its leaked-editor check.
 */
internal fun releaseEditorsUntilQuiet() {
    val factory = EditorFactory.getInstance()
    val deadline = System.currentTimeMillis() + EDITORS_DEADLINE_MS
    var quietSince = System.currentTimeMillis()
    while (System.currentTimeMillis() < deadline) {
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val editors = factory.allEditors
        if (editors.isNotEmpty()) {
            editors.forEach(factory::releaseEditor)
            quietSince = System.currentTimeMillis()
        } else if (System.currentTimeMillis() - quietSince >= EDITORS_QUIET_MS) {
            return
        }
        Thread.sleep(20)
    }
}

private const val EDITORS_QUIET_MS = 1_000L
private const val EDITORS_DEADLINE_MS = 15_000L
