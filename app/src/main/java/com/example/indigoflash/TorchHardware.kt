package com.example.indigoflash

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Process
import java.util.concurrent.locks.LockSupport

class TorchHardware(context: Context) {
    private val application = context.applicationContext
    class Unavailable : IllegalStateException()

    fun transmit(pulses: List<AbsoluteTransmitter.Pulse>, deadline: Long) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + Process.THREAD_PRIORITY_MORE_FAVORABLE) }
        catch (_: SecurityException) { }
        val manager = application.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: throw Unavailable()
        val cameras = manager.cameraIdList.map { id -> id to manager.getCameraCharacteristics(id) }
        val flashCameras = cameras.filter { it.second.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
        val camera = flashCameras.firstOrNull { it.second.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
            ?: flashCameras.firstOrNull() ?: throw Unavailable()
        AbsoluteTransmitter(System::nanoTime, ::waitUntil) { manager.setTorchMode(camera.first, it) }
            .transmit(pulses, startAtNanos = deadline)
    }

    private fun waitUntil(deadline: Long) {
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return
            if (remaining > 200_000L) LockSupport.parkNanos(remaining - 200_000L)
        }
    }
}
