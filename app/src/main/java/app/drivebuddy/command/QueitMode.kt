package app.drivebuddy.common

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager

/** When the phone has been silenced on purpose, the wake word must never act. */
object QuietMode {

    /** Why the wake word should be ignored right now, or null if it may wake us. */
    fun reason(context: Context): String? {
        val audio = context.getSystemService(AudioManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        return reason(audio.ringerMode, notifications.currentInterruptionFilter)
    }

    /** The decision itself, free of Android objects so it can be unit-tested. */
    fun reason(ringerMode: Int, interruptionFilter: Int): String? = when {
        // DND makes Android report the ringer as silent too, so check it first to name the real cause
        interruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                interruptionFilter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> "Do Not Disturb is on"
        ringerMode != AudioManager.RINGER_MODE_NORMAL -> "the phone is on silent or vibrate"
        else -> null
    }
}