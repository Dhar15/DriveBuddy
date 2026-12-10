package app.drivebuddy.features.camera

import android.Manifest
import android.annotation.SuppressLint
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
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.Executor
import android.content.ContentValues
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.collections.remove
import kotlin.div
import kotlin.text.format
import kotlin.text.insert
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import java.nio.ByteBuffer

/**
 * Loop recording: 720p video with audio in 1-minute pieces in private storage; only the most
 * recent [KEEP_PIECES] finished pieces are kept. The recorder switches files by itself, so there
 * is no gap between pieces.
 */
class DashCam(private val context: Context) {

    @Volatile var isRunning = false
        private set
    @Volatile var unsavedPieces = 0
        private set
    @Volatile private var busy = false

    private val dir = File(context.filesDir, "dashcam")
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    private var current: File? = null
    private var next: File? = null
    private val finished = ArrayDeque<File>()
    private val batch = mutableListOf<File>()
    private var savePending = false
    private val saving: MutableSet<File> = ConcurrentHashMap.newKeySet()
    private val saver = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashcam-save").apply { isDaemon = true }
    }
    private var pieceCount = 0
    private var startedAt = 0L

    @SuppressLint("MissingPermission")
    fun start(onResult: (Boolean) -> Unit) {
        if (busy) {
            Log.w(TAG, "dashcam: already busy")
            onResult(false)
            return
        }
        val camOk = granted(Manifest.permission.CAMERA)
        val micOk = granted(Manifest.permission.RECORD_AUDIO)
        if (!camOk || !micOk) {
            Log.w(TAG, "dashcam: permission missing, camera=$camOk microphone=$micOk")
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
            Log.w(TAG, "dashcam: no back camera or no ${WIDTH}x$HEIGHT recording size")
            onResult(false)
            return
        }
        busy = true
        dir.mkdirs()
        val stale = dir.listFiles().orEmpty().filter { it !in saving }
        stale.forEach { it.delete() }
        if (stale.isNotEmpty()) Log.i(TAG, "dashcam: removed ${stale.size} leftover pieces")
        finished.clear()
        batch.clear()
        pieceCount = 0
        savePending = false
        unsavedPieces = 0

        val t = HandlerThread("dashcam").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        val begun = SystemClock.elapsedRealtime()
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    camera = cam
                    Log.i(TAG, "dashcam: camera opened after ${SystemClock.elapsedRealtime() - begun} ms")
                    openSession(cam, h, onResult)
                }

                override fun onDisconnected(cam: CameraDevice) {
                    Log.w(TAG, "dashcam: camera disconnected (running=$isRunning)")
                    cam.close()
                    if (isRunning) h.post { shutDown(deletePieces = false, reason = "camera disconnected") }
                    else abandon(onResult, "camera disconnected")
                }

                override fun onError(cam: CameraDevice, error: Int) {
                    Log.w(TAG, "dashcam: camera error $error (running=$isRunning)")
                    cam.close()
                    if (isRunning) h.post { shutDown(deletePieces = false, reason = "camera error $error") }
                    else abandon(onResult, "camera error $error")
                }
            }, h)
        } catch (e: CameraAccessException) {
            abandon(onResult, "access exception, reason ${e.reason}")
        } catch (e: SecurityException) {
            abandon(onResult, "security exception")
        }
    }

    /** [onDone] gets true if the dash cam was on. Unsaved pieces are deleted. */
    fun stop(onDone: (Boolean) -> Unit) {
        val h = handler
        if (!isRunning || h == null) {
            onDone(false)
            return
        }
        Log.i(TAG, "dashcam: stop requested")
        h.post {
            shutDown(deletePieces = true, reason = "stopped by request")
            onDone(true)
        }
    }

    /** Saves every finished piece plus the current one, then stops. [onDone] gets the number of pieces queued, or null if the dash cam is off. */
    fun stopAndSave(onDone: (Int?) -> Unit) {
        val h = handler
        if (!isRunning || h == null) {
            onDone(null)
            return
        }
        h.post {
            val queued = finished.toList()
            finished.clear()
            unsavedPieces = 0
            batch.addAll(queued)
            savePending = true   // makes shutDown() queue the current piece after recorder.stop()
            Log.i(TAG, "dashcam: stop and save, ${queued.size} finished pieces queued plus the current one")
            shutDown(deletePieces = true, reason = "stopped and saved")
            onDone(queued.size + 1)
        }
    }

    /** [onDone] gets how many finished pieces were queued, or null if the dash cam is off. */
    fun save(onDone: (Int?) -> Unit) {
        val h = handler
        if (!isRunning || h == null) {
            onDone(null)
            return
        }
        h.post {
            val queued = finished.toList()
            finished.clear()
            unsavedPieces = 0
            savePending = true
            Log.i(TAG, "dashcam: save requested, ${queued.size} finished pieces queued, the current piece follows")
            batch.addAll(queued)
            onDone(queued.size)
        }
    }

    fun release() {
        if (isRunning) stop { }
    }

    private fun queueSave(file: File) {
        saving.add(file)
        saver.execute {
            try {
                saveToGallery(file)
            } finally {
                saving.remove(file)
            }
        }
    }

    private fun queueSaveBatch(files: List<File>) {
        if (files.isEmpty()) return
        saving.addAll(files)
        saver.execute {
            val merged = File(context.cacheDir, "dashcam_merged_${System.currentTimeMillis()}.mp4")
            try {
                val began = SystemClock.elapsedRealtime()
                if (merge(files, merged)) {
                    Log.i(TAG, "dashcam: merged ${files.size} pieces in ${SystemClock.elapsedRealtime() - began} ms")
                    merged.setLastModified(files.last().lastModified())
                    saveToGallery(merged)
                    files.forEach { it.delete() }
                } else {
                    Log.w(TAG, "dashcam: merge failed, saving pieces separately")
                    files.forEach { saveToGallery(it) }
                }
            } finally {
                merged.delete()
                saving.removeAll(files.toSet())
            }
        }
    }

    private fun merge(files: List<File>, out: File): Boolean {
        if (files.size == 1) return runCatching { files[0].copyTo(out, true); true }.getOrDefault(false)
        var muxer: MediaMuxer? = null
        var started = false
        try {
            muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(ORIENTATION_HINT)
            val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val trackFor = HashMap<String, Int>()   // "video"/"audio" -> muxer track
            var offsetUs = 0L

            files.forEachIndexed { index, file ->
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(file.path)
                    val map = HashMap<Int, Int>()    // extractor track -> muxer track
                    for (i in 0 until ex.trackCount) {
                        val fmt = ex.getTrackFormat(i)
                        val kind = fmt.getString(android.media.MediaFormat.KEY_MIME)?.substringBefore('/') ?: continue
                        if (kind != "video" && kind != "audio") continue
                        if (index == 0) trackFor[kind] = muxer.addTrack(fmt)
                        trackFor[kind]?.let { map[i] = it; ex.selectTrack(i) }
                    }
                    if (index == 0) { muxer.start(); started = true }
                    var lastUs = 0L
                    while (true) {
                        val track = ex.sampleTrackIndex
                        if (track < 0) break
                        info.offset = 0
                        info.size = ex.readSampleData(buffer, 0)
                        if (info.size < 0) break
                        info.presentationTimeUs = ex.sampleTime + offsetUs
                        info.flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                            MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer.writeSampleData(map.getValue(track), buffer, info)
                        lastUs = maxOf(lastUs, ex.sampleTime)
                        ex.advance()
                    }
                    offsetUs += lastUs + 33_000   // next piece starts one frame after this one ends
                } finally {
                    ex.release()
                }
            }
            return true
        } catch (e: Exception) {
            Log.w(TAG, "dashcam: merge error ${e.javaClass.simpleName}: ${e.message}")
            return false
        } finally {
            runCatching { if (started) muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    private fun saveToGallery(file: File) {
        if (!file.exists() || file.length() == 0L) {
            Log.w(TAG, "dashcam: piece missing or empty, skipped")
            return
        }
        val name = "DriveBuddy_dashcam_" +
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(file.lastModified())) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/DriveBuddy")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            Log.w(TAG, "dashcam: could not create the saved file")
            return
        }
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("no output stream")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            Log.i(TAG, "dashcam: saved a piece, ${file.length() / 1024} KB")
            file.delete()
        } catch (e: Exception) {
            Log.w(TAG, "dashcam: saving a piece failed: ${e.javaClass.simpleName}")
            resolver.delete(uri, null, null)
        }
    }

    private fun openSession(cam: CameraDevice, h: Handler, onResult: (Boolean) -> Unit) {
        try {
            val first = newPiece()
            current = first
            val rec = buildRecorder(first, h)
            recorder = rec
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
                            next = newPiece()
                            rec.setNextOutputFile(next!!)
                            startedAt = SystemClock.elapsedRealtime()
                            isRunning = true
                            Log.i(TAG, "dashcam: on, pieces of ${PIECE_BYTES / 1_000_000} MB, keeping $KEEP_PIECES")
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

    private fun buildRecorder(first: File, h: Handler): MediaRecorder {
        val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context)
        else @Suppress("DEPRECATION") MediaRecorder()
        rec.setAudioSource(MediaRecorder.AudioSource.MIC)
        rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        rec.setOutputFile(first)
        rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        rec.setVideoSize(WIDTH, HEIGHT)
        rec.setVideoFrameRate(30)
        rec.setVideoEncodingBitRate(5_000_000)
        rec.setAudioEncodingBitRate(96_000)
        rec.setAudioSamplingRate(44_100)
        rec.setOrientationHint(ORIENTATION_HINT)
        rec.setMaxFileSize(PIECE_BYTES)
        rec.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED -> h.post { rollOver() }
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED,
                MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ->
                    h.post { shutDown(deletePieces = false, reason = "recorder hit its limit without switching files") }
            }
        }
        rec.prepare()
        return rec
    }

    /** The recorder has closed the finished piece and started [next]. */
    private fun rollOver() {
        val rec = recorder ?: return
        val done = current ?: return
        if (savePending) {
            savePending = false
            batch.add(done)
            queueSaveBatch(batch.toList())
            batch.clear()
        } else {
            finished.addLast(done)
        }
        current = next
        pieceCount++
        try {
            next = newPiece()
            rec.setNextOutputFile(next!!)
        } catch (e: Exception) {
            Log.w(TAG, "dashcam: could not queue the next piece: ${e.javaClass.simpleName}")
        }
        var deleted = 0
        while (finished.size > KEEP_PIECES) {
            finished.removeFirst().delete()
            deleted++
        }
        unsavedPieces = finished.size
        Log.i(TAG, "dashcam: piece $pieceCount done (${done.length() / 1024} KB), keeping ${finished.size}, deleted $deleted")
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val minutes = (SystemClock.elapsedRealtime() - startedAt) / 60_000
            val mb = dir.listFiles().orEmpty().sumOf { it.length() } / (1024 * 1024)
            Log.i(TAG, "dashcam: running $minutes min, ${finished.size} pieces kept, $mb MB on disk")
            handler?.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private fun shutDown(deletePieces: Boolean, reason: String) {
        if (!isRunning) return
        isRunning = false
        unsavedPieces = finished.size
        handler?.removeCallbacks(heartbeat)
        runCatching { session?.stopRepeating() }
        runCatching { recorder?.stop() }
            .onFailure { Log.w(TAG, "dashcam: recorder.stop failed: ${it.message}") }
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { recorder?.reset() }
        runCatching { recorder?.release() }
        if (deletePieces) {
            if (savePending) {
                current?.let { if (it.length() > 0) batch.add(it) }
                queueSaveBatch(batch.toList())
                batch.clear()
                savePending = false
            }
            dir.listFiles().orEmpty().filter { it !in saving }.forEach { it.delete() }
            finished.clear()
        }
        Log.i(TAG, "dashcam: off ($reason), ran $pieceCount full pieces, ${dir.listFiles().orEmpty().size} files left")
        session = null; camera = null; recorder = null; current = null; next = null
        thread?.quitSafely()
        thread = null; handler = null
        busy = false
    }

    private fun abandon(onResult: (Boolean) -> Unit, why: String) {
        Log.w(TAG, "dashcam: could not start, $why")
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { recorder?.release() }
        dir.listFiles().orEmpty().forEach { it.delete() }
        session = null; camera = null; recorder = null; current = null; next = null
        thread?.quitSafely()
        thread = null; handler = null
        busy = false
        onResult(false)
    }

    private fun newPiece() = File(dir, "piece_%05d.mp4".format(nextIndex++))
    private var nextIndex = 0

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TAG = "DriveBuddy"
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val ORIENTATION_HINT = 0
        const val PIECE_BYTES = 40_000_000L
        const val KEEP_PIECES = 29
        const val HEARTBEAT_MS = 60_000L
    }
}