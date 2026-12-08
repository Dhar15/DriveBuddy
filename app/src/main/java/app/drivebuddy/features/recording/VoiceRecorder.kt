package app.drivebuddy.features.recording

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Records the microphone to a WAV file in the phone's Recordings folder. Files are never deleted by the app. */
class VoiceRecorder(private val context: Context) {

    private companion object {
        const val TAG = "DriveBuddy"
        const val SAMPLE_RATE = 16_000
        const val CHUNK = SAMPLE_RATE / 5      // 200 ms per read
        const val MAX_MINUTES = 180L           // safety stop, about 350 MB
        const val HEADER_REFRESH_MS = 5_000L
        const val HEARTBEAT_MS = 30_000L
        const val SILENT_WARN_CHUNKS = 15      // 3 s of exact silence
    }

    @Volatile private var running = false
    @Volatile private var worker: Thread? = null
    @Volatile private var lastSeconds = 0

    val isRecording: Boolean get() = running

    /** Starts recording. False if it could not start (the reason is logged). */
    @Synchronized
    fun start(): Boolean {
        if (running) return false
        val uri = createFile() ?: return false
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "rw")
        } catch (e: Exception) {
            Log.e(TAG, "recording: could not open the file: ${e.javaClass.simpleName}")
            null
        }
        if (pfd == null) {
            context.contentResolver.delete(uri, null, null)
            return false
        }
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuffer * 4, SAMPLE_RATE * 2),
            )
        } catch (e: Exception) {
            Log.e(TAG, "recording: microphone failed: ${e.javaClass.simpleName}")
            null
        }
        if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "recording: microphone not available")
            record?.release()
            pfd.close()
            context.contentResolver.delete(uri, null, null)
            return false
        }
        running = true
        val startedAt = SystemClock.elapsedRealtime()
        worker = Thread({ capture(record, pfd, uri, startedAt) }, "voice-recorder").also { it.start() }
        return true
    }

    /** Stops and finishes the file. Returns the length in seconds, or null if nothing was recording. */
    @Synchronized
    fun stop(): Int? {
        val thread = worker ?: return null
        running = false
        try { thread.join(3_000) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        return lastSeconds
    }

    fun release() { stop() }

    private fun createFile(): Uri? {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date())
        val folder = if (Build.VERSION.SDK_INT >= 31) "Recordings/DriveBuddy" else "Music/DriveBuddy"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "DriveBuddy $stamp.wav")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, folder)
            put(MediaStore.Audio.Media.IS_PENDING, 1) // hidden from other apps until it is finished
        }
        return try {
            context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                .also { if (it == null) Log.e(TAG, "recording: the phone refused to create the file") }
        } catch (e: Exception) {
            Log.e(TAG, "recording: could not create the file: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun capture(record: AudioRecord, pfd: ParcelFileDescriptor, uri: Uri, startedAt: Long) {
        val out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        val channel = out.channel
        val chunk = ShortArray(CHUNK)
        val bytes = ByteArray(CHUNK * 2)
        var dataBytes = 0L
        var peak = 0
        var silentRun = 0
        var silentTotal = 0
        var warned = false
        var lastHeader = startedAt
        var lastBeat = startedAt
        try {
            out.write(WavHeader.build(0, SAMPLE_RATE))
            record.startRecording()
            Log.i(TAG, "recording: started")
            while (running) {
                val n = record.read(chunk, 0, chunk.size)
                if (n < 0) { Log.w(TAG, "recording: read error $n"); break }
                if (n == 0) continue
                var chunkPeak = 0
                for (i in 0 until n) {
                    val s = chunk[i].toInt()
                    val a = abs(s)
                    if (a > chunkPeak) chunkPeak = a
                    bytes[2 * i] = s.toByte()
                    bytes[2 * i + 1] = (s shr 8).toByte()
                }
                out.write(bytes, 0, n * 2)
                dataBytes += n * 2
                peak = max(peak, chunkPeak)

                // Exact silence usually means another app is holding the microphone.
                if (chunkPeak == 0) {
                    silentRun++; silentTotal++
                    if (silentRun == SILENT_WARN_CHUNKS && !warned) {
                        warned = true
                        Log.w(TAG, "recording: the microphone has returned silence for 3 s (shared with something else?)")
                    }
                } else {
                    if (warned) Log.i(TAG, "recording: sound is back after about ${silentRun / 5} s of silence")
                    silentRun = 0; warned = false
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastHeader >= HEADER_REFRESH_MS) { refreshHeader(channel, out, dataBytes); lastHeader = now }
                if (now - lastBeat >= HEARTBEAT_MS) {
                    Log.i(TAG, "recording: ${(now - startedAt) / 1000} s, ${dataBytes / 1024} KB, peak=$peak")
                    peak = 0; lastBeat = now
                }
                if (now - startedAt > MAX_MINUTES * 60_000) {
                    Log.w(TAG, "recording: reached the $MAX_MINUTES-minute limit, stopping")
                    running = false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "recording: stopped by an error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { record.stop() } catch (e: IllegalStateException) { }
            record.release()
            try { refreshHeader(channel, out, dataBytes) } catch (e: Exception) {
                Log.e(TAG, "recording: could not finish the file header: ${e.javaClass.simpleName}")
            }
            try { out.close() } catch (e: Exception) { }
            try {
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                Log.e(TAG, "recording: could not publish the file: ${e.javaClass.simpleName}")
            }
            lastSeconds = (dataBytes / (SAMPLE_RATE * 2)).toInt()
            running = false
            worker = null
            Log.i(TAG, "recording: finished, $lastSeconds s, ${dataBytes / 1024} KB, about ${silentTotal / 5} s of it silent")
        }
    }

    /** Rewrites the header with the length so far, so a killed app still leaves a playable file. */
    private fun refreshHeader(channel: FileChannel, out: FileOutputStream, dataBytes: Long) {
        val end = channel.position()
        channel.position(0)
        out.write(WavHeader.build(dataBytes, SAMPLE_RATE))
        channel.position(end)
    }
}