package org.jetbrains.hexana.run

import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.isFile
import com.intellij.psi.PsiElement
import org.jetbrains.hexana.toCommonByteBuffer

class WasmRunConfigurationProducer : LazyRunConfigurationProducer<WasmRunConfiguration>() {

    override fun getConfigurationFactory() =
        ConfigurationTypeUtil.findConfigurationType(WasmRunConfigurationType::class.java)
            .configurationFactories
            .first { it is WasmConfigurationFactory }

    override fun isConfigurationFromContext(
        configuration: WasmRunConfiguration,
        context: ConfigurationContext,
    ): Boolean {
        val file = context.location?.virtualFile ?: return false
        return file.extension == "wasm" && configuration.wasmFilePath == file.path
    }

    override fun setupConfigurationFromContext(
        configuration: WasmRunConfiguration,
        context: ConfigurationContext,
        sourceElement: Ref<PsiElement>,
    ): Boolean {
        val file = context.location?.virtualFile ?: return false
        if (file.extension != "wasm" || !file.isFile) return false
        val project = context.project
        configuration.wasmFilePath = file.path
        configuration.name = file.nameWithoutExtension
        configuration.workingDirectory = file.parent?.path ?: ""
        val resolved = try {
            file.toCommonByteBuffer()
                ?.let { WasmDependencyResolver.resolveDependencies(it, project, excludeFile = file).resolved }
                ?: emptyMap()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: Exception) {
            // Dependencies are never resolved from a part of a list, so there is no configuration, as before.
            // The platform asks on toolbar updates and would report the exception as a plugin error.
            return false
        }
        configuration.dependencies = resolved.map { (name, path) -> "$name=$path" }
        return true
    }
}
