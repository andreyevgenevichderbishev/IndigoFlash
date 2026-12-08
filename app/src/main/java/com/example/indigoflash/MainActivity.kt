package com.example.indigoflash

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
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
import android.widget.Spinner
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
    private enum class Screen { FLASH, SETTINGS, DETAILS, HELP }
    private enum class Diagnostic { TUNE, TEST, INFO }
    private data class Selection(val uri: Uri, val name: String, val blocks: List<FlashBlock>)

    private val prefs by lazy { getSharedPreferences("optical-timing", Context.MODE_PRIVATE) }
    private val receiverPreferences by lazy { ReceiverPreferences(this) }
    private val journal by lazy { AndroidFlashJournal(applicationContext) }
    private val formatter by lazy { FlashReplyFormatter(this) }
    private val logLines = ArrayDeque<String>()
    private val logFile by lazy { File(filesDir, "indigo-flash.log") }
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val screenViews = mutableMapOf<Screen, View>()
    private var screen = Screen.FLASH
    private var previousScreen = Screen.FLASH
    private var selection: Selection? = null
    private var readingFile = false
    private var pending = false
    private var useRecoveryFile = false
    private var worker: Thread? = null
    private var permissionAction: (() -> Unit)? = null
    private var cameraDialog: AlertDialog? = null
    private var retryDialog: AlertDialog? = null
    private var backupText: String? = null
    @Volatile private var lastOpticalReply: OpticalReply? = null
    private var pendingCsvReply: OpticalReply? = null
    private var started = false
    private var backRegistered = false
    private val backCallback by lazy { OnBackInvokedCallback(::navigateBack) }

    private lateinit var toolbar: Toolbar
    private lateinit var host: FrameLayout
    private lateinit var picker: Button
    private lateinit var backup: Button
    private lateinit var write: Button
    private lateinit var selectedFile: TextView
    private lateinit var fileDetails: TextView
    private lateinit var flashStatus: TextView
    private lateinit var pageMap: FlashPageMap
    private lateinit var progressCount: TextView
    private lateinit var timeEstimate: TextView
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
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var copyLog: Button
    private lateinit var exportLog: Button
    private lateinit var duration: EditText
    private lateinit var correction: EditText
    private lateinit var preparation: EditText
    private lateinit var password: EditText
    private lateinit var cameraChoice: Button
    private lateinit var cameraOptions: Button
    private lateinit var detailsButton: Button
    private lateinit var save: Button
    private lateinit var tune: Button
    private lateinit var test: Button
    private lateinit var info: Button
    private lateinit var stopTest: Button
    private lateinit var reportView: TextView

    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(newBase.indigoLocalized())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        screenViews[Screen.FLASH] = flashScreen()
        screenViews[Screen.SETTINGS] = settingsScreen()
        show(Screen.FLASH)
        backupText = savedInstanceState?.getString("backupHex")
        runCatching { logFile.readLines().takeLast(240) }.getOrNull()?.let { previous ->
            logLines.addAll(previous)
            renderLog()
        }
        refreshPending()
        savedInstanceState?.getString("hexUri")?.let {
            if (!pending || savedInstanceState.getBoolean("recoveryFile")) loadHex(Uri.parse(it))
        }
    }

    private fun flashScreen() = column().apply {
        addView(flashContent(), LinearLayout.LayoutParams(-1, 0, 1f))
        addView(flashOperationDock())
    }

    private fun flashContent() = scroll { body ->
        body.addView(panel { card ->
            card.addView(label(getString(R.string.firmware_file), 18f, bold = true))
            selectedFile = label(getString(R.string.no_file), 17f, bold = true).apply {
                setTextIsSelectable(true)
                tag = "selected_hex"
            }
            card.addView(selectedFile, spaced(10))
            fileDetails = label("", 13f, muted = true)
            card.addView(fileDetails, spaced(2))
            picker = button(R.string.pick_hex, secondary = true, ::pickHex)
            card.addView(picker, spaced(12))
            backup = button(R.string.backup_create, secondary = true) { requestCamera(::startBackup) }
            card.addView(backup, spaced(4))
            write = button(R.string.start_flash) {
                if (worker != null) stopOperation() else requestCamera(::startFlash)
            }
            card.addView(write, spaced(6))
        })
        body.addView(panel { card ->
            card.addView(label(getString(R.string.log_title), 18f, bold = true), LinearLayout.LayoutParams(-1, -2))
            val actions = LinearLayout(this@MainActivity)
            copyLog = button(R.string.log_copy, secondary = true, ::copyLog).apply { isEnabled = false }
            actions.addView(copyLog, LinearLayout.LayoutParams(0, -2, 1f))
            exportLog = button(R.string.log_save, secondary = true) { createDocument(EXPORT_LOG, "text/plain", "indigo-flash.txt") }
                .apply { isEnabled = false }
            actions.addView(exportLog, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
            card.addView(actions, spaced(4))
            logView = logText("").apply { tag = "reply_log" }
            logScroll = ScrollView(this@MainActivity).apply {
                tag = "reply_log_scroll"
                isFillViewport = true
                isNestedScrollingEnabled = true
                isVerticalScrollBarEnabled = true
                setBackgroundColor(color(R.color.log_background))
                addView(logView)
            }
            card.addView(logScroll, LinearLayout.LayoutParams(-1, dp(230)).apply { topMargin = dp(10) })
        }, spaced(14))
        body.addView(panel { card ->
            card.addView(label(getString(R.string.flash_map_title), 18f, bold = true))
            pageMap = FlashPageMap(this@MainActivity).apply {
                tag = "flash_page_map"
                showPlan(FlashGeometry.indigo17, emptyList())
            }
            card.addView(pageMap, LinearLayout.LayoutParams(-1, dp(184)).apply { topMargin = dp(10) })
        }, spaced(14))
    }

    private fun flashOperationDock() = column().apply {
        tag = "flash_operation_dock"
        setPadding(dp(16), dp(10), dp(16), dp(12))
        setBackgroundColor(color(R.color.panel))
        visibility = View.GONE
        flashStatus = operationLabel(14f).apply {
            tag = "flash_status"
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(flashStatus)
        progressCount = operationLabel(12f, muted = true).apply { tag = "flash_progress_count" }
        addView(progressCount, spaced(4))
        timeEstimate = operationLabel(12f, muted = true).apply { tag = "flash_eta" }
        addView(timeEstimate, spaced(2))
        val labels = listOf(flashStatus, progressCount, timeEstimate)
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
            val heading = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
            heading.addView(label(getString(R.string.timing_title), 18f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            cameraChoice = button(R.string.receiver_camera_auto_button, secondary = true, ::showCameraChoice).apply {
                tag = "receiver_camera_choice"
                maxWidth = dp(154)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            updateCameraChoice()
            heading.addView(cameraChoice, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
            card.addView(heading, LinearLayout.LayoutParams(-1, -2))
            cameraOptions = button(R.string.camera_options, secondary = true, ::showReceiverSettings).apply {
                tag = "receiver_settings"
            }
            card.addView(cameraOptions, spaced(4))
            duration = input(card, R.string.bit_duration)
            correction = input(card, R.string.timing_correction, signed = true)
            preparation = input(card, R.string.preparation)
            showTiming(loadTiming())
            save = button(R.string.save, secondary = true) {
                val timing = readTiming()
                val key = readPassword()
                if (timing != null && key != null) {
                    saveTiming(timing, key)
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
            detailsButton = button(R.string.details_title, secondary = true) { show(Screen.DETAILS) }
            card.addView(detailsButton, spaced(8))
        }, spaced(14))
        body.addView(panel { card ->
            password = input(card, R.string.flash_password, secret = true)
            password.setText(prefs.getString("flashPassword", "").orEmpty())
        }, spaced(14))
    }.apply { isFocusableInTouchMode = true }

    private fun showCameraChoice() {
        val manager = getSystemService(CameraManager::class.java)
        val cameras = try {
            manager?.let { OpticalReceiver.available(it) }.orEmpty().filter { it.hasSensorGeometry }
        } catch (_: CameraAccessException) {
            emptyList()
        } catch (_: SecurityException) {
            emptyList()
        }
        val options = listOf(getString(R.string.receiver_camera_auto)) + cameras.map { camera ->
            getString(when (camera.facing) {
                CameraCharacteristics.LENS_FACING_BACK -> R.string.receiver_camera_rear
                CameraCharacteristics.LENS_FACING_FRONT -> R.string.receiver_camera_front
                CameraCharacteristics.LENS_FACING_EXTERNAL -> R.string.receiver_camera_external
                else -> R.string.receiver_camera_id
            }, camera.id)
        }
        val ids = listOf(null) + cameras.map { it.id }
        cameraDialog = AlertDialog.Builder(this)
            .setTitle(R.string.receiver_camera_title)
            .setSingleChoiceItems(options.toTypedArray(), ids.indexOf(selectedCameraId())) { dialog, choice ->
                prefs.edit().putString(RECEIVER_CAMERA_ID, ids[choice]).apply()
                updateCameraChoice()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        cameraDialog?.setOnDismissListener { cameraDialog = null }
    }

    private fun selectedCameraId() = prefs.getString(RECEIVER_CAMERA_ID, null)

    private fun updateCameraChoice() {
        val id = selectedCameraId()
        cameraChoice.text = if (id == null) getString(R.string.receiver_camera_auto_button)
            else getString(R.string.receiver_camera_id, id)
    }

    private fun showReceiverSettings() {
        val receiver = runCatching {
            getSystemService(CameraManager::class.java)?.let { OpticalReceiver.select(it, selectedCameraId()) }
        }.getOrNull()
        val saved = receiverPreferences.load(receiver?.id)
        val sizes = listOf(null) + receiver?.sizes.orEmpty()
        val content = column().apply { setPadding(dp(20), dp(8), dp(20), dp(12)) }
        val resolution = addCameraSelector(content, R.string.camera_resolution,
            sizes.map { it?.toString() ?: getString(R.string.receiver_camera_auto) })
        resolution.setSelection(sizes.indexOf(saved.size).coerceAtLeast(0))
        resolution.isEnabled = sizes.size > 1
        val exposure = addCameraSelector(content, R.string.camera_exposure,
            ReceiverExposure.entries.map { getString(it.label) })
        exposure.isEnabled = receiver?.supportsManualExposure == true
        exposure.setSelection(if (exposure.isEnabled) saved.exposure.ordinal else ReceiverExposure.AUTO.ordinal)
        val evRange = receiver?.characteristics?.let(CameraEvRange::from)
        val fixedEv = CheckBox(this).apply {
            isChecked = saved.fixExposureCompensation
            content.addView(this, spaced(8))
        }
        val evSteps = evRange?.steps
        val evLevel = addCameraSelector(content, R.string.camera_ev_level, evRange?.let { range ->
            range.steps.map { getString(R.string.camera_ev_value, it * range.evPerStep) }
        } ?: listOf("—"))
        if (evSteps != null) evLevel.setSelection(saved.exposureCompensationSteps.coerceIn(evSteps) - evSteps.first)
        val checks = CameraProcessing.entries.associateWith { option ->
            CheckBox(this).apply {
                isChecked = option in saved.processing
                content.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        }
        fun updateCameraControls() {
            val manual = exposure.isEnabled && exposure.selectedItemPosition != ReceiverExposure.AUTO.ordinal
            fixedEv.isEnabled = evRange != null && !manual
            fixedEv.text = when {
                evRange == null -> getString(R.string.camera_option_unavailable, getString(R.string.camera_fix_ev))
                manual -> getString(R.string.camera_fix_ev_only_auto)
                else -> getString(R.string.camera_fix_ev)
            }
            evLevel.isEnabled = fixedEv.isEnabled && fixedEv.isChecked
            checks.forEach { (option, box) ->
                val supported = receiver?.let { option.supported(it.characteristics, manual) } == true
                box.isEnabled = supported
                box.text = if (supported) getString(option.label)
                    else getString(R.string.camera_option_unavailable, getString(option.label))
            }
        }
        updateCameraControls()
        fixedEv.setOnCheckedChangeListener { _, checked -> evLevel.isEnabled = fixedEv.isEnabled && checked }
        exposure.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updateCameraControls()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        cameraDialog = AlertDialog.Builder(this)
            .setTitle(R.string.camera_options)
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.save) { _, _ ->
                receiverPreferences.save(receiver?.id, ReceiverSettings(
                    sizes.getOrNull(resolution.selectedItemPosition),
                    if (exposure.isEnabled) ReceiverExposure.entries[exposure.selectedItemPosition] else saved.exposure,
                    checks.filterValues { it.isChecked }.keys,
                    fixedEv.isChecked,
                    evSteps?.let { it.first + evLevel.selectedItemPosition } ?: saved.exposureCompensationSteps,
                ))
            }.show()
        cameraDialog?.setOnDismissListener { cameraDialog = null }
    }

    private fun addCameraSelector(parent: LinearLayout, title: Int, choices: List<String>): Spinner {
        val spinner = Spinner(this).apply {
            id = View.generateViewId()
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, choices).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }
        parent.addView(label(getString(title), 14f).apply { labelFor = spinner.id }, spaced(8))
        parent.addView(spinner, LinearLayout.LayoutParams(-1, -2))
        return spinner
    }

    private fun detailsScreen() = scroll { body ->
        val reply = lastOpticalReply
        val report = DetailedOpticalReport(this)
        body.addView(panel { card ->
            card.addView(label(reply?.let(report::describe) ?: getString(R.string.details_empty), 14f).apply {
                setTextIsSelectable(true)
            })
            reply?.details?.graph?.let { graph ->
                card.addView(label(getString(R.string.details_graph), 16f, bold = true), spaced(12))
                card.addView(TraceGraphView(this, graph), LinearLayout.LayoutParams(-1, dp(180)))
            }
            if (reply?.details != null) {
                card.addView(button(R.string.details_save_csv, secondary = true) {
                    pendingCsvReply = reply
                    createDocument(EXPORT_CSV, "text/csv", "indigo-flash-${reply.expected.command.name.lowercase(Locale.ROOT)}.csv")
                }, spaced(8))
            }
        })
        body.addView(panel { card ->
            card.addView(label(getString(R.string.details_camera_list), 17f, bold = true))
            val list = label("", 13f, muted = true).apply { setTextIsSelectable(true) }
            card.addView(list, spaced(8))
            Thread({ val information = report.cameras(); post { list.text = information } }, "Camera diagnostics").start()
        }, spaced(12))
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
        val view = when (target) {
            Screen.HELP -> screenViews.getOrPut(target, ::helpScreen)
            Screen.DETAILS -> detailsScreen()
            else -> screenViews.getValue(target)
        }
        host.addView(view, FrameLayout.LayoutParams(-1, -1))
        toolbar.title = when (target) {
            Screen.FLASH -> getString(R.string.app_name)
            Screen.SETTINGS -> getString(R.string.settings)
            Screen.DETAILS -> getString(R.string.details_title)
            Screen.HELP -> getString(R.string.help)
        }
        toolbar.navigationIcon = if (target == Screen.FLASH) null else getDrawable(R.drawable.ic_back)
        toolbar.menu.clear()
        if (target == Screen.FLASH) menu(R.string.settings, R.drawable.ic_settings) { show(Screen.SETTINGS) }
        if (target != Screen.HELP) menu(R.string.help, R.drawable.ic_help) { show(Screen.HELP) }
        if (target == Screen.FLASH) selection?.let(::describeFile)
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
        else if (screen == Screen.DETAILS) show(Screen.SETTINGS)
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
    private fun pickHex() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }, PICK_HEX)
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
            if (request == EXPORT_BACKUP) backupText = null
            if (request == EXPORT_CSV) pendingCsvReply = null
            showStatus(R.string.file_picker_unavailable)
        }
    }

    @Deprecated("Handles results from the system document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data?.takeIf { resultCode == RESULT_OK }
        when (requestCode) {
            PICK_HEX -> if (uri != null) {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                loadHex(uri)
            }
            EXPORT_BACKUP -> {
                val contents = backupText
                backupText = null
                if (uri != null && contents != null) saveDocument(uri, contents, R.string.backup_saved)
            }
            EXPORT_LOG -> if (uri != null) saveDocument(uri, logLines.joinToString("\n", postfix = "\n"), R.string.log_saved)
            EXPORT_CSV -> {
                val reply = pendingCsvReply
                pendingCsvReply = null
                if (uri != null && reply?.details != null) exportCsv(uri, reply)
            }
        }
    }

    private fun exportCsv(uri: Uri, reply: OpticalReply) {
        val report = checkNotNull(reply.details)
        Thread({
            val result = try {
                checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { report.writeCsv(reply, it) }
                R.string.details_csv_saved
            } catch (_: Exception) {
                R.string.file_save_error
            }
            post { Toast.makeText(this, result, Toast.LENGTH_LONG).show() }
        }, "Camera report CSV").start()
    }

    private fun loadHex(uri: Uri) {
        if (worker != null || readingFile) return
        val recoveryFile = pending
        readingFile = true
        selection = null
        useRecoveryFile = false
        selectedFile.setText(R.string.file_loading)
        fileDetails.text = ""
        previewPageMap(emptyList())
        progressCount.text = ""
        timeEstimate.text = ""
        refreshControls()
        Thread({
            val loaded = runCatching {
                val records = checkNotNull(contentResolver.openInputStream(uri)).bufferedReader().use(IntelHex::parse)
                val blocks = IntelHex.pageSpans(records, FlashGeometry.indigo17)
                if (recoveryFile) requireRecoveryPages(blocks, journal.load() ?: throw RecoveryPagesMismatch())
                val providerName = if (uri.scheme == "content") runCatching {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    }
                }.getOrNull() else null
                val name = (providerName?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty())
                    .substringAfterLast('/').substringAfterLast('\\')
                Selection(uri, name, blocks)
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                readingFile = false
                selection = loaded.getOrNull()
                val file = selection
                if (file != null) {
                    useRecoveryFile = recoveryFile
                    selectedFile.text = file.name
                    describeFile(file)
                    flashStatus.text = ""
                    previewPageMap(file.blocks)
                } else {
                    selectedFile.setText(R.string.no_file)
                    val error = loaded.exceptionOrNull()
                    fileDetails.text = when (error) {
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

    private fun startFlash() {
        val source = if (pending && !useRecoveryFile) null else FlashSource(selection?.blocks ?: return)
        clearLog()
        previewPageMap(source?.blocks.orEmpty())
        progressCount.text = ""
        flashStatus.setText(R.string.flash_identify)
        val timing = loadTiming()
        val cameraId = selectedCameraId()
        val key = savedPassword()
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = source?.let { startedAt + FlashTiming.previewMillis(it.blocks, timing, key) } ?: 0L
        updateCountdown.run()
        launch {
            val packetTimes = ArrayDeque<Long>()
            var remaining = 0L
            var bytes = 0
            var readFailures = 0
            val exchange = CameraBootExchange(applicationContext, timing, cameraId, onCommand = ::showFlashCommand, onReply = { reply ->
                retainReply(reply)
                if (reply.failedRead) readFailures++
                log(formatter.format(reply))
            })
            VerifiedFlash(GekkoFlashLink(exchange, key), journal, retry = { failure ->
                awaitPacketRetry(failure, remaining)
            }) { step ->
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
            }.run(source)
            val summary = getString(R.string.flash_summary, formatTime(SystemClock.elapsedRealtime() - startedAt),
                bytes, readFailures)
            post {
                appendLog(getString(R.string.flash_done))
                appendLog(summary)
                finishEstimate(false)
                timeEstimate.text = summary
            }
            getString(R.string.flash_done)
        }
    }

    private fun startBackup() {
        val selected = selection ?: return
        val source = FlashSource(selected.blocks)
        clearLog()
        flashStatus.setText(R.string.flash_identify)
        val timing = loadTiming()
        val cameraId = selectedCameraId()
        val key = savedPassword()
        val startedAt = SystemClock.elapsedRealtime()
        operationStartedAt = startedAt
        deadlineMillis = startedAt + FlashTiming.previewBackupMillis(source, timing, key)
        setProgress(0, selected.blocks.size, R.string.backup_progress)
        previewPageMap(selected.blocks)
        updateCountdown.run()
        launch(onSuccess = {
            createDocument(EXPORT_BACKUP, "application/octet-stream", selected.name.substringBeforeLast('.') + "-restore.hex")
        }) {
            var readFailures = 0
            val packetTimes = ArrayDeque<Long>()
            var remaining = 0L
            var total = selected.blocks.size
            val exchange = CameraBootExchange(applicationContext, timing, cameraId, onCommand = ::showFlashCommand, onReply = { reply ->
                retainReply(reply)
                if (reply.failedRead) readFailures++
                log(formatter.format(reply))
            })
            val pages = VerifiedFlash(GekkoFlashLink(exchange, key), journal).backup(source,
                onPlan = { geometry, packets, pageCount ->
                    packetTimes.addAll(packets.map { FlashTiming.estimateReadMillis(it, timing) })
                    remaining = packetTimes.sum()
                    total = pageCount
                    val left = remaining
                    post {
                        flashStatus.setText(R.string.backup_working)
                        pageMap.showPlan(geometry, packets.map { it.address until it.address + it.count })
                        setProgress(0, pageCount, R.string.backup_progress)
                        updateEstimate(left)
                    }
                },
                onReadStart = { index -> post { pageMap.begin(index) } },
                onRead = { index, done ->
                    remaining -= packetTimes.removeFirst()
                    val left = remaining
                    post {
                        pageMap.finish(index)
                        setProgress(done, total, R.string.backup_progress)
                        updateEstimate(left)
                    }
                },
            )
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val hex = IntelHex.encode(pages)
            val summary = getString(R.string.backup_summary, formatTime(SystemClock.elapsedRealtime() - startedAt),
                pages.sumOf { it.data.size }, readFailures)
            post {
                backupText = hex
                appendLog(summary)
                finishEstimate(false)
                timeEstimate.text = summary
            }
            getString(R.string.backup_ready, pages.size)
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
                pageMap.pause()
                timeEstimate.removeCallbacks(updateCountdown)
                timeEstimate.text = ""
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
        pageMap.pause()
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
        val cameraId = selectedCameraId()
        val storedKey = if (mode == Diagnostic.INFO) "" else readPassword() ?: return
        val key = storedKey.ifEmpty { LegacyProtocol.stockFlashPassword }
        reportView.setText(when (mode) {
            Diagnostic.TUNE -> R.string.tune_working
            Diagnostic.TEST -> R.string.test_working
            Diagnostic.INFO -> R.string.info_working
        })
        launch {
            when (mode) {
                Diagnostic.TUNE -> runAutotune(timing, key, cameraId)
                Diagnostic.TEST -> formatter.linkReport(timing.duration, testUnlock(timing, key, cameraId))
                Diagnostic.INFO -> {
                    val link = GekkoFlashLink(CameraBootExchange(applicationContext, timing, cameraId, onReply = ::retainReply))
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

    private fun runAutotune(timing: TransmissionSettings, key: String, cameraId: String?): String {
        val delay = try {
            FlashCalibration.averageNanos(CameraBootExchange(applicationContext, timing, cameraId).measureExposureDelays())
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
        val reply = testUnlock(tuned.copy(preparation = 350_000_000), key, cameraId)
        return formatter.linkReport(tuned.duration, reply, autotune = true, meanExposure = delay)
    }

    private fun testUnlock(timing: TransmissionSettings, key: String, cameraId: String?): OpticalReply? {
        val expected = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        var report: OpticalReply? = null
        val probe = CameraBootExchange(applicationContext, timing, cameraId, onReply = {
            report = it
            retainReply(it)
        })
        try {
            probe.exchange(expected.request(password = key), expected)
        } catch (_: NoBootReply) {
            // The exchange already reported the camera timing, if it was available.
        }
        return report
    }

    private fun retainReply(reply: OpticalReply) { lastOpticalReply = reply }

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
        lastOpticalReply = null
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
        pending = try {
            journal.load() != null
        } catch (_: Exception) {
            flashStatus.text = getString(R.string.operation_failed, getString(R.string.flash_invalid_journal))
            true
        }
        if (pending && flashStatus.text.isEmpty()) flashStatus.setText(R.string.pending_hint)
        refreshControls()
    }

    private fun refreshControls() {
        val busy = worker != null
        exportLog.isEnabled = !busy && logLines.isNotEmpty()
        updateBackCallback(busy || screen != Screen.FLASH)
        toolbar.menu.let { for (i in 0 until it.size()) it.getItem(i).isEnabled = !busy }
        picker.isEnabled = !busy && !readingFile
        picker.setText(if (pending) R.string.pick_recovery_hex else R.string.pick_hex)
        backup.isEnabled = !busy && !readingFile && !pending && selection != null
        write.isEnabled = busy || !readingFile && (pending || selection != null)
        write.setText(when {
            busy -> R.string.cancel
            pending && useRecoveryFile -> R.string.restore_flash
            pending -> R.string.resume_flash
            else -> R.string.start_flash
        })
        listOf(duration, correction, preparation, password, cameraChoice, cameraOptions, detailsButton, save, tune, test, info)
            .forEach { it.isEnabled = !busy }
        stopTest.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun log(message: String) = post { appendLog(message) }
    private fun appendLog(message: String) {
        if (logLines.size == 240) logLines.removeFirst()
        logLines.addLast("${clock.format(Date())}  $message")
        runCatching { logFile.writeText(logLines.joinToString("\n", postfix = "\n")) }
        renderLog()
    }

    private fun renderLog() {
        val previousPosition = logScroll.scrollY
        val atEnd = !logScroll.canScrollVertically(1)
        logView.text = logLines.joinToString("\n\n")
        if (atEnd) logView.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
            ) {
                view.removeOnLayoutChangeListener(this)
                if (logScroll.scrollY == previousPosition) {
                    logScroll.scrollTo(0, (logView.height - logScroll.height).coerceAtLeast(0))
                }
            }
        })
        copyLog.isEnabled = logLines.isNotEmpty()
        exportLog.isEnabled = worker == null && logLines.isNotEmpty()
    }

    private fun clearLog() {
        logLines.clear()
        runCatching { logFile.writeText("") }
        renderLog()
    }

    private fun saveDocument(uri: Uri, contents: String, result: Int) {
        try {
            checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { it.write(contents) }
            flashStatus.setText(result)
        } catch (_: Exception) {
            flashStatus.setText(R.string.file_save_error)
        }
    }

    private fun describeFile(file: Selection) {
        val estimate = FlashTiming.previewMillis(file.blocks, loadTiming(), savedPassword())
        fileDetails.text = getString(R.string.file_checked, file.blocks.size, file.blocks.sumOf { it.data.size },
            formatTime(estimate))
    }

    private fun copyLog() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), logView.text))
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    private fun loadTiming() = TransmissionSettings(prefs.getLong("bit", 50_000_000),
        prefs.getLong("correction", 0), prefs.getLong("preparation", 1_000_000_000))
    private fun saveTiming(timing: TransmissionSettings, key: String) {
        prefs.edit().putLong("bit", timing.duration).putLong("correction", timing.correction)
            .putLong("preparation", timing.preparation).putString("flashPassword", key).apply()
    }
    private fun savedPassword() = prefs.getString("flashPassword", "").orEmpty().ifEmpty { LegacyProtocol.stockFlashPassword }
    private fun readPassword(): String? = password.text.toString().also { key ->
        if (key.length > 29 || key.any { it !in ' '..'~' }) {
            Toast.makeText(this, R.string.flash_password_invalid, Toast.LENGTH_LONG).show()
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
        selection?.let { outState.putString("hexUri", it.uri.toString()) }
        outState.putBoolean("recoveryFile", useRecoveryFile)
        outState.putString("backupHex", backupText)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        started = true
    }

    override fun onStop() {
        started = false
        worker?.interrupt()
        cameraDialog?.dismiss()
        retryDialog?.dismiss()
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
        when (screen) {
            Screen.SETTINGS -> reportView.setText(message)
            Screen.DETAILS -> Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            else -> flashStatus.setText(message)
        }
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
        const val RECEIVER_CAMERA_ID = "receiverCameraId"
        const val PICK_HEX = 1
        const val EXPORT_BACKUP = 2
        const val EXPORT_LOG = 3
        const val CAMERA_PERMISSION = 4
        const val EXPORT_CSV = 5
        val transportBusy = AtomicBoolean()
    }
}
