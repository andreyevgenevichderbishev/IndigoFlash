package com.example.indigoflash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.Toolbar
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.File
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private enum class Screen { FLASH, SETTINGS, HELP }
    private enum class Tab(val memory: MemoryArea, val title: Int, val tag: String) {
        PATCH(MemoryArea.FLASH, R.string.tab_patch, "tab_patch"),
        EEPROM(MemoryArea.EEPROM, R.string.tab_eeprom, "tab_eeprom"),
        FLASH(MemoryArea.FLASH, R.string.tab_flash, "tab_flash"),
    }
    private enum class Diagnostic { TUNE, TEST, INFO }
    private data class Selection(val uri: Uri, val name: String, val blocks: List<FlashBlock>)
    private data class PatchSelection(
        val uri: Uri, val name: String, val patch: VkpPatch,
        val pages: List<VkpChange>, val eeprom: List<VkpChange>,
    )
    private data class RecoveryExport(val name: String, val text: String, val resumeResult: Int = 0)
    private data class PatchSection(val memory: MemoryArea, val link: GekkoFlashLink,
        val changes: List<VkpChange>, val current: List<FlashBlock>,
    )
    private class MemoryPane(val logFile: File) {
        var selection: Selection? = null
        var readingFile = false
        val logLines = ArrayDeque<String>()
        lateinit var view: View
        lateinit var picker: Button
        lateinit var backup: Button
        lateinit var write: Button
        lateinit var selectedFile: TextView
        lateinit var fileDetails: TextView
        lateinit var status: TextView
        lateinit var progress: TextView
        lateinit var time: TextView
        lateinit var logView: TextView
        lateinit var logScroll: ScrollView
        lateinit var copyLog: Button
        lateinit var exportLog: Button
        lateinit var pageMap: FlashPageMap
    }

    private val prefs by lazy { getSharedPreferences("optical-timing", Context.MODE_PRIVATE) }
    private val journal by lazy { AndroidFlashJournal(applicationContext) }
    private val formatter by lazy { FlashReplyFormatter(this) }
    private val panes by lazy { MemoryArea.entries.associateWith { MemoryPane(File(filesDir, it.logName)) } }
    private val patchPane by lazy { MemoryPane(File(filesDir, "indigo-patch.log")) }
    private val tabs = mutableMapOf<Tab, Button>()
    private var tab = Tab.PATCH
    private val area get() = tab.memory
    private val pane get() = if (tab == Tab.PATCH) patchPane else panes.getValue(area)
    private var patchSelection: PatchSelection? = null
    private lateinit var patchRollback: Button
    private val logLines get() = pane.logLines
    private val logFile get() = pane.logFile
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val screenViews = mutableMapOf<Screen, View>()
    private var screen = Screen.FLASH
    private var previousScreen = Screen.FLASH
    private var pending = false
    private var useRecoveryFile = false
    private var worker: Thread? = null
    private var permissionAction: (() -> Unit)? = null
    private var backupDialog: AlertDialog? = null
    private var retryDialog: AlertDialog? = null
    private var pendingBackup: Map<String, String>? = null
    private var pendingRecovery: RecoveryExport? = null
    private var mismatchDialog: AlertDialog? = null
    private var manualMode = false
    private var manualDecision: ((Boolean) -> Unit)? = null
    private var started = false
    private var backRegistered = false
    private val backCallback by lazy { OnBackInvokedCallback(::navigateBack) }

    private lateinit var toolbar: Toolbar
    private lateinit var host: FrameLayout
    private lateinit var memoryHost: FrameLayout
    private val flashStatus get() = pane.status
    private val pageMap get() = if (tab == Tab.PATCH) patchPane.pageMap else panes.getValue(MemoryArea.FLASH).pageMap
    private val progressCount get() = pane.progress
    private val timeEstimate get() = pane.time
    private var operationStartedAt: Long? = null
    private var deadlineMillis = 0L
    private val updateCountdown = object : Runnable {
        override fun run() {
            val start = operationStartedAt ?: return
            val remaining = (deadlineMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            timeEstimate.text = getString(R.string.flash_eta, formatTime(SystemClock.elapsedRealtime() - start),
                if (deadlineMillis == 0L) "—" else formatTime(remaining))
            timeEstimate.postDelayed(this, 1000)
        }
    }
    private val logView get() = pane.logView
    private lateinit var duration: EditText
    private lateinit var correction: EditText
    private lateinit var preparation: EditText
    private lateinit var password: EditText
    private lateinit var eepromPassword: EditText
    private lateinit var fullBackup: Button
    private lateinit var save: Button
    private lateinit var tune: Button
    private lateinit var test: Button
    private lateinit var info: Button
    private lateinit var stopTest: Button
    private lateinit var reportView: TextView
    private lateinit var manualConfirm: CheckBox
    private lateinit var manualExposureWarning: View

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(newBase.indigoLocalized())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tab = when {
            savedInstanceState?.getBoolean("flashTab") == true -> Tab.FLASH
            savedInstanceState?.getBoolean("eepromTab") == true -> Tab.EEPROM
            else -> Tab.PATCH
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = column().apply { setBackgroundColor(color(R.color.canvas)) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val types = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                val safe = insets.getInsets(types)
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        }
        toolbar = Toolbar(this).apply {
            setTitleTextColor(color(R.color.ink))
            setBackgroundColor(color(R.color.panel))
            setNavigationContentDescription(R.string.back)
            setNavigationOnClickListener { navigateBack() }
        }
        root.addView(toolbar, LinearLayout.LayoutParams(-1, dp(56)))
        host = FrameLayout(this)
        root.addView(host, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        manualMode = prefs.getBoolean("manualConfirm", false)
        screenViews[Screen.FLASH] = flashScreen()
        screenViews[Screen.SETTINGS] = settingsScreen()
        show(if (savedInstanceState?.containsKey("memoryBackup") == true) Screen.SETTINGS else Screen.FLASH)
        for (panel in panes.values) {
            runCatching { panel.logFile.readLines().takeLast(240) }.getOrNull()?.let { panel.logLines.addAll(it) }
        }
        runCatching { patchPane.logFile.readLines().takeLast(240) }.getOrNull()?.let { patchPane.logLines.addAll(it) }
        pendingBackup = savedInstanceState?.getBundle("memoryBackup")?.let { bundle ->
            bundle.keySet().associateWith { checkNotNull(bundle.getString(it)) }
        }
        pendingRecovery = savedInstanceState?.getBundle("vkpRecovery")?.let {
            RecoveryExport(it.getString("name").orEmpty(), it.getString("text").orEmpty(), it.getInt("resumeResult"))
        }
        renderLog()
        refreshPending()
        savedInstanceState?.getString("hexUri")?.let {
            if (manualMode || !pending || savedInstanceState.getBoolean("recoveryFile")) loadHex(Uri.parse(it), MemoryArea.FLASH)
        }
        savedInstanceState?.getString("eepUri")?.let { loadHex(Uri.parse(it), MemoryArea.EEPROM) }
        savedInstanceState?.getString("patchUri")?.let { loadPatch(Uri.parse(it), reportHeader = false) }
        checkManualExposure()
    }

    private fun checkManualExposure() {
        val manager = getSystemService(CameraManager::class.java)
        Thread({
            val supported = manager != null && FlashCalibrationCamera.supportsManualReception(manager)
            post { manualExposureWarning.visibility = if (supported) View.GONE else View.VISIBLE }
        }, "Lite camera capabilities").start()
    }

    private fun flashScreen() = column().apply {
        val row = LinearLayout(this@MainActivity).apply { setPadding(dp(16), dp(4), dp(16), 0) }
        for (item in Tab.entries) {
            val panel = if (item == Tab.PATCH) patchPane else panes.getValue(item.memory)
            tabs[item] = button(item.title, secondary = true) { selectTab(item) }.apply {
                val states = arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf())
                backgroundTintList = ColorStateList(states, intArrayOf(color(R.color.accent), color(R.color.panel)))
                setTextColor(ColorStateList(states, intArrayOf(color(R.color.on_accent), color(R.color.ink))))
                tag = item.tag
                row.addView(this, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
            panel.view = column().apply {
                val content = if (item == Tab.PATCH) patchContent() else memoryContent(item.memory, panel)
                addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(operationDock(panel))
            }
        }
        addView(row)
        manualExposureWarning = panel { card ->
            card.addView(label(getString(R.string.flash_camera_manual_exposure_unavailable), 14f, bold = true))
        }.apply {
            tag = "manual_exposure_warning"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        addView(manualExposureWarning, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            topMargin = dp(8)
        })
        memoryHost = FrameLayout(this@MainActivity)
        addView(memoryHost, LinearLayout.LayoutParams(-1, 0, 1f))
        showMemory()
    }

    private fun selectTab(item: Tab) {
        if (item == tab || worker != null || permissionAction != null) return
        tab = item
        showMemory()
        pane.selection?.let { describeFile(it, area) }
        renderLog()
        refreshControls()
    }

    private fun showMemory() {
        memoryHost.removeAllViews()
        memoryHost.addView(pane.view, FrameLayout.LayoutParams(-1, -1))
        tabs.forEach { (item, button) -> button.isSelected = item == tab }
    }

    private fun fileCard(
        controls: MemoryPane, title: Int, pick: Int, request: Int, actions: (LinearLayout) -> Unit,
    ) = panel { card ->
        card.addView(label(getString(title), 18f, bold = true))
        controls.selectedFile = label(getString(R.string.no_file), 17f, bold = true).apply {
            setTextIsSelectable(true)
            tag = if (request == PICK_VKP) "selected_patch" else "selected_hex"
        }
        card.addView(controls.selectedFile, spaced(10))
        controls.fileDetails = label("", 13f, muted = true)
        card.addView(controls.fileDetails, spaced(2))
        controls.picker = button(pick, secondary = true) { pickFile(request) }
        card.addView(controls.picker, spaced(12))
        actions(card)
    }

    private fun memoryContent(memory: MemoryArea, controls: MemoryPane) = scroll { body ->
        val flash = memory == MemoryArea.FLASH
        body.addView(fileCard(controls, if (flash) R.string.firmware_file else R.string.eeprom_file,
            if (flash) R.string.pick_hex else R.string.pick_eep, if (flash) PICK_HEX else PICK_EEP) { card ->
            controls.backup = button(R.string.backup_create, secondary = true) {
                requestCamera(::startRecovery)
            }
            card.addView(controls.backup, spaced(4))
            controls.write = button(R.string.start_flash) {
                if (worker != null) stopOperation()
                else if (manualMode) pane.selection?.let { startManual(memory, it.blocks) }
                else requestCamera { if (memory == MemoryArea.FLASH) startFlash() else startEeprom() }
            }
            card.addView(controls.write, spaced(6))
        })
        val logRequest = if (memory == MemoryArea.FLASH) EXPORT_LOG else EXPORT_EEPROM_LOG
        body.addView(logCard(controls, logRequest), spaced(14))
        if (memory == MemoryArea.FLASH) body.addView(mapCard(controls), spaced(14))
    }

    private fun patchContent() = scroll { body ->
        val controls = patchPane
        body.addView(fileCard(controls, R.string.patch_file, R.string.pick_vkp, PICK_VKP) { card ->
            patchRollback = button(R.string.patch_rollback, secondary = true) {
                startPatch(rollback = true)
            }
            card.addView(patchRollback, spaced(4))
            controls.write = button(R.string.start_flash) {
                if (worker != null) stopOperation() else startPatch(rollback = false)
            }
            card.addView(controls.write, spaced(6))
        })
        body.addView(logCard(controls, EXPORT_PATCH_LOG), spaced(14))
        body.addView(mapCard(controls), spaced(14))
    }

    private fun logCard(controls: MemoryPane, request: Int) = panel { card ->
        card.addView(label(getString(R.string.log_title), 18f, bold = true), LinearLayout.LayoutParams(-1, -2))
        val actions = LinearLayout(this@MainActivity)
        controls.copyLog = button(R.string.log_copy, secondary = true) {
            if (manualMode) manualDecision?.invoke(false) else copyLog()
        }.apply { isEnabled = false }
        actions.addView(controls.copyLog, LinearLayout.LayoutParams(0, -2, 1f))
        controls.exportLog = button(R.string.log_save, secondary = true) {
            if (manualMode) manualDecision?.invoke(true)
            else createDocument(request, "text/plain", controls.logFile.nameWithoutExtension + ".txt")
        }
            .apply { isEnabled = false }
        actions.addView(controls.exportLog, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        card.addView(actions, spaced(4))
        controls.logView = logText("").apply { tag = "reply_log" }
        controls.logScroll = ScrollView(this@MainActivity).apply {
            tag = "reply_log_scroll"
            isFillViewport = true
            isNestedScrollingEnabled = true
            isVerticalScrollBarEnabled = true
            setBackgroundColor(color(R.color.log_background))
            addView(controls.logView)
        }
        card.addView(controls.logScroll, LinearLayout.LayoutParams(-1, dp(230)).apply { topMargin = dp(10) })
    }

    private fun mapCard(controls: MemoryPane) = panel { card ->
        card.addView(label(getString(R.string.flash_map_title), 18f, bold = true))
        controls.pageMap = FlashPageMap(this).apply {
            tag = "flash_page_map"
            showPlan(FlashGeometry.indigo17, emptyList())
        }
        card.addView(controls.pageMap, LinearLayout.LayoutParams(-1, dp(184)).apply { topMargin = dp(10) })
    }

    private fun operationDock(panel: MemoryPane) = column().apply {
        tag = "flash_operation_dock"
        setPadding(dp(16), dp(10), dp(16), dp(12))
        setBackgroundColor(color(R.color.panel))
        visibility = View.GONE
        panel.status = operationLabel(14f).apply {
            tag = "flash_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(panel.status)
        panel.progress = operationLabel(12f, muted = true).apply { tag = "flash_progress_count" }
        addView(panel.progress, spaced(4))
        panel.time = operationLabel(12f, muted = true).apply { tag = "flash_eta" }
        addView(panel.time, spaced(2))
        val labels = listOf(panel.status, panel.progress, panel.time)
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                for (label in labels) label.visibility = if (label.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                this@apply.visibility = if (labels.any { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
            }
        }
        labels.forEach { it.addTextChangedListener(watcher) }
    }

    private fun settingsScreen() = scroll { body ->
        body.addView(panel { card ->
            card.addView(label(getString(R.string.timing_title), 18f, bold = true))
            duration = input(card, R.string.bit_duration)
            correction = input(card, R.string.timing_correction, signed = true)
            preparation = input(card, R.string.preparation)
            showTiming(loadTiming())
            save = button(R.string.save, secondary = true) {
                val timing = readTiming()
                val flashKey = readPassword(MemoryArea.FLASH)
                val eepromKey = if (flashKey != null) readPassword(MemoryArea.EEPROM) else null
                if (timing != null && flashKey != null && eepromKey != null) {
                    saveTiming(timing, flashKey, eepromKey)
                    Toast.makeText(this@MainActivity, R.string.timing_saved, Toast.LENGTH_SHORT).show()
                }
            }
            card.addView(save, spaced(12))
            tune = button(R.string.tune) { requestCamera { startDiagnostic(Diagnostic.TUNE) } }
            test = button(R.string.test_link, secondary = true) { requestCamera { startDiagnostic(Diagnostic.TEST) } }
            info = button(R.string.read_device_info, secondary = true) { requestCamera { startDiagnostic(Diagnostic.INFO) } }
            card.addView(tune, spaced(10))
            card.addView(test, spaced(8))
            card.addView(info, spaced(8))
            stopTest = button(R.string.cancel, secondary = true, ::stopOperation).apply { visibility = View.GONE }
            card.addView(stopTest, spaced(8))
        })
        body.addView(panel { card ->
            card.addView(label(getString(R.string.diagnostics), 18f, bold = true))
            reportView = logText("").apply {
                tag = "link_report"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            card.addView(reportView, spaced(8))
        }, spaced(14))
        body.addView(panel { card ->
            manualConfirm = CheckBox(this@MainActivity).apply {
                setText(R.string.manual_confirm)
                setTextColor(color(R.color.ink))
                textSize = 15f
                tag = "manual_confirm"
                isChecked = manualMode
                setOnCheckedChangeListener { _, checked -> setManualMode(checked) }
            }
            card.addView(manualConfirm)
        }, spaced(14))
        body.addView(panel { card ->
            password = input(card, R.string.flash_password, secret = true)
            password.setText(prefs.getString("flashPassword", "").orEmpty())
            eepromPassword = input(card, R.string.eeprom_password, secret = true)
            eepromPassword.setText(prefs.getString("eepromPassword", "").orEmpty())
            fullBackup = button(R.string.memory_backup, secondary = true, ::showMemoryBackupOptions)
            card.addView(fullBackup, spaced(8))
            val watcher = object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = updateBackupButton()
                override fun afterTextChanged(text: Editable?) = Unit
            }
            password.addTextChangedListener(watcher)
            eepromPassword.addTextChangedListener(watcher)
            updateBackupButton()
        }, spaced(14))
    }.apply { isFocusableInTouchMode = true }

    private fun setManualMode(enabled: Boolean) {
        manualMode = enabled
        prefs.edit().putBoolean("manualConfirm", enabled).apply()
        for ((memory, panel) in panes) panel.selection?.let { describeFile(it, memory) }
        describePatch()
        refreshControls()
    }

    private fun updateBackupButton() {
        fullBackup.visibility = if (password.text.isNotEmpty() && eepromPassword.text.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun showMemoryBackupOptions() {
        val flashKey = readPassword(MemoryArea.FLASH)?.takeIf { it.isNotEmpty() } ?: return
        val eepromKey = readPassword(MemoryArea.EEPROM)?.takeIf { it.isNotEmpty() } ?: return
        val timing = readTiming() ?: return
        val checked = booleanArrayOf(true, true)
        val options = arrayOf(getString(R.string.tab_flash), getString(R.string.tab_eeprom))
        val choice = AlertDialog.Builder(this)
            .setTitle(R.string.memory_backup)
            .setMultiChoiceItems(options, checked) { dialog, index, enabled ->
                checked[index] = enabled
                (dialog as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = checked.any { it }
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.memory_backup_read) { _, _ ->
                val areas = MemoryArea.entries.filterIndexed { index, _ -> checked[index] }.toSet()
                requestCamera { startMemoryBackup(timing, flashKey, eepromKey, areas) }
            }.show()
        backupDialog = choice
        choice.setOnDismissListener { backupDialog = null }
    }

    private fun helpScreen() = WebView(this).apply {
        setBackgroundColor(color(R.color.canvas))
        webViewClient = WebViewClient()
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        loadUrl("file:///android_asset/manual/${resources.displayLanguage}.html")
    }

    private fun show(target: Screen) {
        if (target == Screen.HELP && screen != Screen.HELP) previousScreen = screen
        screen = target
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(host.windowToken, 0)
        host.removeAllViews()
        val view = if (target == Screen.HELP) screenViews.getOrPut(target, ::helpScreen) else screenViews.getValue(target)
        host.addView(view, FrameLayout.LayoutParams(-1, -1))
        toolbar.title = when (target) {
            Screen.FLASH -> getString(R.string.app_name)
            Screen.SETTINGS -> getString(R.string.settings)
            Screen.HELP -> getString(R.string.help)
        }
        toolbar.navigationIcon = if (target == Screen.FLASH) null else getDrawable(R.drawable.ic_back)
        toolbar.menu.clear()
        if (target == Screen.FLASH) menu(R.string.settings, R.drawable.ic_settings) { show(Screen.SETTINGS) }
        if (target != Screen.HELP) menu(R.string.help, R.drawable.ic_help) { show(Screen.HELP) }
        if (target == Screen.FLASH) {
            if (tab == Tab.PATCH) describePatch() else pane.selection?.let { describeFile(it, area) }
        }
        refreshControls()
    }

    private fun menu(title: Int, icon: Int, action: () -> Unit) {
        toolbar.menu.add(Menu.NONE, title, Menu.NONE, title).apply {
            setIcon(icon)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            setOnMenuItemClickListener { if (worker == null) action(); true }
        }
    }

    private fun navigateBack() {
        if (worker != null) stopOperation()
        else if (screen == Screen.HELP) show(previousScreen)
        else if (screen != Screen.FLASH) show(Screen.FLASH)
    }

    @SuppressLint("GestureBackNavigation")
    @Deprecated("Used by Android before API 33. Newer versions use OnBackInvokedDispatcher.")
    override fun onBackPressed() {
        if (worker != null || screen != Screen.FLASH) navigateBack() else super.onBackPressed()
    }

    private fun updateBackCallback(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backRegistered != enabled) {
            if (enabled) {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
            } else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
            backRegistered = enabled
        }
    }

    @Suppress("DEPRECATION")
    private fun pickFile(request: Int) {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }, request)
        } catch (_: ActivityNotFoundException) {
            showStatus(R.string.file_picker_unavailable)
        }
    }

    @Suppress("DEPRECATION")
    private fun createDocument(request: Int, mimeType: String, filename: String) {
        try {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = mimeType
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_TITLE, filename)
            }, request)
        } catch (_: ActivityNotFoundException) {
            if (request == EXPORT_VKP_RECOVERY) pendingRecovery = null
            if (request == EXPORT_MEMORY_BACKUP) pendingBackup = null
            showStatus(R.string.file_picker_unavailable)
        }
    }

    @Deprecated("Handles results from the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data?.takeIf { resultCode == RESULT_OK }
        when (requestCode) {
            PICK_HEX, PICK_EEP -> if (uri != null) {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                loadHex(uri, if (requestCode == PICK_HEX) MemoryArea.FLASH else MemoryArea.EEPROM)
            }
            PICK_VKP -> if (uri != null) {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                loadPatch(uri)
            }
            EXPORT_VKP_RECOVERY -> {
                val recovery = pendingRecovery ?: return
                pendingRecovery = null
                if (uri != null) {
                    val saved = saveDocument(uri, recovery.text, R.string.vkp_recovery_saved, pane)
                    appendLog(getString(saved))
                    if (saved == R.string.vkp_recovery_saved && recovery.resumeResult != 0) {
                        val snapshot = VkpFile.parse(recovery.text)
                        requestCamera {
                            runPatch(snapshot, recovery.name, rollback = true, result = recovery.resumeResult,
                                verifyBeforeWrite = false)
                        }
                    }
                } else if (recovery.resumeResult != 0) showStatus(R.string.operation_cancelled)
            }
            EXPORT_MEMORY_BACKUP -> {
                val files = pendingBackup
                pendingBackup = null
                if (uri != null && files != null) exportMemoryBackup(uri, files)
            }
            EXPORT_LOG, EXPORT_EEPROM_LOG, EXPORT_PATCH_LOG -> if (uri != null) {
                val panel = when (requestCode) {
                    EXPORT_PATCH_LOG -> patchPane
                    EXPORT_EEPROM_LOG -> panes.getValue(MemoryArea.EEPROM)
                    else -> panes.getValue(MemoryArea.FLASH)
                }
                saveDocument(uri, panel.logLines.joinToString("\n", postfix = "\n"), R.string.log_saved, panel)
            }
        }
    }

    private fun exportMemoryBackup(uri: Uri, files: Map<String, String>) {
        val result = try {
            writeMemoryBackup(checkNotNull(contentResolver.openOutputStream(uri)), files)
            R.string.memory_backup_saved
        } catch (_: Exception) {
            R.string.file_save_error
        }
        showStatus(result)
    }

    private fun documentName(uri: Uri): String {
        val providerName = if (uri.scheme == "content") runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() else null
        return (providerName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty())
            .substringAfterLast('/').substringAfterLast('\\')
    }

    private fun loadHex(uri: Uri, memory: MemoryArea) {
        val panel = panes.getValue(memory)
        if (worker != null || panel.readingFile) return
        val isFlash = memory == MemoryArea.FLASH
        val recoveryFile = isFlash && pending && !manualMode
        panel.readingFile = true
        panel.selection = null
        if (isFlash) {
            useRecoveryFile = false
            panel.pageMap.showPlan(FlashGeometry.indigo17, emptyList())
        }
        panel.selectedFile.setText(R.string.file_loading)
        panel.fileDetails.text = ""
        panel.progress.text = ""
        panel.time.text = ""
        refreshControls()
        Thread({
            val loaded = runCatching {
                val name = documentName(uri)
                val isEepFile = name.endsWith(".eep", ignoreCase = true)
                if (isFlash && isEepFile) throw InvalidFlashData(R.string.eep_in_flash_tab)
                if (!isFlash && !isEepFile) throw InvalidFlashData(R.string.eep_extension_required)
                val records = checkNotNull(contentResolver.openInputStream(uri)).bufferedReader().use(IntelHex::parse)
                val blocks = if (isFlash) IntelHex.pageSpans(records, FlashGeometry.indigo17)
                    else records.also { eepromPackets(it) }
                if (recoveryFile) requireRecoveryPages(blocks, journal.load() ?: throw RecoveryPagesMismatch())
                Selection(uri, name, blocks)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                panel.readingFile = false
                val file = loaded.getOrNull()
                panel.selection = file
                if (file != null) {
                    if (isFlash) {
                        useRecoveryFile = recoveryFile
                        panel.pageMap.showPlan(FlashGeometry.indigo17,
                            file.blocks.map { it.address until it.address + it.data.size })
                    }
                    panel.selectedFile.text = file.name
                    describeFile(file, memory)
                    panel.status.text = ""
                } else {
                    panel.selectedFile.setText(R.string.no_file)
                    val error = loaded.exceptionOrNull()
                    panel.fileDetails.text = when (error) {
                        is MultiplePageSpans -> getString(R.string.file_multiple_spans, flashAddress(error.page))
                        is RecoveryPagesMismatch -> getString(R.string.file_recovery_pages)
                        is LocalizedFailure -> getString(R.string.file_error, getString(error.messageId, *error.messageArgs))
                        else -> getString(R.string.file_unreadable)
                    }
                }
                refreshControls()
            }
        }, "Indigo HEX reader").start()
    }

    private fun loadPatch(uri: Uri, reportHeader: Boolean = true) {
        val panel = patchPane
        if (worker != null || panel.readingFile) return
        panel.readingFile = true
        patchSelection = null
        panel.selectedFile.setText(R.string.file_loading)
        panel.fileDetails.text = ""
        panel.status.text = ""
        panel.progress.text = ""
        panel.time.text = ""
        panel.pageMap.showPlan(FlashGeometry.indigo17, emptyList())
        refreshControls()
        Thread({
            val loaded = runCatching {
                val name = documentName(uri)
                if (!name.endsWith(".vkp", ignoreCase = true)) throw InvalidFlashData(R.string.vkp_extension)
                val patch = checkNotNull(contentResolver.openInputStream(uri)).use(VkpFile::parse)
                PatchSelection(uri, name, patch, patch.pages(FlashGeometry.indigo17), patch.eeprom())
            }
            post {
                panel.readingFile = false
                val selection = loaded.getOrNull()
                if (selection == null) {
                    panel.selectedFile.setText(R.string.no_file)
                    val error = loaded.exceptionOrNull()
                    panel.fileDetails.text = if (error is LocalizedFailure) {
                        getString(R.string.file_error, getString(error.messageId, *error.messageArgs))
                    } else getString(R.string.file_unreadable)
                } else {
                    patchSelection = selection
                    panel.selectedFile.text = selection.name
                    describePatch()
                    panel.pageMap.showPlan(FlashGeometry.indigo17, selection.pages.map { it.address until it.end })
                    if (reportHeader) appendLog(listOf(selection.name, selection.patch.header)
                        .filter { it.isNotEmpty() }.joinToString("\n"), panel)
                }
                refreshControls()
            }
        }, "Indigo VKP reader").start()
    }

    private fun VkpPatch.touchesResetPage() = changes.any {
        it.memory == MemoryArea.FLASH && it.address < FlashGeometry.indigo17.pageSize
    }

    private fun describePatch() {
        val selection = patchSelection ?: return
        val pages = selection.pages.size
        val bytes = selection.patch.changes.sumOf { it.new.size }
        patchPane.fileDetails.text = if (manualMode) {
            val counts = getString(R.string.patch_file_counts, pages, bytes)
            if (selection.patch.touchesResetPage()) "$counts\n${getString(R.string.manual_page_zero)}" else counts
        } else {
            val millis = FlashTiming.previewPatchMillis(selection.pages, selection.eeprom, loadTiming(), ::savedPassword)
            getString(R.string.file_checked, pages, bytes, formatTime(millis))
        }
    }

    private fun startPatch(rollback: Boolean) {
        val selection = patchSelection ?: return
        if (pending) return
        if (manualMode) {
            val blocks = selection.patch.changes.groupBy({ it.memory }, { it.packet(rollback) })
            startManual(blocks)
        } else {
            val result = if (rollback) R.string.patch_rolled_back else R.string.patch_written
            requestCamera { runPatch(selection.patch, selection.name, rollback, result) }
        }
    }

    private fun runPatch(
        patch: VkpPatch, name: String, rollback: Boolean, result: Int, verifyBeforeWrite: Boolean = true,
    ) {
        if (manualMode || pending) return
        val timing = loadTiming()
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = 0L
        progressCount.text = ""
        flashStatus.setText(if (verifyBeforeWrite) R.string.vkp_preflight else R.string.flash_identify)
        updateCountdown.run()
        var offer: RecoveryExport? = null
        launch(onSuccess = { offer?.let(::showPatchMismatch) }) {
            var readFailures = 0
            val exchange = CameraBootExchange(applicationContext, timing, onCommand = ::showFlashCommand, onReply = {
                if (it.status == OpticalReply.Status.UNREADABLE) readFailures++
                log(formatter.format(it))
            })
            var device: BootDeviceInfo? = null
            val sections = buildList {
                for (memory in MemoryArea.entries) {
                    if (patch.changes.none { it.memory == memory }) continue
                    val link = GekkoFlashLink(exchange, savedPassword(memory), memory)
                    link.unlock()
                    val info = device ?: link.deviceInfo().also { device = it }
                    val geometry = info.geometry
                    val changes = if (memory == MemoryArea.FLASH) patch.pages(geometry) else {
                        if (info.eepromSize != INDIGO_EEPROM_SIZE) throw FlashStateFailure(R.string.flash_invalid_geometry)
                        patch.eeprom(info.eepromSize, minOf(128, geometry.bufferSize))
                    }
                    val current = if (verifyBeforeWrite) readPatchSection(link, geometry, memory, changes, timing) else emptyList()
                    add(PatchSection(memory, link, changes, current))
                }
            }
            val info = checkNotNull(device)
            if (verifyBeforeWrite) {
                val state = vkpState(sections.flatMap { it.changes }, sections.flatMap { it.current })
                val expected = if (rollback) VkpState.INSTALLED else VkpState.INSTALLABLE
                if (state != expected) {
                    val status = when (state) {
                        VkpState.DIFFERENT -> {
                            val recovery = sections.flatMap { section ->
                                memoryDelta(section.changes.map { it.packet(rollback) }, section.current, section.memory)
                                    .vkpRecovery(section.memory)
                            }
                            offer = recoveryExport(name, recovery, result)
                            R.string.patch_different
                        }
                        VkpState.INSTALLED -> R.string.patch_installed
                        VkpState.INSTALLABLE -> R.string.patch_already_rolled_back
                    }
                    val message = getString(status)
                    post { appendLog(message); timeEstimate.text = "" }
                    return@launch message
                }
            }
            var bytes = 0
            for (section in sections) {
                val target = section.changes.map { it.packet(rollback) }
                bytes += if (section.memory == MemoryArea.FLASH) {
                    writeFlash(section.link, FlashSource(target), timing, info.geometry)
                } else writeEeprom(section.link, target, timing, info)
            }
            finishWrite(result, startedAt, bytes, readFailures)
        }
    }

    private fun readPatchSection(
        link: GekkoFlashLink, geometry: FlashGeometry, memory: MemoryArea, changes: List<VkpChange>,
        timing: TransmissionSettings,
    ): List<FlashBlock> {
        val reads = vkpReadPlan(changes, geometry)
        val times = reads.map { FlashTiming.estimateReadMillis(it, timing) }
        val isFlash = memory == MemoryArea.FLASH
        val total = if (isFlash) changes.size else changes.sumOf { it.old.size }
        val progress = if (isFlash) R.string.backup_progress else R.string.eeprom_backup_progress
        val estimate = times.sum()
        var remaining = estimate
        var completed = 0
        post {
            if (isFlash) pageMap.showPlan(geometry, reads.map { it.address until it.address + it.count })
            setProgress(0, total, progress)
            updateEstimate(estimate)
        }
        return readVkp(link, geometry, changes) { index, finished ->
            val packet = reads[index]
            if (finished) {
                remaining -= times[index]
                if (!isFlash) completed += packet.count
                else if (packet.address < geometry.headerAddress) completed++
                val done = completed
                val left = remaining
                post {
                    if (isFlash) pageMap.finish(index)
                    setProgress(done, total, progress)
                    updateEstimate(left)
                }
            } else if (isFlash) post { pageMap.begin(index) }
        }
    }

    private fun recoveryExport(name: String, changes: List<VkpChange>, resumeResult: Int = 0) =
        RecoveryExport(name.substringBeforeLast('.') + "-rollback.vkp",
            VkpFile.encode(getString(R.string.vkp_recovery_header, name), changes), resumeResult)

    private fun saveRecovery(export: RecoveryExport) {
        pendingRecovery = export
        createDocument(EXPORT_VKP_RECOVERY, "application/octet-stream", export.name)
    }

    private fun showPatchMismatch(export: RecoveryExport) {
        mismatchDialog = AlertDialog.Builder(this)
            .setTitle(R.string.patch_different)
            .setMessage(R.string.vkp_mismatch_message)
            .setNegativeButton(R.string.vkp_cancel, null)
            .setPositiveButton(R.string.vkp_save_and_continue) { _, _ -> saveRecovery(export) }
            .create().apply {
                setOnDismissListener { mismatchDialog = null }
                show()
            }
    }

    private fun startFlash() {
        val source = if (pending && !useRecoveryFile) null else FlashSource(pane.selection?.blocks ?: return)
        clearLog()
        previewPageMap(source?.blocks.orEmpty())
        progressCount.text = ""
        flashStatus.setText(R.string.flash_identify)
        val timing = loadTiming()
        val key = savedPassword(MemoryArea.FLASH)
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = source?.let { startedAt + FlashTiming.previewMillis(it.blocks, timing, key) } ?: 0L
        updateCountdown.run()
        launch {
            var readFailures = 0
            val exchange = CameraBootExchange(applicationContext, timing, onCommand = ::showFlashCommand, onReply = {
                if (it.status == OpticalReply.Status.UNREADABLE) readFailures++
                log(formatter.format(it))
            })
            val bytes = writeFlash(GekkoFlashLink(exchange, key), source, timing)
            finishWrite(R.string.flash_done, startedAt, bytes, readFailures)
        }
    }

    private fun writeFlash(
        link: GekkoFlashLink, source: FlashSource?, timing: TransmissionSettings, geometry: FlashGeometry? = null,
    ): Int {
        val packetTimes = ArrayDeque<Long>()
        var remaining = 0L
        var bytes = 0
        VerifiedFlash(link, journal, retry = { failure -> awaitPacketRetry(failure, remaining) }) { step ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            when (step) {
                is VerifiedFlash.Step.Plan -> {
                    packetTimes.addAll(step.packets.map { FlashTiming.estimateMillis(it, timing) })
                    remaining = packetTimes.sum()
                }
                is VerifiedFlash.Step.Verified -> if (step.packetsDone > 0) {
                    remaining -= packetTimes.removeFirst()
                    bytes = step.bytes
                }
                else -> Unit
            }
            val left = remaining
            post {
                renderStep(step)
                if (step is VerifiedFlash.Step.Plan || step is VerifiedFlash.Step.Verified && step.packetsDone > 0) {
                    updateEstimate(left)
                }
            }
        }.run(source, geometry)
        return bytes
    }

    private fun finishWrite(message: Int, startedAt: Long, bytes: Int, readFailures: Int): String {
        val result = getString(message)
        val summary = getString(R.string.flash_summary, formatTime(SystemClock.elapsedRealtime() - startedAt),
            bytes, readFailures)
        post {
            appendLog(result)
            appendLog(summary)
            finishEstimate(false)
            timeEstimate.text = summary
        }
        return result
    }

    private fun startManual(memory: MemoryArea, blocks: List<FlashBlock>) = startManual(mapOf(memory to blocks))

    private fun startManual(blocks: Map<MemoryArea, List<FlashBlock>>) {
        if (permissionAction != null || worker != null || transportBusy.get()) return
        val sections = try {
            MemoryArea.entries.filter { it in blocks }.associateWith { manualPackets(blocks.getValue(it), it) }
        } catch (error: InvalidFlashData) {
            flashStatus.text = failureDescription(error)
            return
        }
        if (tab != Tab.PATCH) clearLog()
        operationStartedAt = null
        deadlineMillis = 0L
        timeEstimate.text = ""
        progressCount.text = ""
        sections[MemoryArea.FLASH]?.let(::previewPageMap)
        flashStatus.setText(if (MemoryArea.FLASH in sections) R.string.flash_identify else R.string.eeprom_identify)
        val timing = loadTiming()
        val keys = sections.keys.associateWith(::savedPassword)
        launch {
            val transmitter = OpticalBootTransmitter(applicationContext, timing)
            for ((memory, packets) in sections) {
                val isFlash = memory == MemoryArea.FLASH
                val progress = if (isFlash) R.string.manual_progress_pages else R.string.manual_progress_packets
                val identify = if (isFlash) R.string.flash_identify else R.string.eeprom_identify
                post { setProgress(0, packets.size, progress) }
                ManualTransfer(memory, keys.getValue(memory), transmit = { _, request -> transmitter.send(request) },
                    onStep = { step ->
                        val text = when (step) {
                            ManualTransfer.Step.Unlock -> getString(identify)
                            is ManualTransfer.Step.Write -> getString(R.string.manual_sending, step.index + 1, step.total,
                                step.packet.data.size, flashAddress(step.packet.address))
                        }
                        post {
                            if (isFlash && step is ManualTransfer.Step.Write) pageMap.begin(step.index)
                            flashStatus.text = text
                            appendLog(text)
                        }
                    }) { step ->
                    val next = awaitManualDecision(step, isFlash)
                    if (next && step is ManualTransfer.Step.Write) post {
                        if (isFlash) pageMap.finish(step.index)
                        setProgress(step.index + 1, step.total, progress)
                    }
                    next
                }.run(packets)
            }
            val result = getString(R.string.manual_done)
            val packets = sections.values.flatten()
            val summary = getString(R.string.manual_summary, packets.size, packets.sumOf { it.data.size })
            post {
                appendLog(result)
                appendLog(summary)
                timeEstimate.text = summary
            }
            result
        }
    }

    private fun awaitManualDecision(step: ManualTransfer.Step, isFlash: Boolean): Boolean {
        val answered = CountDownLatch(1)
        val stopped = AtomicBoolean(false)
        var next = false
        runOnUiThread {
            if (stopped.get() || isFinishing || isDestroyed || !started) {
                stopped.set(true)
                answered.countDown()
            } else {
                if (isFlash) pageMap.pause()
                flashStatus.text = when (step) {
                    ManualTransfer.Step.Unlock -> getString(R.string.manual_unlock_sent)
                    is ManualTransfer.Step.Write -> getString(R.string.manual_packet_sent, step.index + 1, step.total)
                }
                manualDecision = { accepted ->
                    manualDecision = null
                    next = accepted
                    answered.countDown()
                    refreshLogButtons()
                }
                refreshLogButtons()
            }
        }
        try {
            answered.await()
        } catch (error: InterruptedException) {
            stopped.set(true)
            throw error
        }
        if (stopped.get()) throw InterruptedException()
        return next
    }

    private fun startEeprom() {
        val selected = pane.selection ?: return
        clearLog()
        flashStatus.setText(R.string.eeprom_identify)
        val timing = loadTiming()
        val key = savedPassword(MemoryArea.EEPROM)
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = startedAt + FlashTiming.previewEepromMillis(eepromPackets(selected.blocks), timing, key, write = true)
        setProgress(0, selected.blocks.sumOf { it.data.size }, R.string.eeprom_write_progress)
        updateCountdown.run()
        launch {
            var readFailures = 0
            val exchange = CameraBootExchange(applicationContext, timing, onCommand = ::showFlashCommand, onReply = {
                if (it.status == OpticalReply.Status.UNREADABLE) readFailures++
                log(formatter.format(it))
            })
            val bytes = writeEeprom(GekkoFlashLink(exchange, key, MemoryArea.EEPROM), selected.blocks, timing)
            finishWrite(R.string.eeprom_done, startedAt, bytes, readFailures)
        }
    }

    private fun writeEeprom(
        link: GekkoFlashLink, blocks: List<FlashBlock>, timing: TransmissionSettings,
        info: BootDeviceInfo = link.connectDevice(),
    ): Int {
        val total = blocks.sumOf { it.data.size }
        var bytes = 0
        var remaining = 0L
        val packetTimes = ArrayDeque<Long>()
        EepromTransfer(link).run(blocks, write = true, info = info, onPlan = { packets ->
            packetTimes.addAll(packets.map { FlashTiming.eepromPacketMillis(it, timing, write = true) })
            remaining = packetTimes.sum()
            val left = remaining
            post {
                setProgress(0, total, R.string.eeprom_write_progress)
                updateEstimate(left)
            }
        }, onDone = { packet, confirmedByRead ->
            remaining -= packetTimes.removeFirst()
            bytes += packet.data.size
            val left = remaining
            val done = bytes
            post {
                if (confirmedByRead) appendLog(getString(R.string.flash_confirmed_by_read, packet.data.size,
                    flashAddress(packet.address)))
                setProgress(done, total, R.string.eeprom_write_progress)
                updateEstimate(left)
            }
        }, retry = { failure -> awaitPacketRetry(failure, remaining) })
        return bytes
    }

    private fun startRecovery() {
        val memory = area
        val selected = pane.selection ?: return
        val isFlash = memory == MemoryArea.FLASH
        val timing = loadTiming()
        val key = savedPassword(memory)
        val source = FlashSource(selected.blocks)
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = startedAt + if (isFlash) FlashTiming.previewBackupMillis(source, timing, key)
            else FlashTiming.previewEepromMillis(eepromPackets(selected.blocks), timing, key, write = false)
        if (isFlash) previewPageMap(selected.blocks)
        progressCount.text = ""
        flashStatus.setText(R.string.vkp_recovery_read)
        updateCountdown.run()
        var export: RecoveryExport? = null
        launch(onSuccess = { export?.let(::saveRecovery) }) {
            val optical = CameraBootExchange(applicationContext, timing, onCommand = ::showFlashCommand, onReply = { reply ->
                log(formatter.format(reply))
            })
            val link = GekkoFlashLink(optical, key, memory)
            val packetTimes = ArrayDeque<Long>()
            var remaining = 0L
            fun startPlan(times: List<Long>) {
                packetTimes.addAll(times)
                remaining = times.sum()
                val left = remaining
                post { updateEstimate(left) }
            }
            fun advance(): Long {
                remaining -= packetTimes.removeFirst()
                return remaining
            }
            val current = if (isFlash) {
                var total = 0
                VerifiedFlash(link, journal).backup(source,
                    onPlan = { geometry, packets, count ->
                        total = count
                        startPlan(packets.map { FlashTiming.estimateReadMillis(it, timing) })
                        post {
                            pageMap.showPlan(geometry, packets.map { it.address until it.address + it.count })
                            setProgress(0, total, R.string.backup_progress)
                        }
                    },
                    onReadStart = { index -> post { pageMap.begin(index) } },
                    onRead = { index, done ->
                        val left = advance()
                        post { pageMap.finish(index); setProgress(done, total, R.string.backup_progress); updateEstimate(left) }
                    })
            } else {
                var done = 0
                val total = selected.blocks.sumOf { it.data.size }
                EepromTransfer(link).run(selected.blocks, write = false,
                    onPlan = { packets ->
                        startPlan(packets.map { FlashTiming.eepromPacketMillis(it, timing, write = false) })
                        post { setProgress(0, total, R.string.eeprom_backup_progress) }
                    },
                    onDone = { packet, _ ->
                        done += packet.data.size
                        val count = done
                        val left = advance()
                        post { setProgress(count, total, R.string.eeprom_backup_progress); updateEstimate(left) }
                    }, retry = { false })
            }
            val changes = memoryDelta(selected.blocks, current, memory).vkpRecovery(memory)
            if (changes.isNotEmpty()) export = recoveryExport(selected.name, changes)
            val message = if (export == null) getString(R.string.memory_matches)
                else getString(R.string.vkp_recovery_ready, changes.size)
            post {
                appendLog(message)
                timeEstimate.text = ""
            }
            message
        }
    }

    private fun startMemoryBackup(
        timing: TransmissionSettings, flashKey: String, eepromKey: String, areas: Set<MemoryArea>,
    ) {
        pendingBackup = null
        reportView.setText(R.string.memory_backup_read)
        launch(onSuccess = { createDocument(EXPORT_MEMORY_BACKUP, "application/zip", "indigo-backup.zip") }) {
            val optical = CameraBootExchange(applicationContext, timing, onCommand = { command ->
                formatter.commandStatus(command)?.let { status -> post { reportView.text = status } }
            })
            val files = readMemoryBackup(optical, flashKey, eepromKey, areas)
            post { pendingBackup = files }
            getString(R.string.memory_backup_ready)
        }
    }

    private fun renderStep(step: VerifiedFlash.Step) {
        when (step) {
            VerifiedFlash.Step.Identify -> flashStatus.setText(R.string.flash_identify)
            VerifiedFlash.Step.Prepare -> flashStatus.setText(R.string.flash_prepare)
            VerifiedFlash.Step.DisableEntry -> flashStatus.setText(R.string.flash_disable)
            VerifiedFlash.Step.PrepareSecondPage -> flashStatus.setText(R.string.flash_fallback)
            VerifiedFlash.Step.EnableEntry -> flashStatus.setText(R.string.flash_enable)
            is VerifiedFlash.Step.Write -> flashStatus.text = getString(R.string.flash_write, step.pages, flashAddress(step.address))
            is VerifiedFlash.Step.Plan -> pageMap.showPlan(step.geometry,
                step.packets.map { it.address until it.address + it.data.size })
            is VerifiedFlash.Step.PacketStarted -> pageMap.begin(step.index)
            is VerifiedFlash.Step.ConfirmedByRead ->
                appendLog(getString(R.string.flash_confirmed_by_read, step.bytes, flashAddress(step.address)))
            is VerifiedFlash.Step.Verified -> {
                if (step.packetsDone > 0) pageMap.finish(step.packetsDone - 1)
                setProgress(step.done, step.total)
            }
        }
    }

    private fun showFlashCommand(reply: GekkoBootReply) {
        formatter.commandStatus(reply)?.let { status -> post { flashStatus.text = status } }
    }

    private fun awaitPacketRetry(failure: FlashPacketFailure, remaining: Long): Boolean {
        val decided = CountDownLatch(1)
        val repeat = AtomicBoolean(false)
        runOnUiThread {
            if (isFinishing || isDestroyed || !started) {
                decided.countDown()
            } else {
                if (area == MemoryArea.FLASH) pageMap.pause()
                timeEstimate.removeCallbacks(updateCountdown)
                timeEstimate.text = ""
                if (!failure.unreadable) appendLog(getString(R.string.frame_wrong_reply))
                flashStatus.text = packetFailureMessage(failure)
                showPacketWarning(failure) { accepted ->
                    if (accepted) updateEstimate(remaining)
                    repeat.set(accepted)
                    decided.countDown()
                }
            }
        }
        decided.await()
        return repeat.get()
    }

    internal fun showPacketWarning(failure: FlashPacketFailure, onDecision: (Boolean) -> Unit) {
        var repeat = false
        retryDialog = AlertDialog.Builder(this)
            .setTitle(R.string.flash_packet_warning)
            .setMessage(packetFailureMessage(failure))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.flash_retry_packet) { _, _ -> repeat = true }
            .create().apply {
                setOnDismissListener {
                    retryDialog = null
                    onDecision(repeat)
                }
                show()
            }
    }

    private fun packetFailureMessage(failure: FlashPacketFailure): String =
        getString(if (failure.unreadable) R.string.flash_packet_unreadable else R.string.flash_packet_mismatch,
            flashAddress(failure.address))

    private fun updateEstimate(remaining: Long) {
        val now = SystemClock.elapsedRealtime()
        if (operationStartedAt == null) operationStartedAt = now
        deadlineMillis = now + remaining
        timeEstimate.removeCallbacks(updateCountdown)
        updateCountdown.run()
    }

    private fun finishEstimate(failed: Boolean) {
        if (area == MemoryArea.FLASH) pageMap.pause()
        timeEstimate.removeCallbacks(updateCountdown)
        if (failed) timeEstimate.text = ""
        operationStartedAt = null
    }

    private fun formatTime(millis: Long): String {
        val seconds = (millis + 999) / 1000
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun previewPageMap(blocks: List<FlashBlock>) {
        pageMap.showPlan(FlashGeometry.indigo17, blocks.map { it.address until it.address + it.data.size })
    }

    private fun setProgress(done: Int, total: Int, countLabel: Int = R.string.flash_progress) {
        progressCount.text = getString(countLabel, done, total)
    }

    private fun startDiagnostic(mode: Diagnostic) {
        val timing = readTiming() ?: return
        val memory = area
        val storedKey = if (mode == Diagnostic.INFO) "" else readPassword(memory) ?: return
        val key = storedKey.ifEmpty { memory.stockPassword }
        reportView.setText(when (mode) {
            Diagnostic.TUNE -> R.string.tune_working
            Diagnostic.TEST -> R.string.test_working
            Diagnostic.INFO -> R.string.info_working
        })
        launch {
            when (mode) {
                Diagnostic.TUNE -> runAutotune(timing, key, memory)
                Diagnostic.TEST -> formatter.linkReport(timing.duration, testUnlock(timing, key, memory))
                Diagnostic.INFO -> {
                    val link = GekkoFlashLink(CameraBootExchange(applicationContext, timing))
                    val info = try {
                        link.deviceInfo()
                    } catch (_: NoBootReply) {
                        return@launch getString(R.string.info_failed)
                    }
                    formatter.deviceInfo(info)
                }
            }
        }
    }

    private fun runAutotune(timing: TransmissionSettings, key: String, memory: MemoryArea): String {
        val delay = try {
            FlashCalibration.averageNanos(CameraBootExchange(applicationContext, timing).measureExposureDelays())
        } catch (_: NoBootReply) {
            null
        }
        if (delay == null) return formatter.linkReport(null, null, autotune = true)
        val tuned = try {
            FlashCalibration.tunedSettings(timing, delay)
        } catch (_: IllegalArgumentException) {
            return formatter.linkReport(null, null, autotune = true, meanExposure = delay)
        }
        val value = TimingValue.format(tuned.duration)
        val applied = CountDownLatch(1)
        runOnUiThread {
            try {
                if (!isDestroyed) duration.setText(value)
            } finally {
                applied.countDown()
            }
        }
        applied.await()
        val reply = testUnlock(tuned.copy(preparation = 350_000_000), key, memory)
        return formatter.linkReport(tuned.duration, reply, autotune = true, meanExposure = delay)
    }

    private fun testUnlock(timing: TransmissionSettings, key: String, memory: MemoryArea): OpticalReply? {
        val expected = GekkoBootReply(memory.unlock)
        var report: OpticalReply? = null
        val probe = CameraBootExchange(applicationContext, timing, onReply = { report = it })
        try {
            probe.exchange(expected.request(password = key), expected)
        } catch (_: NoBootReply) {
            // The exchange already reported the camera timing, if it was available.
        }
        return report
    }

    private fun requestCamera(action: () -> Unit) {
        if (worker != null || permissionAction != null || transportBusy.get()) return
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) action()
        else {
            permissionAction = action
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != CAMERA_PERMISSION) return
        val action = permissionAction
        permissionAction = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) action?.invoke()
        else showStatus(R.string.camera_denied)
    }

    private fun launch(onSuccess: (() -> Unit)? = null, action: () -> String) {
        if (!transportBusy.compareAndSet(false, true)) return
        val origin = screen
        worker = Thread({
            var failed = false
            val result = try {
                action()
            } catch (_: InterruptedException) {
                failed = true
                getString(R.string.operation_cancelled)
            } catch (error: FlashPacketFailure) {
                failed = true
                getString(R.string.operation_failed, packetFailureMessage(error))
            } catch (error: Exception) {
                failed = true
                getString(R.string.operation_failed, failureDescription(error))
            } finally {
                transportBusy.set(false)
            }
            post {
                worker = null
                manualDecision = null
                if (origin == Screen.FLASH) {
                    flashStatus.text = result
                    finishEstimate(failed)
                    refreshPending()
                } else {
                    reportView.text = result
                    refreshControls()
                }
                if (!failed) onSuccess?.invoke()
            }
        }, "Indigo optical session").also { it.start() }
        refreshControls()
    }

    private fun stopOperation() {
        worker?.interrupt()
        showStatus(R.string.stopping)
    }

    private fun refreshPending() {
        val status = panes.getValue(MemoryArea.FLASH).status
        pending = try {
            journal.load() != null
        } catch (_: Exception) {
            status.text = getString(R.string.operation_failed, getString(R.string.flash_invalid_journal))
            true
        }
        if (pending && status.text.isEmpty()) status.setText(R.string.pending_hint)
        refreshControls()
    }

    private fun refreshControls() {
        val busy = worker != null
        val flash = area == MemoryArea.FLASH
        val recovery = tab == Tab.FLASH && pending && !manualMode
        val controls = pane
        val ready = !controls.readingFile && controls.selection != null
        refreshLogButtons()
        updateBackCallback(busy || screen != Screen.FLASH)
        toolbar.menu.let { for (i in 0 until it.size()) it.getItem(i).isEnabled = !busy }
        tabs.values.forEach { it.isEnabled = !busy }
        controls.picker.isEnabled = !busy && !controls.readingFile
        if (tab == Tab.PATCH) {
            val loaded = !controls.readingFile && patchSelection != null
            val writable = loaded && !pending && (!manualMode || patchSelection?.patch?.touchesResetPage() == false)
            controls.write.isEnabled = busy || writable
            controls.write.setText(if (busy) R.string.cancel else R.string.start_flash)
            patchRollback.isEnabled = !busy && writable
            if (pending && !busy && controls.status.text.isEmpty()) controls.status.setText(R.string.patch_pending)
            if (!pending && controls.status.text == getString(R.string.patch_pending)) controls.status.text = ""
        } else {
            controls.picker.setText(when {
                recovery -> R.string.pick_recovery_hex
                flash -> R.string.pick_hex
                else -> R.string.pick_eep
            })
            val writable = ready && (!manualMode ||
                runCatching { manualPackets(checkNotNull(controls.selection).blocks, area) }.isSuccess)
            controls.backup.isEnabled = !busy && !manualMode && !recovery && ready
            controls.write.isEnabled = busy || !controls.readingFile && (recovery || writable)
            controls.write.setText(when {
                busy -> R.string.cancel
                recovery && useRecoveryFile -> R.string.restore_flash
                recovery -> R.string.resume_flash
                else -> R.string.start_flash
            })
        }
        listOf(duration, correction, preparation, password, eepromPassword, save, tune, test, info, manualConfirm)
            .forEach { it.isEnabled = !busy }
        fullBackup.isEnabled = !busy
        stopTest.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun log(message: String) = post { appendLog(message) }
    private fun appendLog(message: String, panel: MemoryPane = pane) {
        val lines = panel.logLines
        if (lines.size == 240) lines.removeFirst()
        lines.addLast("${clock.format(Date())}  $message")
        runCatching { panel.logFile.writeText(lines.joinToString("\n", postfix = "\n")) }
        if (panel === pane) renderLog()
    }

    private fun renderLog() {
        val panel = pane
        val previousPosition = panel.logScroll.scrollY
        val atEnd = !panel.logScroll.canScrollVertically(1)
        panel.logView.text = panel.logLines.joinToString("\n\n")
        if (atEnd) panel.logView.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                view.removeOnLayoutChangeListener(this)
                if (panel.logScroll.scrollY == previousPosition) {
                    panel.logScroll.scrollTo(0, (panel.logView.height - panel.logScroll.height).coerceAtLeast(0))
                }
            }
        })
        refreshLogButtons()
    }

    private fun refreshLogButtons() {
        for (panel in panes.values + patchPane) {
            val waiting = manualDecision != null && panel === pane
            panel.copyLog.setText(if (manualMode) R.string.manual_repeat else R.string.log_copy)
            panel.exportLog.setText(if (manualMode) R.string.manual_next else R.string.log_save)
            panel.copyLog.isEnabled = if (manualMode) waiting else panel.logLines.isNotEmpty()
            panel.exportLog.isEnabled = if (manualMode) waiting else worker == null && panel.logLines.isNotEmpty()
        }
    }

    private fun clearLog() {
        logLines.clear()
        runCatching { logFile.writeText("") }
        renderLog()
    }

    private fun saveDocument(uri: Uri, contents: String, result: Int, panel: MemoryPane): Int {
        val message = try {
            checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(contents) }
            result
        } catch (_: Exception) {
            R.string.file_save_error
        }
        panel.status.setText(message)
        return message
    }

    private fun describeFile(file: Selection, memory: MemoryArea) {
        if (manualMode) {
            panes.getValue(memory).fileDetails.text = try {
                val packets = manualPackets(file.blocks, memory)
                getString(if (memory == MemoryArea.FLASH) R.string.manual_file_pages else R.string.manual_file_packets,
                    packets.size, file.blocks.sumOf { it.data.size })
            } catch (error: InvalidFlashData) {
                failureDescription(error)
            }
            return
        }
        val timing = loadTiming()
        val key = savedPassword(memory)
        val details = if (memory == MemoryArea.FLASH) {
            getString(R.string.file_checked, file.blocks.size, file.blocks.sumOf { it.data.size },
                formatTime(FlashTiming.previewMillis(file.blocks, timing, key)))
        } else {
            val packets = eepromPackets(file.blocks)
            getString(R.string.eeprom_file_checked, packets.size, file.blocks.sumOf { it.data.size },
                formatTime(FlashTiming.previewEepromMillis(packets, timing, key, write = true)))
        }
        panes.getValue(memory).fileDetails.text = details
    }

    private fun copyLog() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), logView.text))
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    private fun loadTiming() = TransmissionSettings(prefs.getLong("bit", 50_000_000),
        prefs.getLong("correction", 0), prefs.getLong("preparation", 1_000_000_000))
    private fun saveTiming(timing: TransmissionSettings, flashKey: String, eepromKey: String) {
        prefs.edit().putLong("bit", timing.duration).putLong("correction", timing.correction)
            .putLong("preparation", timing.preparation).putString("flashPassword", flashKey)
            .putString("eepromPassword", eepromKey).apply()
    }
    private fun savedPassword(memory: MemoryArea): String = prefs.getString(
        if (memory == MemoryArea.FLASH) "flashPassword" else "eepromPassword", "").orEmpty().ifEmpty { memory.stockPassword }
    private fun readPassword(memory: MemoryArea): String? =
        (if (memory == MemoryArea.FLASH) password else eepromPassword).text.toString().also { key ->
            if (key.length > 29 || key.any { it !in ' '..'~' }) {
                val message = if (memory == MemoryArea.FLASH) R.string.flash_password_invalid else R.string.eeprom_password_invalid
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                return null
            }
        }
    private fun readTiming(): TransmissionSettings? = try {
        TransmissionSettings.parse(duration.text.toString(), correction.text.toString(), preparation.text.toString()).also {
            require(it.duration in FlashCalibration.supportedDuration)
        }
    } catch (_: IllegalArgumentException) {
        Toast.makeText(this, R.string.timing_invalid, Toast.LENGTH_LONG).show()
        null
    }
    private fun showTiming(timing: TransmissionSettings) {
        duration.setText(TimingValue.format(timing.duration))
        correction.setText(TimingValue.format(timing.correction))
        preparation.setText(BigDecimal.valueOf(timing.preparation, 9).stripTrailingZeros().toPlainString())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        panes.getValue(MemoryArea.FLASH).selection?.let { outState.putString("hexUri", it.uri.toString()) }
        panes.getValue(MemoryArea.EEPROM).selection?.let { outState.putString("eepUri", it.uri.toString()) }
        outState.putBoolean("eepromTab", tab == Tab.EEPROM)
        outState.putBoolean("flashTab", tab == Tab.FLASH)
        patchSelection?.let { outState.putString("patchUri", it.uri.toString()) }
        outState.putBoolean("recoveryFile", useRecoveryFile)
        pendingRecovery?.let { recovery ->
            outState.putBundle("vkpRecovery", Bundle().apply {
                putString("name", recovery.name)
                putString("text", recovery.text)
                putInt("resumeResult", recovery.resumeResult)
            })
        }
        pendingBackup?.let { files ->
            outState.putBundle("memoryBackup", Bundle().apply { files.forEach { (name, text) -> putString(name, text) } })
        }
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        started = true
    }

    override fun onStop() {
        started = false
        worker?.interrupt()
        backupDialog?.dismiss()
        retryDialog?.dismiss()
        mismatchDialog?.dismiss()
        timeEstimate.removeCallbacks(updateCountdown)
        super.onStop()
    }

    override fun onDestroy() {
        updateBackCallback(false)
        (screenViews.remove(Screen.HELP) as? WebView)?.let { help ->
            (help.parent as? ViewGroup)?.removeView(help)
            help.destroy()
        }
        super.onDestroy()
    }

    private fun showStatus(message: Int) {
        if (screen == Screen.SETTINGS) reportView.setText(message) else flashStatus.setText(message)
    }

    private fun failureDescription(error: Exception): String = when (error) {
        is LocalizedFailure -> getString(error.messageId, *error.messageArgs)
        is NoBootReply -> error.command?.let {
            getString(R.string.flash_command_reply, "%02X".format(Locale.ROOT, it.code))
        } ?: getString(R.string.flash_camera_timeout)
        is FlashReadRejected -> getString(R.string.frame_refused, flashAddress(error.address))
        is MultiplePageSpans -> getString(R.string.file_multiple_spans, flashAddress(error.page))
        is RecoveryPagesMismatch -> getString(R.string.file_recovery_pages)
        is TorchHardware.Unavailable, is CameraAccessException -> getString(R.string.flash_camera_unavailable)
        else -> getString(R.string.operation_unknown)
    }
    private fun post(action: () -> Unit) = runOnUiThread { if (!isDestroyed) action() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun color(id: Int) = getColor(id)
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun spaced(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    private fun label(text: String, size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color(if (muted) R.color.muted else R.color.ink))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f)
    }
    private fun operationLabel(size: Float, muted: Boolean = false) = label("", size, muted = muted).apply {
        visibility = View.GONE
    }
    private fun logText(text: String) = label(text, 13f).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }
    private fun panel(content: (LinearLayout) -> Unit) = column().apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(color(R.color.panel))
            setStroke(dp(1), color(R.color.border))
        }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        content(this)
    }
    private fun scroll(content: (LinearLayout) -> Unit) = ScrollView(this).apply {
        isFillViewport = true
        addView(column().apply {
            setPadding(dp(16), dp(14), dp(16), dp(16))
            content(this)
        })
    }
    private fun button(title: Int, secondary: Boolean = false, action: () -> Unit) = Button(this).apply {
        setText(title)
        isAllCaps = false
        minHeight = dp(48)
        if (!secondary) {
            val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
            backgroundTintList = ColorStateList(states, intArrayOf(color(R.color.border), color(R.color.accent)))
            setTextColor(ColorStateList(states, intArrayOf(color(R.color.muted), color(R.color.on_accent))))
        }
        setOnClickListener { action() }
    }
    private fun input(parent: LinearLayout, title: Int, signed: Boolean = false, secret: Boolean = false): EditText {
        val field = EditText(this).apply {
            id = View.generateViewId()
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                (if (signed) InputType.TYPE_NUMBER_FLAG_SIGNED else 0)
            setSingleLine(true)
        }
        parent.addView(label(getString(title), 13f, muted = true).apply { labelFor = field.id }, spaced(10))
        parent.addView(field, LinearLayout.LayoutParams(-1, -2))
        return field
    }

    private companion object {
        const val PICK_HEX = 1
        const val EXPORT_LOG = 3
        const val CAMERA_PERMISSION = 4
        const val PICK_EEP = 6
        const val EXPORT_EEPROM_LOG = 8
        const val EXPORT_VKP_RECOVERY = 9
        const val EXPORT_MEMORY_BACKUP = 11
        const val PICK_VKP = 12
        const val EXPORT_PATCH_LOG = 13
        val transportBusy = AtomicBoolean()
    }
}

private val MemoryArea.logName get() = if (this == MemoryArea.FLASH) "indigo-flash.log" else "indigo-eeprom.log"
