package app.drivebuddy.features.camera

import android.os.Handler
import android.os.Looper
import app.drivebuddy.service.Conversation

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
        dashCam.stop { wasOn ->
            main.post { conversation.reply(if (wasOn) "Dash cam off." else "The dash cam isn't on.") }
        }
    }
}