package org.jetbrains.hexana.run

import com.intellij.execution.PsiLocation
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.ConfigurationFromContext
import com.intellij.execution.actions.RunConfigurationProducer
import com.intellij.openapi.application.runWriteAction
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.hexana.ui.PartialComponentSamples

/** The toolbar asks the producer about the open file; the platform logs an exception from it as a plugin error. */
class WasmRunConfigurationProducerTest : BasePlatformTestCase() {

    fun testComponentWithUnreadableImportHasNoConfigurationAndNoError() {
        assertNull(configurationFor("I.wasm", PartialComponentSamples.IMPORTS))
        assertNull(configurationFor("T.wasm", PartialComponentSamples.TRUNCATED))
    }

    fun testReadableComponentHasConfiguration() {
        val configuration = configurationFor("S.wasm", PartialComponentSamples.SOUND)?.configuration as? WasmRunConfiguration
        assertEquals("S", configuration?.name)
    }

    private fun configurationFor(name: String, bytes: ByteArray): ConfigurationFromContext? {
        val file = myFixture.tempDirFixture.createFile(name)
        runWriteAction { file.setBinaryContent(bytes) }
        val psiFile = checkNotNull(psiManager.findFile(file)) { "no PSI for $name" }
        val context = ConfigurationContext.createEmptyContextForLocation(PsiLocation.fromPsiElement(psiFile)!!)
        return RunConfigurationProducer.getInstance(WasmRunConfigurationProducer::class.java).createConfigurationFromContext(context)
    }
}
