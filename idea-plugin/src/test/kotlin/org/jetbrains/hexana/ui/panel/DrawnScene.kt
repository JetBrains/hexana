package org.jetbrains.hexana.ui.panel

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import org.junit.AssumptionViolatedException
import kotlin.coroutines.CoroutineContext

/** One for all tests of a JVM, in any class, because only the first attempt to draw fails with the cause. */
private val nativeLibrary = NativeLibraryFailure()

/**
 * The scene that [test] draws in. Every test that draws must get it here: where skiko cannot load its native library, for
 * example on Linux without OpenGL, the test is skipped.
 */
internal fun newDrawnScene(test: Any, width: Int, height: Int, uiThread: CoroutineContext): ImageComposeScene = try {
    ImageComposeScene(width, height, Density(1f), uiThread)
} catch (e: LinkageError) {
    val missing = nativeLibrary.missingBecauseOf(e) ?: throw e
    val reason = "skiko cannot load its native library, so nothing can be drawn: $missing"
    println("[${test.javaClass.simpleName}] SKIPPED: $reason")
    throw AssumptionViolatedException(reason, e)
}
