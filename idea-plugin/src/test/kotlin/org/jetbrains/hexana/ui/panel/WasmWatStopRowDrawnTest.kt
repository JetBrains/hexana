package org.jetbrains.hexana.ui.panel

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.ROW
import org.jetbrains.hexana.ui.panel.WatStopScenario.Companion.VIEWPORT
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The scenario of [WasmWatStopRowTest] with the real `LazyColumn`. See [newDrawnScene] for where it is skipped.
 */
class WasmWatStopRowDrawnTest {

    @Test
    fun smallFunction_scrollsInsideItsItem() = assertRowIsShown(nops = 100, hasItemPerRow = false)

    @Test
    fun bigFunction_scrollsToItsRow() = assertRowIsShown(nops = 1_000, hasItemPerRow = true)

    private fun assertRowIsShown(nops: Int, hasItemPerRow: Boolean) {
        val scenario = WatStopScenario(nops, hasItemPerRow)
        val listState = LazyListState()
        val scene = newDrawnScene(this, 100, VIEWPORT, scenario.uiThread)
        try {
            scene.setContent {
                LazyColumn(Modifier.fillMaxSize(), state = listState) {
                    for ((key, rows) in scenario.items()) {
                        item(key = key) { Box(Modifier.fillMaxWidth().height((rows * ROW).dp)) }
                    }
                }
            }
            scenario.assertRowIsShown(LazyWatList(listState)) { scene.render(it * 16_000_000L).close() }
        } finally {
            scene.close()
        }
    }
}

/** Tells a native library that cannot be loaded here from a real failure. */
internal class NativeLibraryFailure {
    private var first: UnsatisfiedLinkError? = null

    /**
     * The [UnsatisfiedLinkError] behind [e], or `null` if there is none. After the first one, a [NoClassDefFoundError]
     * for a class that could not be initialized belongs to it too. One for a class that does not exist is a real failure.
     */
    @Synchronized
    fun missingBecauseOf(e: Throwable): UnsatisfiedLinkError? {
        val found = generateSequence(e) { it.cause }.filterIsInstance<UnsatisfiedLinkError>().firstOrNull()
        if (found != null && first == null) first = found
        return found ?: first.takeIf { e is NoClassDefFoundError && e.message.orEmpty().startsWith("Could not initialize class") }
    }
}

class NativeLibraryFailureTest {
    private val failure = NativeLibraryFailure()
    private val libraryMissing = UnsatisfiedLinkError("libGL.so.1: cannot open shared object file")

    @Test
    fun missingLibrary_isFoundInTheCauses() {
        assertSame(libraryMissing, failure.missingBecauseOf(libraryMissing))
        assertSame(libraryMissing, NativeLibraryFailure().missingBecauseOf(ExceptionInInitializerError(libraryMissing)))
    }

    @Test
    fun laterAttempt_belongsToTheFirstOne() {
        failure.missingBecauseOf(ExceptionInInitializerError(libraryMissing))
        assertSame(libraryMissing, failure.missingBecauseOf(NoClassDefFoundError("Could not initialize class org.jetbrains.skia.Surface")))
    }

    /** For example a class that is missing on the test classpath. */
    @Test
    fun otherLinkageErrors_areFailures() {
        assertNull(failure.missingBecauseOf(NoClassDefFoundError("org/jetbrains/skia/Surface")))
        assertNull(failure.missingBecauseOf(ExceptionInInitializerError(IllegalStateException("org.jetbrains.skiko is broken"))))

        failure.missingBecauseOf(libraryMissing)
        assertNull(failure.missingBecauseOf(NoSuchMethodError("org.jetbrains.skiko.SkiaLayer.draw()")))
        assertNull(failure.missingBecauseOf(NoClassDefFoundError("org/jetbrains/skia/Surface")))
    }
}
