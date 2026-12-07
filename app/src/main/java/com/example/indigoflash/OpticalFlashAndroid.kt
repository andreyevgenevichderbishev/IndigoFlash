package com.example.indigoflash

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class OpticalReply(
    val expected: GekkoBootReply,
    val bitNanos: Long,
    val capture: FlashCalibration.Attempt,
    val error: String?,
    val details: OpticalCaptureDetails? = null,
) {
    val valid get() = error == null && capture.decode?.conflict != true && expected.accepts(capture.bytes)
    val failedRead get() = expected.command == GekkoBootCommand.FLASH_READ && (!valid || capture.bytes.size != expected.count + 4)
}

internal class CameraBootExchange(
    context: Context,
    private val settings: TransmissionSettings,
    private val receiverId: String?,
    private val onCommand: (GekkoBootReply) -> Unit = {},
    private val onReply: (OpticalReply) -> Unit = {},
) : BootExchange {
    private val application = context.applicationContext.indigoLocalized()
    private val torch = TorchHardware(application)
    private val cameraPreferences = ReceiverPreferences(application)
    private val receiver by lazy {
        val manager = application.getSystemService(CameraManager::class.java)
            ?: throw FlashStateFailure(R.string.flash_camera_unavailable)
        OpticalReceiver.select(manager, receiverId)
    }
    private var first = true
    private val receiverSettings by lazy { cameraPreferences.load(receiver.id) }

    fun measureExposureDelays(): List<Long?> {
        val camera = receiver
        if (!camera.hasComparableClock) throw FlashStateFailure(R.string.flash_camera_clock)
        val flash = listOf(AbsoluteTransmitter.Pulse(true, settings.onNanos))
        return List(FlashCalibration.sampleCount) {
            send(flash)
            capture(null, camera).firstExposureDelay
        }
    }

    override fun exchange(request: String, reply: GekkoBootReply): List<Int> {
        val camera = receiver
        onCommand(reply)
        send(FlashCalibration.pulses(request, settings))
        return capture(reply, camera).bytes
    }

    private fun send(pulses: List<AbsoluteTransmitter.Pulse>) {
        require(settings.duration in FlashCalibration.supportedDuration) { "Flash timing must be 1–200 ms" }
        val wait = if (first) settings.preparation else FlashTiming.betweenPacketsNanos
        first = false
        torch.transmit(pulses, System.nanoTime() + wait)
    }

    private fun capture(reply: GekkoBootReply?, receiver: OpticalReceiver): FlashCalibration.Attempt {
        val done = CountDownLatch(1)
        var capture = FlashCalibrationCamera.Capture()
        var failure: Exception? = null
        val camera = FlashCalibrationCamera(application, receiver, receiverSettings, SystemClock.elapsedRealtimeNanos(),
            settings.duration, reply) { data, error ->
            capture = data
            failure = error
            done.countDown()
        }
        try {
            camera.start()
            if (!done.await(camera.windowMillis + 8000, TimeUnit.MILLISECONDS)) {
                val timeout = application.getString(R.string.flash_camera_timeout)
                if (reply != null) onReply(OpticalReply(reply, settings.duration, FlashCalibration.Attempt(emptyList(), null), timeout))
                throw NoBootReply(timeout)
            }
        } catch (error: InterruptedException) {
            camera.cancel()
            done.await(7, TimeUnit.SECONDS)
            throw error
        } finally {
            if (done.count != 0L) camera.cancel()
        }
        val reading = try {
            if (reply != null) capture.frames?.read(settings.duration, reply, failure == null) else null
        } catch (error: OpticalFrameBuffer.CaptureLimitExceeded) {
            failure = error
            null
        }
        val decode = reading?.outcome
        val details = capture.cameraInfo?.let { OpticalCaptureDetails(it, reading?.samples) }
        val answer = FlashCalibration.Attempt(decode?.answer?.bytes.orEmpty(), capture.exposureDelay, decode, capture.toneMap)
        val error = failure
        if (reply != null) onReply(OpticalReply(reply, settings.duration, answer,
            error?.let { if (it is LocalizedFailure) application.getString(it.messageId, *it.messageArgs) else it.message }, details))
        if (error != null) throw error
        return answer
    }
}

internal class AndroidFlashJournal(context: Context) : FlashJournal {
    private val file = AtomicFile(File(context.noBackupFilesDir, "optical-flash-v1"))

    override fun load(): FlashRecovery? {
        val stream = try {
            file.openRead()
        } catch (_: FileNotFoundException) {
            return null
        }
        DataInputStream(stream).use { input ->
            val version = input.readInt()
            require(version in 1..2)
            val geometry = FlashGeometry(input.readInt(), input.readInt(), input.readInt(), input.readInt())
            val size = geometry.pageSize
            require(size in 4..128 && geometry.headerAddress in size * 2 until geometry.flashSize)
            val boot = ByteArray(8).also(input::readFully)
            val header = ByteArray(size).also(input::readFully)
            val count = input.readInt()
            require(count in 1..geometry.headerAddress / size)
            val pages = List(count) {
                val address = input.readInt()
                val length = if (version == 1) size else input.readInt()
                require(address in 0 until geometry.headerAddress && length in 1..size - address % size)
                FlashBlock(address, ByteArray(length).also(input::readFully))
            }
            require(pages.distinctBy { it.address / size }.size == count)
            val second = if (input.readBoolean()) ByteArray(size).also(input::readFully) else null
            require((second != null) == pages.any { it.address == 0 } && input.read() == -1)
            return FlashRecovery(geometry, boot, header, pages, second)
        }
    }

    override fun save(recovery: FlashRecovery) {
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream)
            val g = recovery.geometry
            for (value in listOf(2, g.flashSize, g.pageSize, g.bufferSize, g.headerAddress)) output.writeInt(value)
            output.write(recovery.bootPrefix)
            output.write(recovery.header)
            output.writeInt(recovery.pages.size)
            for (page in recovery.pages) {
                output.writeInt(page.address)
                output.writeInt(page.data.size)
                output.write(page.data)
            }
            output.writeBoolean(recovery.secondPage != null)
            recovery.secondPage?.let(output::write)
            output.flush()
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    override fun clear() = file.delete()
}
