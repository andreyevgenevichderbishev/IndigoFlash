package com.example.indigoflash

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Looper
import android.os.LocaleList
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.Button
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toolbar
import java.io.File
import java.io.StringWriter
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.StreamConfigurationMapBuilder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "ru")
class IndigoFlashUiTest {
    @Test fun packetWarningOffersRetryAndStop() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val decisions = mutableListOf<Boolean>()
        activity.showPacketWarning(FlashPacketFailure(0x980, unreadable = false)) { decisions += it }
        val warning = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("Повторить", warning.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        assertEquals("Остановить", warning.getButton(DialogInterface.BUTTON_NEGATIVE).text.toString())
        warning.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        activity.showPacketWarning(FlashPacketFailure(0x980, unreadable = true)) { decisions += it }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true, false), decisions)
        controller.pause().stop().destroy()
    }

    @Test fun opensFileScreenSettingsAndProtocolHelp() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        fun shown(text: String) = views(root).filterIsInstance<TextView>().single { it.text.toString() == text && it.isShown }
        val toolbar = views(root).filterIsInstance<Toolbar>().single()
        assertEquals("Indigo Flash Ext", toolbar.title)
        assertFalse(views(root).filterIsInstance<TextView>().any {
            it.text.contains("Направь фонарь на вспышку и камеру")
        })
        assertTrue(shown("Выбрать .hex").isEnabled)
        val write = shown("Записать в фонарь")
        val backup = shown("Создать патч восстановления")
        val fileActions = backup.parent as ViewGroup
        assertFalse(write.isEnabled)
        assertEquals(fileActions.indexOfChild(backup) + 1, fileActions.indexOfChild(write))
        val map = root.findViewWithTag<FlashPageMap>("flash_page_map")
        assertTrue(map.isShown)
        assertEquals("Карта Flash. Пустая сетка из 64 страниц.", map.contentDescription.toString())
        val dock = root.findViewWithTag<ViewGroup>("flash_operation_dock")
        assertEquals(listOf("flash_status", "flash_progress_count", "flash_eta"),
            (0 until dock.childCount).map { dock.getChildAt(it).tag })
        val flashScreen = dock.parent as ViewGroup
        assertEquals(1, flashScreen.indexOfChild(dock))
        assertFalse(dock.isShown)
        val status = root.findViewWithTag<TextView>("flash_status")
        status.setText(R.string.flash_identify)
        assertTrue(dock.isShown)
        status.text = ""
        assertFalse(dock.isShown)
        val journalTitle = shown("Журнал ответов")
        val copy = shown("Копировать")
        val export = shown("Сохранить")
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, journalTitle.layoutParams.width)
        assertEquals(copy.parent, export.parent)
        val journal = journalTitle.parent as ViewGroup
        assertTrue(journal.indexOfChild(journalTitle) < journal.indexOfChild(copy.parent as View))
        val mapCard = map.parent as View
        val cards = journal.parent as ViewGroup
        assertEquals(cards.indexOfChild(journal) + 1, cards.indexOfChild(mapCard))
        assertEquals(flashScreen.getChildAt(0), cards.parent)
        assertEquals("", root.findViewWithTag<TextView>("reply_log").text.toString())
        toolbar.menu.performIdentifierAction(R.string.settings, 0)
        assertTrue(shown("Параметры связи").isShown)
        assertTrue(shown("Автоподбор скорости").isEnabled)
        assertTrue(shown("Тест связи").isEnabled)
        val readInfo = shown("Считать параметры МК и загрузчика")
        assertTrue(readInfo.isEnabled)
        val diagnosticsControls = readInfo.parent as ViewGroup
        assertEquals(diagnosticsControls.childCount - 2, diagnosticsControls.indexOfChild(readInfo))
        assertTrue(shown("50").isShown)
        assertTrue(shown("1").isShown)
        val report = shown("Отчёт о связи")
        assertEquals("", root.findViewWithTag<TextView>("link_report").text.toString())
        val settingsViews = views(root)
        val passwordLabel = shown("Пароль Flash (пусто — штатный)")
        val password = root.findViewById<EditText>(passwordLabel.labelFor)
        assertTrue(settingsViews.indexOf(password) > settingsViews.indexOf(report))
        val eepromPassword = root.findViewById<EditText>(shown("Пароль EEPROM (пусто — штатный)").labelFor)
        assertTrue(settingsViews.indexOf(eepromPassword) > settingsViews.indexOf(password))
        val fullBackup = settingsViews.filterIsInstance<Button>().single { it.text == activity.getString(R.string.memory_backup) }
        assertFalse(fullBackup.isShown)
        password.setText("flash-key")
        assertFalse(fullBackup.isShown)
        eepromPassword.setText("eeprom-key")
        assertTrue(fullBackup.isShown)
        fullBackup.performClick()
        val choices = ShadowDialog.getLatestDialog() as AlertDialog
        val list = choices.listView
        list.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 400, 240)
        assertTrue(list.isItemChecked(0))
        assertTrue(list.isItemChecked(1))
        choices.dismiss()
        shown("Сохранить").performClick()
        val prefs = activity.getSharedPreferences("optical-timing", Activity.MODE_PRIVATE)
        assertEquals("flash-key", prefs.getString("flashPassword", null))
        assertEquals("eeprom-key", prefs.getString("eepromPassword", null))
        toolbar.menu.performIdentifierAction(R.string.help, 0)
        val help = views(root).filterIsInstance<WebView>().single()
        assertEquals("file:///android_asset/manual/ru.html", shadowOf(help).lastLoadedUrl)
        val manual = activity.assets.open("manual/ru.html").bufferedReader().use { it.readText() }
        assertTrue(manual.contains("Оглавление"))
        assertTrue(manual.contains("Допустимый формат Intel HEX"))
        assertTrue(manual.contains("href=\"#hex\""))
        val connection = manual.substringAfter("<section id=\"connection\">").substringBefore("</section>")
        assertTrue(connection.substringBefore("<ol>").contains("включи авиарежим, заверши все процессы"))
        views(toolbar).single { it.contentDescription == activity.getString(R.string.back) }.performClick()
        assertTrue(shown("Тест связи").isShown)
        controller.pause().stop().destroy()
    }

    @Test fun replyLogHasItsOwnScrollableViewport() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val root = controller.get().findViewById<ViewGroup>(android.R.id.content)
        val log = root.findViewWithTag<ScrollView>("reply_log_scroll")
        root.findViewWithTag<TextView>("reply_log").text = (1..80).joinToString("\n") { "Ответ $it" }
        log.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(230, View.MeasureSpec.EXACTLY))
        log.layout(0, 0, 320, 230)
        assertTrue(log.isNestedScrollingEnabled)
        assertTrue(log.canScrollVertically(1))
        log.scrollTo(0, 80)
        assertEquals(80, log.scrollY)
        controller.pause().stop().destroy()
    }

    @Test fun cameraPermissionDenialKeepsDiagnosticsAvailable() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(activity.application).denyPermissions(Manifest.permission.CAMERA)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        views(root).filterIsInstance<Toolbar>().single().menu.performIdentifierAction(R.string.settings, 0)
        val test = views(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.test_link) }
        test.performClick()
        val request = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())
        activity.onRequestPermissionsResult(
            request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED),
        )
        assertEquals(activity.getString(R.string.camera_denied),
            root.findViewWithTag<TextView>("link_report").text.toString())
        assertTrue(test.isEnabled)
        controller.pause().stop().destroy()
    }

    @Test fun opensCameraOptionsAndDetailedReportFromSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        views(root).filterIsInstance<Toolbar>().single().menu.performIdentifierAction(R.string.settings, 0)
        root.findViewWithTag<Button>("receiver_settings").performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        val editor = ReceiverPreferences(activity)
        val defaults = editor.load("0")
        assertEquals(ReceiverExposure.SHORT, defaults.exposure)
        assertEquals(setOf(CameraProcessing.LINEAR), defaults.processing)
        editor.save("0", ReceiverSettings(Size(640, 480), ReceiverExposure.LONG, setOf(CameraProcessing.DAYLIGHT)))
        assertEquals(Size(640, 480), ReceiverPreferences(activity).load("0").size)
        assertEquals(null, ReceiverPreferences(activity).load("1").size)
        dialog.dismiss()

        val settings = views(root)
        val details = settings.filterIsInstance<Button>().single { it.text == activity.getString(R.string.details_title) }
        val linkReport = root.findViewWithTag<TextView>("link_report")
        assertSame(linkReport.parent, details.parent)
        assertTrue(settings.indexOf(linkReport) < settings.indexOf(details))
        details.performClick()
        assertTrue(views(root).filterIsInstance<TextView>().any { it.text.toString() == activity.getString(R.string.details_empty) })
        assertTrue(views(root).filterIsInstance<TextView>().any { it.text == activity.getString(R.string.details_camera_list) })
        controller.pause().stop().destroy()
    }

    @Test fun fixedExposureCompensationPersistsTheCameraStep() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        val metadata = shadowOf(characteristics)
        metadata.set(CameraCharacteristics.LENS_FACING, CameraCharacteristics.LENS_FACING_BACK)
        metadata.set(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, Rect(0, 0, 4000, 3000))
        metadata.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
            StreamConfigurationMapBuilder.newBuilder().addOutputSize(ImageFormat.YUV_420_888, Size(640, 480)).build())
        metadata.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, Range(-6, 6))
        metadata.set(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, Rational(1, 3))
        ReflectionHelpers.setField(characteristics, "mAvailableRequestKeys", emptyList<CaptureRequest.Key<*>>())
        shadowOf(activity.getSystemService(CameraManager::class.java)).addCamera("0", characteristics)

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        views(root).filterIsInstance<Toolbar>().single().menu.performIdentifierAction(R.string.settings, 0)
        root.findViewWithTag<Button>("receiver_settings").performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val fields = views(checkNotNull(dialog.window).decorView)
        val fixedEv = fields.filterIsInstance<CheckBox>().single { it.text == activity.getString(R.string.camera_fix_ev) }
        val level = fields.filterIsInstance<Spinner>().last()
        assertTrue(fixedEv.isEnabled)
        assertFalse(level.isEnabled)
        fixedEv.performClick()
        assertTrue(level.isEnabled)
        assertEquals(activity.getString(R.string.camera_ev_value, -1.0), level.getItemAtPosition(3))
        level.setSelection(3)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val preferences = ReceiverPreferences(activity)
        val saved = preferences.load("0")
        assertTrue(saved.fixExposureCompensation)
        assertEquals(-3, saved.exposureCompensationSteps)
        assertFalse(preferences.load("1").fixExposureCompensation)
        val range = checkNotNull(CameraEvRange.from(characteristics))
        assertEquals(-3, range.requestedSteps(saved, manualExposure = false))
        assertEquals(null, range.requestedSteps(saved, manualExposure = true))
        assertEquals(null, range.requestedSteps(saved.copy(fixExposureCompensation = false), manualExposure = false))
        assertEquals(-6, range.requestedSteps(saved.copy(exposureCompensationSteps = -12), manualExposure = false))
        controller.pause().stop().destroy()
    }

    @Test fun detailedCaptureExportsSignalAndAllDecoderResults() {
        val raw = object : OpticalSamples {
            override val size = 3
            override fun time(index: Int) = 2_000_000L + index * 250_000L
            override fun light(index: Int) = if (index == 1) 240.0 else 4.0
        }
        val info = CameraCaptureInfo("0", Size(640, 480), setOf(CameraProcessing.LINEAR),
            null, null, 30.0, 6, 5, 123L, 456L, 789L, requestedEv = -1.0, reportedEv = -1.0)
        val details = OpticalCaptureDetails(info, raw)
        val expected = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val result = OpticalSignal.Analysis(25_000_000.0, 0.0, 2, listOf(0x81, 0x55, 0x2a),
            complete = true, expectedReplyId = 0x81)
        val decode = RollingShutterReplyDecoder.Outcome(null, null, 236.0, 2,
            phaseVote = result, recoveryTried = true)
        val reply = OpticalReply(expected, 25_000_000, FlashCalibration.Attempt(result.bytes, 123L, decode),
            null, details)
        val csv = StringWriter().apply { details.writeCsv(reply, this) }.toString()
        assertTrue(csv.contains("# phase_vote_hex,\"81 55 2A\""))
        assertTrue(csv.contains("# center_vote_hex,\"\""))
        assertTrue(csv.contains("# requested_exposure_compensation_ev,\"-1.0\""))
        assertTrue(csv.contains("# reported_exposure_compensation_ev,\"-1.0\""))
        assertTrue(csv.contains("sensor_timestamp_ns,time_from_first_ns,luma_y"))
        assertTrue(csv.contains("2250000,250000,240.0"))
        assertEquals(500_000L, details.graph?.span)
        val report = DetailedOpticalReport(RuntimeEnvironment.getApplication()).describe(reply)
        assertTrue(report.contains("Перебор фазы · 81 55 2A"))
        assertTrue(report.contains("Голосование по центру бита"))
    }

    @Test fun receiverChoiceIsBesideConnectionSettingsAndPersistsAcrossRestarts() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val manager = activity.getSystemService(CameraManager::class.java)
        val cameraManager = shadowOf(manager)
        for ((id, direction) in listOf("0" to CameraCharacteristics.LENS_FACING_BACK,
            "1" to CameraCharacteristics.LENS_FACING_FRONT)) {
            val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
            val metadata = shadowOf(characteristics)
            metadata.set(CameraCharacteristics.LENS_FACING, direction)
            metadata.set(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, Rect(0, 0, 4000, 3000))
            metadata.set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
                StreamConfigurationMapBuilder.newBuilder().addOutputSize(ImageFormat.YUV_420_888, Size(640, 480)).build())
            cameraManager.addCamera(id, characteristics)
        }

        fun openSettings(activity: MainActivity): Button {
            val root = activity.findViewById<ViewGroup>(android.R.id.content)
            views(root).filterIsInstance<Toolbar>().single().menu.performIdentifierAction(R.string.settings, 0)
            val title = views(root).filterIsInstance<TextView>().single { it.text == activity.getString(R.string.timing_title) }
            val button = root.findViewWithTag<Button>("receiver_camera_choice")
            val row = title.parent as ViewGroup
            assertEquals(row, button.parent)
            assertEquals(row.indexOfChild(title) + 1, row.indexOfChild(button))
            return button
        }

        val button = openSettings(activity)
        assertEquals(activity.getString(R.string.receiver_camera_auto_button), button.text)
        assertEquals("0", OpticalReceiver.select(manager, null).id)
        assertEquals("1", OpticalReceiver.select(manager, "1").id)
        button.performClick()
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        val option = (0 until list.adapter.count).single {
            list.adapter.getItem(it) == activity.getString(R.string.receiver_camera_front, "1")
        }
        list.performItemClick(list.adapter.getView(option, null, list), option, list.adapter.getItemId(option))
        assertEquals(activity.getString(R.string.receiver_camera_id, "1"), button.text)
        controller.pause().stop().destroy()

        val reopened = Robolectric.buildActivity(MainActivity::class.java).setup()
        val savedChoice = openSettings(reopened.get())
        assertEquals(reopened.get().getString(R.string.receiver_camera_id, "1"), savedChoice.text)
        cameraManager.removeCamera("1")
        val failure = assertThrows(FlashStateFailure::class.java) { OpticalReceiver.select(manager, "1") }
        assertEquals(R.string.flash_selected_camera_unavailable, failure.messageId)
        reopened.pause().stop().destroy()
    }

    @Test fun showsTheCurrentFlashCommand() {
        val formatter = FlashReplyFormatter(RuntimeEnvironment.getApplication())
        assertEquals("Разблокировка Flash…", formatter.commandStatus(GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)))
        assertEquals("Чтение информации о загрузчике…", formatter.commandStatus(GekkoBootReply(GekkoBootCommand.BOOT_INFO)))
        assertEquals("Чтение информации о МК…", formatter.commandStatus(GekkoBootReply(GekkoBootCommand.MCU_INFO)))
        assertEquals("Чтение Flash · 64 байт с адреса 0x0300…",
            formatter.commandStatus(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0x300, 64)))
    }

    @Test @Config(qualifiers = "fr") fun nonRussianSystemUsesEnglishForScreenAndHelp() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val toolbar = views(root).filterIsInstance<Toolbar>().single()
        assertEquals("en", activity.resources.displayLanguage)
        assertEquals("Write to flashlight", activity.getString(R.string.start_flash))
        toolbar.menu.performIdentifierAction(R.string.settings, 0)
        toolbar.menu.performIdentifierAction(R.string.help, 0)
        val help = views(root).filterIsInstance<WebView>().single()
        assertEquals("file:///android_asset/manual/en.html", shadowOf(help).lastLoadedUrl)
        val manual = activity.assets.open("manual/en.html").bufferedReader().use { it.readText() }
        assertTrue(manual.contains("Supported Intel HEX format"))
        assertTrue(manual.contains("href=\"#hex\""))
        controller.pause().stop().destroy()
    }

    @Test @Suppress("DEPRECATION") fun ignoresRussianWhenItIsASecondarySystemLanguage() {
        val app = RuntimeEnvironment.getApplication()
        val system = Resources.getSystem()
        val previous = Configuration(system.configuration)
        val configuration = Configuration(previous).apply {
            setLocales(LocaleList(Locale.FRENCH, Locale.forLanguageTag("ru-RU")))
        }
        try {
            system.updateConfiguration(configuration, system.displayMetrics)
            val context = app.createConfigurationContext(configuration).indigoLocalized()
            assertEquals("en", context.resources.displayLanguage)
            assertEquals("Help", context.getString(R.string.help))
            assertEquals("Invalid record on line 3.", context.getString(R.string.hex_invalid_record, 3))
        } finally {
            system.updateConfiguration(previous, system.displayMetrics)
        }
    }

    @Test fun labelsAndInterpretsTheDeviceParameters() {
        fun frame(opcode: Int, vararg data: Int): List<Int> {
            val bytes = listOf(opcode) + data.toList()
            return bytes + (-bytes.sum() and 255)
        }
        val boot = frame(0x86, 0x54, 0x46, 0x42, 0, 0x11, 0x5b, 0x2b, 0x1e, 0x92, 7, 64, 132, 0x80, 0x0c, 0, 1)
        val mcu = frame(0x87, 0x62, 0xfc, 0xd6, 0xfe, 0x1e, 0xb1, 0x92, 0, 7)
        val text = FlashReplyFormatter(RuntimeEnvironment.getApplication()).deviceInfo(BootDeviceInfo(boot, mcu))
        assertTrue(text.contains("Flash 4096 байт · EEPROM 256 байт"))
        assertTrue(text.contains("TFB 1.1 · Страница 64 байт"))
        assertTrue(text.contains("Приёмный буфер 132 байт · Данные в пакете до 128 байт"))
        assertTrue(text.contains("LFUSE 62 · HFUSE D6 · EFUSE FE"))
        assertTrue(text.contains("внутренний RC 8 МГц · Делитель при сбросе 8"))
        assertTrue(text.contains("Сохранение EEPROM при полном стирании — да"))
        assertTrue(text.contains("запись и проверка заблокированы"))
        assertFalse(text.contains("Тоновая кривая"))
        assertFalse(text.contains("86 54 46 42"))
    }

    @Test fun linkReportsContainOnlyRequestedLinesAndBothUnlockOutcomes() {
        val formatter = FlashReplyFormatter(RuntimeEnvironment.getApplication())
        val expected = GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK)
        val speed = 50_000_000L
        val unlocked = OpticalReply(expected, speed,
            FlashCalibration.Attempt(listOf(0x81, 0x55, 0x2a), 210_000_000, toneMap = FlashCalibration.ToneMap.LINEAR), null)
        val refused = unlocked.copy(capture = unlocked.capture.copy(
            bytes = listOf(0x81, 0, 0x7f), toneMap = FlashCalibration.ToneMap.FALLBACK))
        assertEquals(listOf("Начало экспозиции — 210,0 мс", "Длительность бита — 50 мс",
            "Тоновая кривая — линейная", "Ответ получен", "Разблокировка успешна"),
            formatter.linkReport(speed, unlocked).lines())
        assertEquals(listOf("Начало экспозиции (ср.) — 250,0 мс", "Длительность бита — 50 мс",
            "Тоновая кривая — нелинейная", "Ответ получен", "Разблокировка отклонена"),
            formatter.linkReport(speed, refused, autotune = true, meanExposure = 250_000_000).lines())
        assertEquals(listOf("Начало экспозиции — 210,0 мс", "Длительность бита — 50 мс",
            "Тоновая кривая — линейная", "Ответ не получен"),
            formatter.linkReport(speed, unlocked.copy(capture = unlocked.capture.copy(bytes = listOf(0x81, 0, 0x7e)))).lines())
    }

    @Test fun turnsFileSelectionIntoResumeWhenRecoveryJournalExists() {
        val context = RuntimeEnvironment.getApplication()
        val journal = AndroidFlashJournal(context)
        journal.save(FlashRecovery(FlashGeometry(4096, 64, 128, 0xc80), ByteArray(8), ByteArray(64),
            listOf(FlashBlock(0x303, byteArrayOf(1, 2))), null))
        try {
            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val root = controller.get().findViewById<ViewGroup>(android.R.id.content)
            val buttons = views(root).filterIsInstance<TextView>()
            assertTrue(buttons.single { it.text.toString() == "Продолжить прерванную запись" }.isEnabled)
            assertTrue(buttons.single { it.text.toString() == "Выбрать HEX восстановления" }.isEnabled)
            controller.pause().stop().destroy()
        } finally {
            journal.clear()
        }
    }

    @Test fun enablesWriteOnlyAfterTheDocumentPickerReturnsAValidHexFile() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        fun view(label: String) = views(root).filterIsInstance<TextView>().single { it.text.toString() == label }
        val write = view("Записать в фонарь")
        assertFalse(write.isEnabled)
        fun pick(contents: String) {
            val choose = view("Выбрать .hex")
            choose.performClick()
            val picker = shadowOf(activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
            val file = File(activity.cacheDir, "fixture.hex")
            file.writeText(contents)
            shadowOf(activity).callOnActivityResult(
                picker.requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))
            )
            for (attempt in 0 until 150) {
                shadowOf(Looper.getMainLooper()).idle()
                if (choose.isEnabled) break
                Thread.sleep(10)
            }
        }
        pick(":0103000004F8\n:0103020004F6\n:00000001FF\n")
        assertFalse(write.isEnabled)
        assertTrue(view("Страница 0x0300 содержит несколько раздельных участков. Объедини их в один непрерывный диапазон.").isShown)
        val map = root.findViewWithTag<FlashPageMap>("flash_page_map")
        assertTrue(map.isShown)
        assertEquals("Карта Flash. Пустая сетка из 64 страниц.", map.contentDescription.toString())
        pick(":0103000004F8\n:0103010004F7\n:00000001FF\n")
        assertTrue(write.isEnabled)
        assertTrue(view("Создать патч восстановления").isEnabled)
        assertTrue(views(root).filterIsInstance<TextView>().any { it.text.startsWith("Страниц 1 · 2 байт · около ") })
        assertTrue(map.isShown)
        assertEquals("Карта Flash. Готово 0, в работе 0, осталось 1.", map.contentDescription.toString())
        val fileLabel = root.findViewWithTag<TextView>("selected_hex")
        assertEquals("fixture.hex", fileLabel.text.toString())
        controller.pause().stop().destroy()
    }

    @Test fun eepromTabKeepsItsOwnFileAndHidesTheFlashMap() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        fun shown(text: String) = views(root).filterIsInstance<TextView>().single { it.text.toString() == text && it.isShown }
        fun pick(button: String, name: String) {
            val choose = shown(button)
            choose.performClick()
            val request = shadowOf(activity).nextStartedActivityForResult
            val file = File(activity.cacheDir, name).apply {
                writeText(":010002000FEE\n:0100060009F0\n:00000001FF\n")
            }
            shadowOf(activity).callOnActivityResult(request.requestCode, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
            for (attempt in 0 until 150) {
                shadowOf(Looper.getMainLooper()).idle()
                if (choose.isEnabled) break
                Thread.sleep(10)
            }
        }
        assertTrue(root.findViewWithTag<View>("tab_flash").isSelected)
        assertFalse(shown("Сравнить с Flash").isEnabled)
        pick("Выбрать .hex", "profile.eep")
        assertFalse(shown("Записать в фонарь").isEnabled)
        assertTrue(views(root).filterIsInstance<TextView>().any { it.isShown && it.text.contains("Файл .eep открывается во вкладке EEPROM.") })
        root.findViewWithTag<View>("tab_eeprom").performClick()
        assertEquals(null, root.findViewWithTag<FlashPageMap>("flash_page_map"))
        assertFalse(shown("Сравнить с EEPROM").isEnabled)
        pick("Выбрать .eep", "profile.eep")
        assertTrue(shown("Создать патч восстановления").isEnabled)
        assertTrue(shown("Записать в фонарь").isEnabled)
        assertTrue(shown("Сравнить с EEPROM").isEnabled)
        assertTrue(shown("profile.eep").isShown)
        root.findViewWithTag<View>("tab_flash").performClick()
        assertFalse(shown("Записать в фонарь").isEnabled)
        assertTrue(root.findViewWithTag<FlashPageMap>("flash_page_map").isShown)
        root.findViewWithTag<View>("tab_eeprom").performClick()
        assertTrue(shown("profile.eep").isShown)
        controller.pause().stop().destroy()
    }

    @Test fun keepsTheWriteLogConcise() {
        val formatter = FlashReplyFormatter(RuntimeEnvironment.getApplication())
        fun frame(reply: GekkoBootReply, content: List<Int>) =
            (listOf(reply.command.replyId) + content).let { bytes ->
                OpticalReply(reply, 20_000_000, FlashCalibration.Attempt(bytes + (-bytes.sum() and 255), 210_000_000), null)
            }
        val reply = frame(GekkoBootReply(GekkoBootCommand.FLASH_UNLOCK), listOf(0x55))
        assertEquals("Flash разблокирована", formatter.format(reply))
        val write = frame(GekkoBootReply(GekkoBootCommand.FLASH_WRITE, 0x300, 128), listOf(128))
        assertEquals("Загрузчик подтвердил запись 128 байт по адресу 0x0300", formatter.format(write))
        assertEquals("Корректный ответ не получен", formatter.format(write.copy(
            capture = write.capture.copy(bytes = listOf(0x85, 0x80, 0))
        )))
        val boot = frame(GekkoBootReply(GekkoBootCommand.BOOT_INFO),
            listOf(0x54, 0x46, 0x42, 0, 0x11, 0x5b, 0x2b, 0x1e, 0x92, 0x07, 64, 132, 0x80, 0x0c, 0, 1))
        assertEquals("Параметры загрузчика прочитаны", formatter.format(boot))
        val header = frame(GekkoBootReply(GekkoBootCommand.FLASH_READ, 0xc80, 7),
            listOf(0x80, 0x0c, 0x1f, 0xc0, 0x8c, 0, 0x17, 0x51, 0x52))
        assertEquals("Прочитано 7 байт по адресу 0x0C80", formatter.format(header))
    }

    private fun views(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
}
