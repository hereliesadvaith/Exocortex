package exocortex.app.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.VibratorManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import exocortex.app.R

/** "Find my phone" from the watch: rings at alarm volume (even on silent) until stopped, at most a minute. */
object FindPhone {
    private const val CHANNEL = "find"
    private const val ID = 2
    private var player: MediaPlayer? = null
    private val main = Handler(Looper.getMainLooper())
    private val timeout: Runnable = Runnable { appCtx?.let { stop(it) } }
    private var appCtx: Context? = null

    fun start(ctx: Context) { main.post { startNow(ctx) } }

    private fun startNow(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        if (player != null) return
        player = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                isLooping = true
                prepare(); start()
            }
        }.getOrNull()
        app.getSystemService(VibratorManager::class.java).defaultVibrator
            .vibrate(VibrationEffect.createWaveform(longArrayOf(0, 600, 400), 0))
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Find my phone", NotificationManager.IMPORTANCE_HIGH)
            .apply { setSound(null, null) })
        val stop = PendingIntent.getBroadcast(app, 0, Intent(app, StopFindPhone::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(ID, Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Your watch is looking for this phone").setContentText("Tap to stop")
            .setContentIntent(stop).setDeleteIntent(stop).setCategory(Notification.CATEGORY_ALARM)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build())
        main.postDelayed(timeout, 60_000)
    }

    fun stop(ctx: Context) { main.post { stopNow(ctx) } }

    private fun stopNow(ctx: Context) {
        main.removeCallbacks(timeout)
        player?.runCatching { stop(); release() }
        player = null
        val app = ctx.applicationContext
        app.getSystemService(VibratorManager::class.java).defaultVibrator.cancel()
        app.getSystemService(NotificationManager::class.java).cancel(ID)
    }
}

class StopFindPhone : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = FindPhone.stop(ctx)
}

/**
 * Forwards notifications to the watch, from the apps chosen in the Watch settings. Android
 * runs this once you allow the app notification access (Settings → Notifications).
 */
class Notifier : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0 || sbn.packageName == packageName) return
        val x = n.extras
        val title = (x.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: x.getCharSequence(Notification.EXTRA_TITLE))?.toString()
        val text = (x.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: x.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        if (title.isNullOrBlank() && text.isNullOrBlank()) return
        Watch.init(this)
        Watch.forward(sbn.packageName, title.orEmpty(), text.orEmpty(), sbn.postTime / 1000)
    }
}
