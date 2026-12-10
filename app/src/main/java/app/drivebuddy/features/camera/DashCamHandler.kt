package app.drivebuddy.features.camera

import android.os.Handler
import android.os.Looper
import app.drivebuddy.service.Conversation
import android.util.Log
import app.drivebuddy.command.YesNo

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
        if (!dashCam.isRunning) {
            stopNow()   // keeps the "The dash cam isn't on." reply
            return
        }
        val minutes = dashCam.unsavedPieces + 1   // finished pieces + the current one
        val spoken = if (minutes == 1) "the last minute" else "the last $minutes minutes"
        Log.i("DriveBuddy", "dashcam: asking save or delete before stopping, $minutes minutes on hand")
        askSaveOrDelete("Save $spoken before stopping?", retry = true)
    }

    private fun askSaveOrDelete(prompt: String, retry: Boolean) {
        conversation.ask(prompt) { answer ->
            when (YesNo.parse(answer)) {
                true -> stopAndSaveNow()
                false -> stopNow()   // delete and stop
                null -> if (retry) {
                    Log.i("DriveBuddy", "dashcam: unclear answer, asking once more")
                    askSaveOrDelete("Sorry, save the footage? Say yes or no.", retry = false)
                } else {
                    Log.i("DriveBuddy", "dashcam: still unclear, leaving it recording")
                    conversation.reply("Okay, still recording.")
                }
            }
        }
    }

    private fun stopAndSaveNow() {
        dashCam.stopAndSave { queued ->
            main.post {
                conversation.reply(if (queued == null) "The dash cam isn't on." else "Saved. Dash cam off.")
            }
        }
    }

    private fun stopNow() {
        dashCam.stop { wasOn ->
            main.post { conversation.reply(if (wasOn) "Deleted. Dash cam off." else "The dash cam isn't on.") }
        }
    }

    private fun stopAndSaveNow(minutes: Int) {
        dashCam.stopAndSave { queued ->
            main.post {
                conversation.reply(
                    if (queued == null) "The dash cam isn't on."
                    else "Saved. Dash cam off."
                )
            }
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