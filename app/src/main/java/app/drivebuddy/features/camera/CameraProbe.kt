package app.drivebuddy.features.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat

/** Temporary: only checks whether the service may open the camera right now. */
class CameraProbe(private val context: Context) {

    @SuppressLint("MissingPermission")
    fun run() {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        Log.i(TAG, "camera probe: permission granted=$granted")
        if (!granted) return

        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
        }
        if (id == null) {
            Log.w(TAG, "camera probe: no back camera found")
            return
        }

        val thread = HandlerThread("camera-probe").apply { start() }
        val handler = Handler(thread.looper)
        val begun = System.currentTimeMillis()
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    Log.i(TAG, "camera probe: OPENED in ${System.currentTimeMillis() - begun} ms")
                    camera.close()
                    thread.quitSafely()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "camera probe: disconnected")
                    camera.close()
                    thread.quitSafely()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "camera probe: error code $error")
                    camera.close()
                    thread.quitSafely()
                }
            }, handler)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "camera probe: access exception, reason ${e.reason}")
            thread.quitSafely()
        } catch (e: SecurityException) {
            Log.w(TAG, "camera probe: security exception: ${e.message}")
            thread.quitSafely()
        }
    }

    private companion object { const val TAG = "DriveBuddy" }
}