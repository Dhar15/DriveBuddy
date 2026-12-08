package app.drivebuddy.features.camera

import android.os.Handler
import android.os.Looper
import app.drivebuddy.features.clock.AlarmTime
import app.drivebuddy.service.Conversation

class VideoHandler(
    private val conversation: Conversation,
    private val video: VideoRecorder,
) {
    private val main = Handler(Looper.getMainLooper())

    fun start() {
        if (video.isRecording) {
            conversation.reply("I'm already recording video.")
            return
        }
        video.start { ok ->
            main.post { conversation.reply(if (ok) "Recording started." else "I couldn't start the video.") }
        }
    }

    fun stop() {
        video.stop { seconds ->
            main.post {
                conversation.reply(
                    when (seconds) {
                        null -> "I'm not recording video."
                        else -> "Saved. ${AlarmTime.speakDuration(seconds)}."
                    }
                )
            }
        }
    }
}