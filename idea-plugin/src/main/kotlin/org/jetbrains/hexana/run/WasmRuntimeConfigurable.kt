package org.jetbrains.hexana.run

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.DslConfigurableBase
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.emptyText
import com.intellij.openapi.util.NlsContexts
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.toNonNullableProperty
import org.jetbrains.annotations.NonNls
import org.jetbrains.hexana.HexanaBundle
import org.jetbrains.hexana.wasisdk.WasiSdkInstallResult
import org.jetbrains.hexana.wasisdk.WasiSdkOffer
import org.jetbrains.hexana.wasisdk.WasiSdkStorage
import java.util.concurrent.CompletableFuture
import javax.swing.DefaultComboBoxModel
import javax.swing.JEditorPane
import javax.swing.JList
import javax.swing.event.DocumentEvent

/**
 * Settings page shown under **Build, Execution, Deployment | WebAssembly**.
 *
 * Lets the user configure default executable paths for Wasmtime,
 * WAMR (iwasm), and LLDB. These defaults are inherited by
 * [WasmRunConfiguration] instances when their per-configuration
 * path fields are left blank.
 */
class WasmRuntimeConfigurable : DslConfigurableBase(), SearchableConfigurable {

    /**
     * Sealed type for the wasi-sdk selector combo items.
     * [DownloadAction] is an action item -- selecting it triggers a dialog
     * and the selection is immediately reverted to the previous item.
     */
    internal sealed interface WasiSdkItem {
        /** An installed wasi-sdk version. */
        data class Installed(val version: Int, val path: String) : WasiSdkItem
        /** The chosen version while its LLDB is not on disk. */
        data class Missing(val version: Int) : WasiSdkItem
        /** No wasi-sdk is used. */
        object None : WasiSdkItem
        /** Action item -- triggers the version chooser dialog. */
        object DownloadAction : WasiSdkItem
    }

    /** Opens the download dialog. Replaced in tests. */
    internal var showDownloadDialog: (Project?, (WasiSdkInstallResult) -> Unit) -> Unit =
        { project, onInstalled -> WasiSdkOffer.showVersionChooserDialog(project, onInstalled) }

    /** The search for the default LLDB of the last created panel. Done once its answer is on the page. */
    private var lastDefaultLldb = CompletableFuture<String?>()

    /** Whether the search of the last created panel has ended. */
    internal val isDefaultLldbKnown: Boolean get() = lastDefaultLldb.isDone

