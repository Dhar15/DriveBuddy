package app.drivebuddy.features.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.abs

/**
 * Takes one photo with the back camera and no UI: open, warm up a few frames so exposure and
 * focus settle, capture a JPEG, save it to Pictures/DriveBuddy. Result is reported once.
 */
class PhotoCapture(private val context: Context) {

    @Volatile private var busy = false

    /** [onDone] is called exactly once, on a background thread. */
    @SuppressLint("MissingPermission")
    fun take(onDone: (Boolean) -> Unit) {
        if (busy) {
            Log.w(TAG, "photo: already taking one")
            onDone(false)
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            Log.w(TAG, "photo: camera permission missing")
            onDone(false)
            return
        }
        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
        }
        if (id == null) {
            Log.w(TAG, "photo: no back camera")
            onDone(false)
            return
        }
        busy = true
        Shot(manager, id, onDone).start()
    }

    private inner class Shot(
        private val manager: CameraManager,
        private val id: String,
        private val onDone: (Boolean) -> Unit,
    ) {
        private val thread = HandlerThread("photo-capture").also { it.start() }
        private val handler = Handler(thread.looper)
        private val executor = Executor { handler.post(it) }
        private val begun = SystemClock.elapsedRealtime()

        private var camera: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var warm: ImageReader? = null
        private var still: ImageReader? = null
        private var warmFrames = 0
        private var captured = false
        private var done = false
        private var sensorOrientation = 0

        @SuppressLint("MissingPermission")
        fun start() {
            handler.postDelayed({ finish(false, "timed out") }, TIMEOUT_MS)
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(cam: CameraDevice) {
                        camera = cam
                        Log.i(TAG, "photo: camera opened after ${elapsed()} ms")
                        if (done) cam.close() else openSession(cam)
                    }

                    override fun onDisconnected(cam: CameraDevice) {
                        cam.close()
                        finish(false, "camera disconnected")
                    }

                    override fun onError(cam: CameraDevice, error: Int) {
                        cam.close()
                        finish(false, "camera error $error")
                    }
                }, handler)
            } catch (e: CameraAccessException) {
                finish(false, "access exception, reason ${e.reason}")
            } catch (e: SecurityException) {
                finish(false, "security exception")
            }
        }

        private fun openSession(cam: CameraDevice) {
            val chars = manager.getCameraCharacteristics(id)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val stillSize = map?.getOutputSizes(ImageFormat.JPEG)
                ?.filter { it.width * it.height <= MAX_PIXELS }
                ?.maxByOrNull { it.width * it.height }
            val warmSize = map?.getOutputSizes(ImageFormat.YUV_420_888)
                ?.minByOrNull { abs(it.width * it.height - WARM_PIXELS) }
            if (stillSize == null || warmSize == null) {
                finish(false, "no usable sizes")
                return
            }
            Log.i(TAG, "photo: still ${stillSize.width}x${stillSize.height}, warm-up ${warmSize.width}x${warmSize.height}")

            val warmReader = ImageReader.newInstance(warmSize.width, warmSize.height, ImageFormat.YUV_420_888, 2)
            val stillReader = ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 1)
            warm = warmReader
            still = stillReader
            warmReader.setOnImageAvailableListener({ reader ->
                reader.acquireLatestImage()?.close()
                warmFrames++
                if (warmFrames == WARM_FRAMES) capture()
            }, handler)

            val outputs = listOf(OutputConfiguration(warmReader.surface), OutputConfiguration(stillReader.surface))
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        if (done) return
                        Log.i(TAG, "photo: session ready after ${elapsed()} ms, warming up")
                        val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(warmReader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        s.setRepeatingRequest(request.build(), null, handler)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        finish(false, "session configuration failed")
                    }
                },
            )
            try {
                cam.createCaptureSession(config)
            } catch (e: CameraAccessException) {
                finish(false, "session exception, reason ${e.reason}")
            }
        }

        private fun capture() {
            val s = session ?: return
            val cam = camera ?: return
            val stillReader = still ?: return
            if (captured || done) return
            captured = true
            Log.i(TAG, "photo: warmed up ($warmFrames frames) after ${elapsed()} ms, capturing")
            try {
                s.stopRepeating()
                stillReader.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage()
                    if (image == null) {
                        finish(false, "no image delivered")
                        return@setOnImageAvailableListener
                    }
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                    image.close()
                    finish(save(bytes), "captured ${bytes.size / 1024} KB")
                }, handler)
                val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(stillReader.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                    set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                }
                s.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(
                        session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure,
                    ) {
                        finish(false, "capture failed, reason ${failure.reason}")
                    }
                }, handler)
            } catch (e: CameraAccessException) {
                finish(false, "capture exception, reason ${e.reason}")
            }
        }

        private fun save(bytes: ByteArray): Boolean {
            val name = "DriveBuddy_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/DriveBuddy")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                Log.w(TAG, "photo: could not create the file")
                return false
            }
            return try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("no output stream")
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                Log.i(TAG, "photo: saved $name")
                true
            } catch (e: Exception) {
                Log.w(TAG, "photo: saving failed: ${e.javaClass.simpleName}")
                resolver.delete(uri, null, null)
                false
            }
        }

        private fun finish(ok: Boolean, why: String) {
            if (done) return
            done = true
            Log.i(TAG, "photo: ${if (ok) "finished" else "FAILED"}, $why, total ${elapsed()} ms")
            handler.removeCallbacksAndMessages(null)
            runCatching { session?.close() }
            runCatching { camera?.close() }
            runCatching { warm?.close() }
            runCatching { still?.close() }
            busy = false
            thread.quitSafely()
            onDone(ok)
        }

        private fun elapsed() = SystemClock.elapsedRealtime() - begun
    }

    private companion object {
        const val TAG = "DriveBuddy"
        const val WARM_FRAMES = 15
        const val WARM_PIXELS = 640 * 480
        const val MAX_PIXELS = 12_000_000
        const val TIMEOUT_MS = 8_000L
    }
}