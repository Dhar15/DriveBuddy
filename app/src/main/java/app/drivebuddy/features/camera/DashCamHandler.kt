package app.drivebuddy.features.camera

import android.os.Handler
import android.os.Looper
import app.drivebuddy.service.Conversation
import android.util.Log

class DashCamHandler(
    private val conversation: Conversation,
    private val dashCam: DashCam,
) {
    private val main = Handler(Looper.getMainLooper())

    fun start() {
        if (dashCam.isRunning) {
            conversation.reply("The dash cam is already on.")
            return
        }
        dashCam.start { ok ->
            main.post { conversation.reply(if (ok) "Dash cam on." else "I couldn't start the dash cam.") }
        }
    }

    fun stop() {
        val pieces = dashCam.unsavedPieces
        if (dashCam.isRunning && pieces > 0) {
            val spoken = if (pieces == 1) "a minute" else "$pieces minutes"
            Log.i("DriveBuddy", "dashcam: asking before stopping, $pieces unsaved pieces")
            conversation.askYesNo("There are about $spoken of unsaved footage. Stop and delete it?", quiet = false) {
                stopNow()
            }
            return
        }
        stopNow()
    }

    private fun stopNow() {
        dashCam.stop { wasOn ->
            main.post { conversation.reply(if (wasOn) "Dash cam off." else "The dash cam isn't on.") }
        }
    }

    fun save() {
        dashCam.save { queued ->
            main.post {
                val minutes = (queued ?: 0) + 1
                conversation.reply(
                    when {
                        queued == null -> "The dash cam isn't on."
                        minutes == 1 -> "Saving the last minute."
                        else -> "Saving the last $minutes minutes."
                    }
                )
            }
        }
    }
}