package exocortex.app.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import exocortex.app.MainActivity
import exocortex.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Keeps the app (and so the watch link) running in the background, with its status in a notification. */
class WatchService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Watch.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Watch connection", NotificationManager.IMPORTANCE_MIN)
            .apply { setShowBadge(false) })
        startForeground(ID, note(Watch.status.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        scope.launch {
            Watch.status.map { describe(it) }.distinctUntilChanged().collect { nm.notify(ID, note(Watch.status.value)) }
        }
        Watch.restart()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun describe(s: Watch.Status): String {
        val link = when (s.link) {
            Watch.Conn.READY -> if (s.syncing) "Syncing…" else "Connected"
            Watch.Conn.CONNECTING -> "Connecting…"
            Watch.Conn.WAITING -> "Waiting for the watch"
            Watch.Conn.NO_KEY -> "Watch: not paired, open Exocortex"
            Watch.Conn.NO_PERMISSION -> "Watch: needs Bluetooth permission, open Exocortex"
            Watch.Conn.OFF -> "Off"
        }
        val last = s.last?.let {
            " · " + (if (it.ok) "synced " else "sync failed ") + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it.at * 1000))
        } ?: ""
        val pending = if (s.pending > 0) " · ${s.pending} waiting for Exocortex" else ""
        return link + last + pending
    }

    private fun note(s: Watch.Status): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_stat)
        .setContentTitle(describe(s))
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    companion object {
        private const val CHANNEL = "link"
        private const val ID = 1
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, WatchService::class.java))
        }
    }
}

/** Starts the service after a reboot or an app update, once the app is set up. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Watch.init(ctx)
        if (Watch.authKey != null && Watch.hasPermission()) WatchService.start(ctx)
    }
}
