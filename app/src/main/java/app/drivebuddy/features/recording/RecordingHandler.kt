package app.drivebuddy.features.recording

import android.util.Log
import app.drivebuddy.features.clock.AlarmTime
import app.drivebuddy.service.Conversation

/** "Start recording" / "stop recording". */
class RecordingHandler(private val c: Conversation, private val recorder: VoiceRecorder) {

    fun start() {
        if (recorder.isRecording) {
            Log.i(TAG, "recording: start requested, already recording")
            c.reply("I'm already recording.")
            return
        }
        c.reply(if (recorder.start()) "Recording." else "I couldn't start recording.")
    }

    fun stop() {
        val seconds = recorder.stop()
        Log.i(TAG, "recording: stop requested, ${if (seconds == null) "nothing was recording" else "$seconds s"}")
        c.reply(
            when {
                seconds == null -> "I'm not recording."
                seconds < 1 -> "Saved."
                else -> "Saved. ${AlarmTime.speakDuration(seconds)}."
            }
        )
    }

    private companion object { const val TAG = "DriveBuddy" }
}