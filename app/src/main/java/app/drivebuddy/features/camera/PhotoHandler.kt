package app.drivebuddy.features.camera

import android.os.Handler
import android.os.Looper
import android.util.Log
import app.drivebuddy.service.Conversation

class PhotoHandler(
    private val conversation: Conversation,
    private val photo: PhotoCapture,
) {
    private val main = Handler(Looper.getMainLooper())

    fun take() {
        Log.i("DriveBuddy", "photo: requested")
        photo.take { ok ->
            main.post {
                conversation.reply(if (ok) "Captured." else "I couldn't take the photo.")
            }
        }
    }
}