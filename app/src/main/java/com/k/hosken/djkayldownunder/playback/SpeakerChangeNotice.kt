package com.k.hosken.djkayldownunder.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.k.hosken.djkayldownunder.MainActivity

private const val CHANNEL_ID = "speaker_changes"
private const val NOTIFICATION_ID = 4711

// The phone takes the sound away from one Bluetooth device and gives it to another within about
// a third of a second (8:10 pm, 9 Dec). Wider than that, it's two separate events.
private const val SWAP_WINDOW_MS = 3_000L

/** Extra on MainActivity's intent: open the phone's speaker list straight away. */
const val EXTRA_OPEN_SPEAKER_LIST = "open_speaker_list"

// A switch within this long of Kayl opening the speaker list is his own choice: no notice.
private const val OWN_CHOICE_MS = 60_000L

/** Opens the phone's own speaker list (Android 14+) and notes it was Kayl's doing. */
fun openSpeakerList(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
    SpeakerChangeNotice.speakerListOpenedAt = SystemClock.elapsedRealtime()
    android.media.MediaRouter2.getInstance(context).showSystemOutputSwitcher()
    return true
}

/**
 * Tells Kayl when the phone moves the music to a different Bluetooth device while it's playing
 * (9 Dec 2026). His Bose earbuds stayed connected inside their closed case and took the sound
 * from the T03 twice; the app kept playing into the case, so to him it had "stopped" and play did
 * nothing he could hear. An ordinary app can't move the sound back itself (Android only lets the
 * phone's own speaker list do that, tested on his S25), so this pops up a notification whose
 * button opens that list.
 */
class SpeakerChangeNotice(private val context: Context, private val log: (String) -> Unit) {

    companion object {
        @Volatile
        var speakerListOpenedAt = -OWN_CHOICE_MS
    }

    private val manager = context.getSystemService(NotificationManager::class.java)
    private var lostName: String? = null
    private var lostAt = 0L
    /** The Bluetooth device the music was taken from, while the notice is showing. */
    private var showingFor: String? = null

    fun onBluetoothOutputRemoved(name: String) {
        lostName = name
        lostAt = SystemClock.elapsedRealtime()
    }

    fun onBluetoothOutputAdded(name: String, playing: Boolean) {
        if (showingFor != null && name == showingFor) {
            // Back on the speaker it was taken from.
            manager.cancel(NOTIFICATION_ID)
            showingFor = null
            log("Speaker notice cleared: back on $name")
            return
        }
        val from = lostName
        val swapped = from != null && from != name &&
            SystemClock.elapsedRealtime() - lostAt < SWAP_WINDOW_MS
        lostName = null
        if (!swapped || !playing) return
        if (SystemClock.elapsedRealtime() - speakerListOpenedAt < OWN_CHOICE_MS) {
            log("Speaker changed from $from to $name by Kayl (speaker list) - no notice")
            return
        }
        log("Speaker notice: the phone moved the music from $from to $name")
        show(from!!, name)
    }

    private fun show(from: String, to: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Speaker changes", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "When the phone sends the music to a different Bluetooth speaker"
                }
            )
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_OPEN_SPEAKER_LIST, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("Music moved to $to")
            .setContentText("It was playing on $from. Tap to change speaker.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(0, "Change speaker", open)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { log("Speaker notice couldn't show: ${it.message}") }
        showingFor = from
    }
}