    override fun createPanel(): DialogPanel {
        val settings = WasmRuntimeSettings.getInstance()
        val sdkStorage = WasiSdkStorage.getInstance()

        // Built once; onReset/onApply/onIsModified reference it via closure.
        val wasiSdk = WasiSdkChoice(sdkStorage)
        // Looked up once per opening of the page.
        val defaultLldb = CompletableFuture<String?>().also { lastDefaultLldb = it }

        return panel {
            group(HexanaBundle.message("wasm.runtime.settings.group.runtimes")) {
                row(HexanaBundle.message("wasm.runtime.settings.default.engine")) {
                    val items = listOf(WasmRuntimeSettings.ASK_EVERY_TIME) + WasmEngine.entries.map { it.name }
                    val renderer = SimpleListCellRenderer.create<String> { label, value, _ ->
                        label.text = if (value == WasmRuntimeSettings.ASK_EVERY_TIME)
                            HexanaBundle.message("wasm.runtime.settings.default.engine.ask")
                        else
                            WasmEngine.fromString(value).displayName
                    }
                    comboBox(items, renderer)
                        .bindItem(
                            getter = { settings.defaultEngineInUi ?: WasmRuntimeSettings.ASK_EVERY_TIME },
                            setter = { settings.defaultEngineInUi = it },
                        )
                        .comment(HexanaBundle.message("wasm.runtime.settings.default.engine.comment"))
                }
                row(HexanaBundle.message("wasm.runtime.settings.wasmtime.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.wasmtime.path.comment"))
                        .applyToComponent {
                            emptyText.text = WasmtimeCommandLineState.resolveDefaultWasmtimePath()
                        }
                        .bindText(settings::wasmtimePathInUi.toNonNullableProperty(""))
                }
                row(HexanaBundle.message("wasm.runtime.settings.wamr.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.wamr.path.comment"))
                        .applyToComponent {
                            emptyText.text = WamrCommandLineState.resolveDefaultWamrPath()
                        }
                        .bindText(settings::wamrPathInUi.toNonNullableProperty(""))
                }
                row(HexanaBundle.message("wasm.runtime.settings.graalvm.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleDir())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.graalvm.path.comment"))
                        .bindText(settings::graalVmPathInUi.toNonNullableProperty(""))
                }
                row(HexanaBundle.message("wasm.runtime.settings.node.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.node.path.comment"))
                        .applyToComponent {
                            emptyText.text = NodeJsCommandLineState.resolveDefaultNodePath()
                        }
                        .bindText(settings::nodePathInUi.toNonNullableProperty(""))
                }
                row(HexanaBundle.message("wasm.runtime.settings.chicory.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleDir())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.chicory.path.comment"))
                        .bindText(settings::chicoryPathInUi.toNonNullableProperty(""))
                }
                row(HexanaBundle.message("wasm.runtime.settings.wazero.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.wazero.path.comment"))
                        .applyToComponent {
                            emptyText.text = WazeroCommandLineState.resolveDefaultWazeroPath()
                        }
                        .bindText(settings::wazeroPathInUi.toNonNullableProperty(""))
                }
            }
            group(HexanaBundle.message("wasm.runtime.settings.group.debugger")) {
                // wasi-sdk row: JDK-style combo with installed versions and a "Download" action item.
                // The choice is stored on apply. It is used for debugging while the LLDB path below is empty.
                row(HexanaBundle.message("wasm.runtime.settings.wasisdk.label")) {
                    cell(wasiSdk.combo)
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.wasisdk.combo.comment"))
                }

                lateinit var lldbPathField: TextFieldWithBrowseButton
                row(HexanaBundle.message("wasm.runtime.settings.lldb.path")) {
                    lldbPathField = textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.lldb.path.comment"))
                        .bindText(settings::lldbPathInUi.toNonNullableProperty(""))
                        .component
                }
                lateinit var usedLldbText: JEditorPane
                row("") {
                    usedLldbText = text("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).component
                }
                val clearRow = row("") {
                    link(HexanaBundle.message("wasm.runtime.settings.lldb.clear")) {
                        lldbPathField.text = ""
                        lldbPathField.textField.requestFocusInWindow()
                    }
                }

                // What each typed command name stands for on PATH, null for nothing. Used only on the EDT.
                val filesInPath = mutableMapOf<String, String?>()

                fun showUsedLldb() {
                    val sdk = wasiSdk.lldb()
                    var unknownCommand: String? = null
                    val used = resolveLldb(
                        configurationPath = null,
                        settingsPath = lldbPathField.text,
                        wasiSdk = sdk,
                        findInPath = { command ->
                            if (command !in filesInPath) unknownCommand = command
                            filesInPath[command]
                        },
                        findDefault = { defaultLldb.getNow(null) },
                    )
                    val unset = resolveLldb(configurationPath = null, settingsPath = null, sdk) { defaultLldb.getNow(null) }
                    // Without the answer about the default LLDB, the command name would look like "none was found".
                    lldbPathField.emptyText.text =
                        if (unset.source == LldbSource.NOT_FOUND && !defaultLldb.isDone) "" else unset.path
                    // Until the file of a command is known, nothing is said about the wasi-sdk.
                    val comparedSdk = sdk.takeIf { unknownCommand == null }
                    usedLldbText.text = usedLldbLines(used, comparedSdk, wasiSdk, defaultLldb.isDone).joinToString("<br>")
                    clearRow.visible(used.source == LldbSource.SETTINGS && sdk != null)

                    unknownCommand?.let { command ->
                        // A folder of PATH can be slow, for example on a network drive.
                        ApplicationManager.getApplication().executeOnPooledThread {
                            val file = WasmDebugRunner.findInPath(command)
                            // any(): the settings dialog is modal.
                            invokeLater(ModalityState.any()) {
                                filesInPath[command] = file
                                showUsedLldb()
                            }
                        }
                    }
                }
                wasiSdk.onChange = ::showUsedLldb
                lldbPathField.textField.document.addDocumentListener(object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) = showUsedLldb()
                })

                onApply {
                    if (wasiSdk.isChanged) {
                        sdkStorage.setActiveVersion(wasiSdk.version)
                        wasiSdk.markStored()
                    }
                }
                onReset {
                    wasiSdk.reset()
                    showUsedLldb()
                }
                onIsModified { wasiSdk.isChanged }

                // It can search the folders of PATH, so not on the EDT.
                ApplicationManager.getApplication().executeOnPooledThread {
                    val found = WasmDebugRunner.findDefaultLldb()
                    invokeLater(ModalityState.any()) {
                        defaultLldb.complete(found)
                        showUsedLldb()
                    }
                }

                row(HexanaBundle.message("wasm.runtime.settings.chrome.path")) {
                    textFieldWithBrowseButton(FileChooserDescriptorFactory.singleFile())
                        .align(AlignX.FILL)
                        .comment(HexanaBundle.message("wasm.runtime.settings.chrome.path.comment"))
                        .applyToComponent {
                            emptyText.text = CdpDebugRunner.resolveDefaultChromePath()
                        }
                        .bindText(settings::chromePathInUi.toNonNullableProperty(""))
                }
            }
        }
    }

    /** The lines below the LLDB path: which LLDB the values now on the page lead to, and what became of the wasi-sdk. */
    private fun usedLldbLines(
        used: ResolvedLldb,
        sdk: WasiSdkLldb?,
        choice: WasiSdkChoice,
        isDefaultKnown: Boolean,
    ): List<String> = buildList {
        val path = escapeMarkup(used.path)
        when (used.source) {
            LldbSource.WASI_SDK ->
                add(HexanaBundle.message("wasm.runtime.settings.lldb.used.wasisdk", path, used.wasiSdkVersion.toString()))
            LldbSource.DEFAULT -> add(HexanaBundle.message("wasm.runtime.settings.lldb.used.default", path))
            // Nothing is said while the default LLDB is still searched for.
            LldbSource.NOT_FOUND -> if (isDefaultKnown) add(HexanaBundle.message("wasm.runtime.settings.lldb.used.none"))
            LldbSource.SETTINGS, LldbSource.RUN_CONFIGURATION ->
                add(HexanaBundle.message("wasm.runtime.settings.lldb.used.path", path))
        }
        if (sdk != null && used.source == LldbSource.SETTINGS) {
            val version = sdk.version.toString()
            add(
                if (isSameLldb(used.path, sdk.path)) {
                    HexanaBundle.message("wasm.runtime.settings.lldb.wasisdk.same", version)
                } else {
                    HexanaBundle.message("wasm.runtime.settings.lldb.wasisdk.ignored", version)
                }
            )
        }
        (choice.selected as? WasiSdkItem.Missing)?.let {
            add(HexanaBundle.message("wasm.runtime.settings.lldb.wasisdk.missing", it.version.toString()))
        }
        choice.brokenDownload?.let {
            val version = it.version.toString()
            val exitCode = it.lldbProblem?.exitCode
            add(
                if (exitCode == null) {
                    HexanaBundle.message("wasm.runtime.settings.lldb.wasisdk.broken", version)
                } else {
                    HexanaBundle.message("wasm.runtime.settings.lldb.wasisdk.broken.exit.code", version, exitCode.toString())
                }
            )
        }
    }

    /**
     * The wasi-sdk combo with [JDK-style rendering][ColoredListCellRenderer] and its state. Selecting the
     * "Download wasi-sdk…" action item restores the previous selection and opens the version chooser dialog.
     */
    private inner class WasiSdkChoice(private val storage: WasiSdkStorage) {
        val combo = ComboBox<WasiSdkItem>()

        /** The last selected item that is not the download action. */
        var selected: WasiSdkItem = WasiSdkItem.None
            private set

        /** A download from this page whose LLDB does not start, until the selection changes. */
        var brokenDownload: WasiSdkInstallResult? = null
            private set

        /** Called after each change except [reset]. */
        var onChange: () -> Unit = {}

        val version: Int? get() = versionOf(selected)

        /**
         * The stored version as the page last knew it. The store is not asked again: if it could not be read when the
         * page opened, the page shows no wasi-sdk, and that is not a choice of the user.
         */
        private var stored: Int? = null

        /** Whether the user chose another version than the stored one. */
        val isChanged: Boolean get() = version != stored

        fun markStored() {
            stored = version
        }

        init {
            combo.renderer = WasiSdkItemRenderer(combo)
            reset()
            combo.addItemListener { event ->
                if (event.stateChange != java.awt.event.ItemEvent.SELECTED) return@addItemListener
                val item = event.item as? WasiSdkItem ?: return@addItemListener
                if (item is WasiSdkItem.DownloadAction) {
                    // Defer the revert so the combo finishes its own selection handling first.
                    invokeLater {
                        combo.selectedItem = selected
                        showDownloadDialog(null, ::onInstalled)
                    }
                } else {
                    selected = item
                    brokenDownload = null
                    onChange()
                }
            }
        }

        /** Shows the stored choice. */
        fun reset() {
            brokenDownload = null
            stored = storage.activeVersion()
            rebuild(stored)
        }

        /** The LLDB of the selected version, if its files are there. */
        fun lldb(): WasiSdkLldb? {
            val version = version ?: return null
            return storage.lldbPathForVersion(version)?.let { WasiSdkLldb(version, it.toString()) }
        }

        private fun onInstalled(result: WasiSdkInstallResult) {
            // The download has stored the version that it activated.
            if (result.activated) stored = result.version
            rebuild(if (result.activated) result.version else version)
            brokenDownload = result.takeIf { it.lldbProblem != null }
            onChange()
        }

        /** Lists what is on disk now and selects [version]. A new model fires no item event. */
        private fun rebuild(version: Int?) {
            val installed = storage.installedVersions()
            val items = buildList {
                add(WasiSdkItem.None)
                storage.activeVersion()?.takeIf { it !in installed }?.let { add(WasiSdkItem.Missing(it)) }
                installed.mapTo(this) { WasiSdkItem.Installed(it, storage.installDir(it).toString()) }
                add(WasiSdkItem.DownloadAction)
            }
            selected = items.firstOrNull { versionOf(it) == version } ?: WasiSdkItem.None
            val model = DefaultComboBoxModel(items.toTypedArray())
            model.selectedItem = selected
            combo.model = model
        }

        private fun versionOf(item: WasiSdkItem): Int? = when (item) {
            is WasiSdkItem.Installed -> item.version
            is WasiSdkItem.Missing -> item.version
            WasiSdkItem.None, WasiSdkItem.DownloadAction -> null
        }
    }

    /** Renders wasi-sdk combo items in JDK-combo style. */
    private class WasiSdkItemRenderer(private val combo: ComboBox<WasiSdkItem>) : ColoredListCellRenderer<WasiSdkItem>() {
        override fun customizeCellRenderer(
            list: JList<out WasiSdkItem>,
            value: WasiSdkItem?,
            index: Int,
            selected: Boolean,
            hasFocus: Boolean,
        ) {
            when (val item = value) {
                is WasiSdkItem.Installed -> {
                    append("wasi-sdk ${item.version}.0", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                    if (item.path.isNotEmpty()) {
                        append("  ${item.path}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    }
                }
                is WasiSdkItem.Missing ->
                    append(HexanaBundle.message("wasm.runtime.settings.wasisdk.status.missing", item.version.toString()))
                WasiSdkItem.None -> {
                    val hasVersion = (0 until combo.itemCount).any {
                        combo.getItemAt(it) is WasiSdkItem.Installed || combo.getItemAt(it) is WasiSdkItem.Missing
                    }
                    if (hasVersion) {
                        append(HexanaBundle.message("wasm.runtime.settings.wasisdk.status.unused"))
                    } else {
                        append(
                            HexanaBundle.message("wasm.runtime.settings.wasisdk.status.none"),
                            SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                    }
                }
                WasiSdkItem.DownloadAction -> {
                    icon = AllIcons.Actions.Download
                    append(HexanaBundle.message("wasm.runtime.settings.wasisdk.download.action"))
                }
                null -> {}
            }
        }
    }

    override fun getId(): @NonNls String = "wasm.runtime.settings"

    override fun getDisplayName(): @NlsContexts.ConfigurableName String =
        HexanaBundle.message("wasm.runtime.settings.displayName")
}
