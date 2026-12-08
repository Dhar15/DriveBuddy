package app.drivebuddy.features.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.net.Uri
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Records one 720p clip with audio from the back camera, no UI, into Movies/DriveBuddy.
 * start/stop report on a background thread.
 */
class VideoRecorder(private val context: Context) {

    @Volatile var isRecording = false
        private set
    @Volatile private var busy = false

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var name = ""
    private var startedAt = 0L

    @SuppressLint("MissingPermission")
    fun start(onResult: (Boolean) -> Unit) {
        if (busy) {
            Log.w(TAG, "video: already busy")
            onResult(false)
            return
        }
        val camOk = granted(Manifest.permission.CAMERA)
        val micOk = granted(Manifest.permission.RECORD_AUDIO)
        if (!camOk || !micOk) {
            Log.w(TAG, "video: permission missing, camera=$camOk microphone=$micOk")
            onResult(false)
            return
        }
        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
        }
        val sizes = id?.let {
            manager.getCameraCharacteristics(it)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)
        }
        if (id == null || sizes?.any { it.width == WIDTH && it.height == HEIGHT } != true) {
            Log.w(TAG, "video: no back camera or no ${WIDTH}x$HEIGHT recording size")
            onResult(false)
            return
        }
        if (!createFile()) {
            onResult(false)
            return
        }
        busy = true
        val t = HandlerThread("video-recorder").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        val begun = SystemClock.elapsedRealtime()
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    camera = cam
                    Log.i(TAG, "video: camera opened after ${SystemClock.elapsedRealtime() - begun} ms")
                    openSession(cam, manager, id, onResult)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    Log.w(TAG, "video: camera disconnected (recording=$isRecording)")
                    cam.close()
                    if (isRecording) h.post { finishClip(onDone = {}) } else abandon(onResult, "camera disconnected")
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    Log.w(TAG, "video: camera error $error (recording=$isRecording)")
                    cam.close()
                    if (isRecording) h.post { finishClip(onDone = {}) } else abandon(onResult, "camera error $error")
                }
            }, h)
        } catch (e: CameraAccessException) {
            abandon(onResult, "access exception, reason ${e.reason}")
        } catch (e: SecurityException) {
            abandon(onResult, "security exception")
        }
    }

    /** [onDone] gets the clip length in seconds, or null if nothing was saved. */
    fun stop(onDone: (Int?) -> Unit) {
        val h = handler
        if (!isRecording || h == null) {
            onDone(null)
            return
        }
        Log.i(TAG, "video: stop requested")
        h.post { finishClip(onDone) }
    }

    fun release() {
        if (isRecording) stop { }
    }

    private fun openSession(cam: CameraDevice, manager: CameraManager, id: String, onResult: (Boolean) -> Unit) {
        val h = handler ?: return
        try {
            val sensor = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val rec = buildRecorder(h)
            recorder = rec
            Log.i(TAG, "video: recorder prepared (sensor orientation $sensor, hint $ORIENTATION_HINT)")
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(rec.surface)),
                Executor { h.post(it) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(rec.surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            s.setRepeatingRequest(request.build(), null, h)
                            rec.start()
                            startedAt = SystemClock.elapsedRealtime()
                            isRecording = true
                            Log.i(TAG, "video: recording started ($name)")
                            h.postDelayed(heartbeat, HEARTBEAT_MS)
                            onResult(true)
                        } catch (e: Exception) {
                            abandon(onResult, "start failed: ${e.javaClass.simpleName}")
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        abandon(onResult, "session configuration failed")
                    }
                },
            )
            cam.createCaptureSession(config)
        } catch (e: Exception) {
            abandon(onResult, "setup failed: ${e.javaClass.simpleName}")
        }
    }

    private fun buildRecorder(h: Handler): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context)
        else @Suppress("DEPRECATION") MediaRecorder()
        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(pfd!!.fileDescriptor)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        rec.setVideoSize(WIDTH, HEIGHT)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(5_000_000)
        rec.setAudioEncodingBitRate(96_000)
        rec.setAudioSamplingRate(44_100)
        rec.setOrientationHint(ORIENTATION_HINT)
        rec.setMaxDuration(MAX_MS)
        rec.setOnInfoListener { _, what, _ ->
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                Log.i(TAG, "video: maximum length reached, stopping")
                h.post { finishClip(onDone = {}) }
            }
        }
        rec.prepare()
        return rec
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val seconds = (SystemClock.elapsedRealtime() - startedAt) / 1000
            val kb = (pfd?.statSize ?: 0L) / 1024
            Log.i(TAG, "video: recording, $seconds s, $kb KB so far")
            handler?.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private fun finishClip(onDone: (Int?) -> Unit) {
        if (!isRecording) {
            onDone(null)
            return
        }
        isRecording = false
        handler?.removeCallbacks(heartbeat)
        val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
        var saved = true
        runCatching { session?.stopRepeating() }
        try {
            recorder?.stop()
        } catch (e: RuntimeException) {
            saved = false
            Log.w(TAG, "video: recorder.stop failed (clip too short?): ${e.message}")
        }
        val kb = (pfd?.statSize ?: 0L) / 1024
        cleanup(deleteFile = !saved)
        Log.i(TAG, "video: finished, $seconds s, $kb KB, saved=$saved")
        onDone(if (saved) seconds else null)
    }

    private fun abandon(onResult: (Boolean) -> Unit, why: String) {
        Log.w(TAG, "video: could not start, $why")
        cleanup(deleteFile = true)
        onResult(false)
    }

    private fun cleanup(deleteFile: Boolean) {
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        runCatching { pfd?.close() }
        val u = uri
        if (u != null) {
            if (deleteFile) {
                runCatching { context.contentResolver.delete(u, null, null) }
            } else {
                runCatching {
                    context.contentResolver.update(
                        u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null
                    )
                }
            }
        }
        session = null; camera = null; recorder = null; pfd = null; uri = null
        thread?.quitSafely()
        thread = null; handler = null
        busy = false
    }

    private fun createFile(): Boolean {
        name = "DriveBuddy_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DriveBuddy")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        val p = u?.let { resolver.openFileDescriptor(it, "rw") }
        if (u == null || p == null) {
            Log.w(TAG, "video: could not create the file")
            u?.let { resolver.delete(it, null, null) }
            return false
        }
        uri = u
        pfd = p
        return true
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "DriveBuddy"
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val ORIENTATION_HINT = 0 // 0 = phone mounted landscape, camera on top-left; 180 if upside down
        const val MAX_MS = 10 * 60 * 1000
        const val HEARTBEAT_MS = 30_000L
    }
}