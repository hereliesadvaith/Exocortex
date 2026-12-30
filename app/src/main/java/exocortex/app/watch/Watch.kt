package exocortex.app.watch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.util.Log
import exocortex.app.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private const val TAG = "watch"
const val DEFAULT_ADDRESS = "3C:B0:ED:3F:F0:55"
private const val CONNECT_SYNC_GAP = 600L      // s: a reconnect within this long of a good sync doesn't sync
private const val HOURLY = 3600L
private const val SCHEMA = "watch"

/**
 * The app's one connection to the watch, kept up by WatchService. Syncs when the watch
 * connects, every hour while it stays connected, and on Sync now. Each sync: apply the
 * settings from Exocortex, send weather and location if they're on, fetch everything new
 * (recorded before it's decoded), save the batch, push it to Exocortex.
 */
object Watch {
    enum class Conn { OFF, NO_KEY, NO_PERMISSION, WAITING, CONNECTING, READY }

    data class Result(val ok: Boolean, val error: String?, val trigger: String, val at: Long,
                      val counts: Map<String, Int>, val pending: Int)

    data class Status(val link: Conn = Conn.OFF, val syncing: Boolean = false, val last: Result? = null,
                      val pending: Int = 0, val battery: Int? = null, val note: String? = null)

    private val _status = MutableStateFlow(Status())
    val status = _status.asStateFlow()

    /** watch.settings() from Exocortex, as last read. */
    private val _settings = MutableStateFlow<JSONObject?>(null)
    val settings = _settings.asStateFlow()

    private lateinit var app: Context
    lateinit var store: Store
        private set
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val syncLock = Mutex()
    private var loop: Job? = null
    private var hourlyJob: Job? = null
    private var queueJob: Job? = null
    @Volatile private var link: Link? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        store = Store(app)
        _status.update { it.copy(pending = store.pendingCount(), battery = store["battery"]?.toIntOrNull()) }
        store["settings"]?.let { _settings.value = runCatching { JSONObject(it) }.getOrNull() }
    }

    val address get() = store["address"] ?: DEFAULT_ADDRESS
    val authKey get() = store["authkey"]?.let(::unhex)
    private val lastOkAt get() = store["last_ok_at"]?.toLongOrNull() ?: 0L
    val lastSyncAt get() = store["last_ok_at"]?.toLongOrNull()

    fun hasPermission() = app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun setAuthKey(hexKey: String) {
        require(Regex("[0-9a-fA-F]{32}").matches(hexKey)) { "a pairing key is 32 hex digits" }
        store["authkey"] = hexKey.lowercase()
        restart()
    }

    // ---- settings

    /** Reads the settings from Exocortex (and keeps a copy for when it isn't running). */
    suspend fun loadSettings(): JSONObject = withContext(Dispatchers.IO) {
        Api.obj(SCHEMA, "settings").also { _settings.value = it; store["settings"] = it.toString() }
    }

    /** Saves settings to Exocortex, then applies them to the watch right away if it's connected. */
    suspend fun saveSettings(patch: JSONObject): JSONObject {
        val s = withContext(Dispatchers.IO) { Api.obj(SCHEMA, "set_settings", JSONObject().put("patch", patch)) }
        _settings.value = s
        store["settings"] = s.toString()
        if (patch.keys().asSequence().any { it.startsWith("weather_") }) store["weather_sent_at"] = null
        scope.launch { runCatching { apply(s) }.onFailure { Log.w(TAG, "settings not applied yet: ${it.message}") } }
        return s
    }

    /** Settings, weather and location to the watch, if connected. */
    private suspend fun apply(s: JSONObject) = syncLock.withLock {
        val l = link?.takeIf { _status.value.link == Conn.READY } ?: return@withLock
        withContext(Dispatchers.IO) { applyTo(l, s) }
    }

    private suspend fun applyTo(l: Link, s: JSONObject) {
        l.applySettings(s)
        if (s.optBoolean("weather_enabled") && !s.isNull("weather_lat") && !s.isNull("weather_lon")) {
            val sentAt = store["weather_sent_at"]?.toLongOrNull() ?: 0L
            if (Store.now() - sentAt >= HOURLY - 120) {
                runCatching { OpenMeteo.forecast(s.getDouble("weather_lat"), s.getDouble("weather_lon"), s.optString("weather_place")) }
                    .onSuccess { l.send(Cmd.WEATHER_SET_1, weatherPayload(it)); store["weather_sent_at"] = Store.now().toLong().toString() }
                    .onFailure { Log.w(TAG, "weather: ${it.message}") }
            }
        }
        if (s.optBoolean("gps_assist")) phoneLocation()?.let { (t, lat, lon) -> l.send(Cmd.GPS_COORDS, gpsPayload(t, lat, lon)) }
    }

    @SuppressLint("MissingPermission")
    private fun phoneLocation(): Triple<Long, Double, Double>? {
        if (app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
        val lm = app.getSystemService(LocationManager::class.java)
        return lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }?.let { Triple(it.time / 1000, it.latitude, it.longitude) }
    }

    // ---- phone features

    private val recentNotes = LinkedHashMap<String, Long>()

    /** A phone notification, forwarded if notifications are on and its app is chosen. */
    fun forward(pkg: String, title: String, text: String, whenS: Long) {
        val s = _settings.value ?: return
        if (!s.optBoolean("notify_enabled")) return
        val apps = s.optJSONArray("notify_apps") ?: return
        if ((0 until apps.length()).none { apps.getString(it) == pkg }) return
        val key = "$pkg|$title|$text"
        synchronized(recentNotes) {           // apps repost the same notification when it updates
            val now = Store.now().toLong()
            recentNotes.entries.removeIf { now - it.value > 60 }
            if (recentNotes.containsKey(key)) return
            recentNotes[key] = now
        }
        val l = link?.takeIf { _status.value.link == Conn.READY } ?: return
        scope.launch {
            runCatching { l.send(Cmd.APP_NOTIFICATION, notificationPayload(notificationIcon(pkg), whenS, title.ifBlank { text }, if (title.isBlank()) "" else text)) }
                .onFailure { Log.w(TAG, "notification not sent: ${it.message}") }
        }
    }

    private fun onWatchEvent(m: Msg) {
        if (m.cmd == Cmd.FIND_PHONE) {
            if (m.payload.firstOrNull()?.toInt() == 1) {
                if (_settings.value?.optBoolean("find_phone", true) != false) FindPhone.start(app)
            } else FindPhone.stop(app)
        }
    }

    // ---- the link

    /** Starts (or restarts) the connection loop. */
    @Synchronized
    fun restart() {
        loop?.cancel()
        link?.close()
        loop = scope.launch { connectLoop() }
        if (hourlyJob == null) hourlyJob = scope.launch { hourly() }
        if (queueJob == null) queueJob = scope.launch { notificationQueue() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectLoop() {
        while (scope.isActive) {
            val key = authKey
            if (key == null) { state(Conn.NO_KEY); return }
            if (!hasPermission()) { state(Conn.NO_PERMISSION); return }
            val adapter = app.getSystemService(BluetoothManager::class.java).adapter
            val l = Link(app, adapter.getRemoteDevice(address), store, key)
            l.onEvent = ::onWatchEvent
            link = l
            try {
                state(Conn.WAITING)
                l.open()                        // autoConnect: Android connects whenever the watch is in range
                l.awaitConnected()
                state(Conn.CONNECTING)
                delay(600)                      // the watch refuses GATT requests for a moment after connecting
                withTimeout(40_000) {
                    l.prepare()
                    l.login(key)
                }
                l.session = null                // login packets stay in their own session
                state(Conn.READY)
                Log.i(TAG, "watch connected and logged in")
                scope.launch {
                    delay(3_000)
                    if (Store.now() - lastOkAt >= CONNECT_SYNC_GAP) sync("connect")
                }
                Log.i(TAG, "link dropped: ${l.dropped.await()}")
            } catch (e: Exception) {
                if (e is CancellationException && !scope.isActive) throw e
                Log.w(TAG, "link failed: $e")
                _status.update { it.copy(note = e.message) }
            } finally {
                l.close()
                if (link === l) link = null
            }
            state(Conn.WAITING)
            delay(5_000)
        }
    }

    private suspend fun hourly() {
        while (true) {
            delay(300_000)
            if (_status.value.link == Conn.READY && Store.now() - lastOkAt >= HOURLY - 120) sync("hourly")
        }
    }

    /** Sends the notifications queued in Exocortex (watch.notify) when they're due, every
     *  30 s while the watch is connected, and marks each one delivered once it's sent. */
    private suspend fun notificationQueue() {
        while (true) {
            delay(30_000)
            val l = link?.takeIf { _status.value.link == Conn.READY } ?: continue
            runCatching {
                val due = withContext(Dispatchers.IO) { Api.call("watch", "due_notifications") } as? JSONArray ?: return@runCatching
                val sent = JSONArray()
                try {
                    for (i in 0 until due.length()) {
                        val n = due.getJSONObject(i)
                        l.send(Cmd.APP_NOTIFICATION, notificationPayload(255, n.getLong("send_at"), n.getString("title"), n.optString("body")))
                        sent.put(n.getInt("id"))
                        if (i < due.length() - 1) delay(1_500)      // one at a time, so each one buzzes
                    }
                } finally {         // what reached the watch is marked even if a later one failed
                    if (sent.length() > 0) withContext(NonCancellable + Dispatchers.IO) {
                        Api.call("watch", "delivered", JSONObject().put("ids", sent))
                        Log.i(TAG, "sent ${sent.length()} queued notification(s)")
                    }
                }
            }.onFailure { Log.w(TAG, "notification queue: ${it.message}") }
        }
    }

    private fun state(s: Conn) = _status.update { it.copy(link = s) }

    // ---- syncing

    /** One sync. Never throws: failures come back in the result (and the sync log). */
    suspend fun sync(trigger: String): Result = syncLock.withLock {
        _status.update { it.copy(syncing = true) }
        try { withContext(Dispatchers.IO) { doSync(trigger) } }
        finally { _status.update { it.copy(syncing = false) } }
    }

    private suspend fun doSync(trigger: String): Result {
        val started = Store.now().toLong()
        val s = runCatching { loadSettings() }.getOrNull() ?: _settings.value
        // Wait a little for the link if the watch is just connecting
        val ready = withTimeoutOrNull(30_000) { status.first { it.link == Conn.READY } } != null
        val l = link
        if (!ready || l == null) return finish(trigger, started, "watch not connected", JSONObject(), null)
        val sid = store.newSession(trigger, l.parser.key)
        l.session = sid
        l.clearMessages()
        var error: String? = null
        try {
            withTimeout(180_000) {
                l.setTime()
                if (s != null) applyTo(l, s)
                l.fetch()
            }
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName      // what arrived before the failure is still kept
            Log.w(TAG, "sync ($trigger) failed: $error")
        }
        val batch = buildBatch(l.messages.toList(), address)
        if (l.parser.problems.isNotEmpty()) batch.put("problems", JSONArray(l.parser.problems.toList()))
        l.session = null
        l.parser.key?.let { store.setSessionKey(sid, it) }
        return finish(trigger, started, error, batch, sid)
    }

    private fun finish(trigger: String, started: Long, error: String?, batch: JSONObject, sid: Long?): Result {
        val counts = countsOf(batch)
        batch.optJSONArray("problems")?.let { counts.put("skipped packets", it.length()) }
        batch.put("run", JSONObject().put("started_at", started).put("finished_at", Store.now().toLong())
            .put("trigger", trigger).put("ok", error == null).put("error", error ?: JSONObject.NULL).put("counts", counts))
        store.addBatch(trigger, batch.toString(), sid)
        if (error == null) store["last_ok_at"] = started.toString()
        val battery = batch.optJSONObject("device")?.takeIf { it.has("battery") }?.getInt("battery")
        if (battery != null) store["battery"] = battery.toString()
        val pending = pushPending()
        val c = counts.keys().asSequence().associateWith { counts.getInt(it) }
        val r = Result(error == null, error, trigger, started, c, pending)
        _status.update { it.copy(last = r, pending = pending, battery = battery ?: it.battery) }
        Log.i(TAG, "sync ($trigger): ok=${r.ok} $c, $pending waiting")
        return r
    }

    /** Sends every unsent batch to Exocortex, oldest first; returns how many still wait. */
    fun pushPending(): Int {
        for ((id, payload) in store.unsent()) {
            try {
                Api.call(SCHEMA, "ingest", JSONObject().put("batch", JSONObject(payload)))
                store.markPushed(id)
            } catch (e: Exception) {
                Log.w(TAG, "push failed: ${e.message}")
                break
            }
        }
        return store.pendingCount().also { n -> _status.update { it.copy(pending = n) } }
    }

    /** The last syncs, from Exocortex. */
    suspend fun recentSyncs(): JSONArray = withContext(Dispatchers.IO) {
        Api.obj(SCHEMA, "state").optJSONArray("runs") ?: JSONArray()
    }

    suspend fun findWatch() {
        val l = link?.takeIf { _status.value.link == Conn.READY } ?: throw IOException("watch not connected")
        l.send(Cmd.FIND_WATCH)
    }

    /** One-time pairing with the watch: replaces the pairing key (any other app paired with the watch stops working). */
    suspend fun pair() = syncLock.withLock {
        val l = link ?: throw IOException("watch not connected")
        val key = l.pair()
        store["authkey"] = hex(key)
        for (g in listOf("goals", "hr_monitoring", "spo2_monitoring", "stress_monitoring", "alerts")) store["sent.$g"] = null
        restart()
    }

    /** Decodes recorded sessions again and sends them to Exocortex (ingest ignores what it has). */
    /** Deletes the saved recordings (not the pairing key, not undelivered syncs). */
    suspend fun clearRecordings(): Int = withContext(Dispatchers.IO) {
        check(!status.value.syncing) { "A sync is running: try again when it's done" }
        store.clearRecordings()
    }

    suspend fun reparse(ids: List<Long> = store.sessionIds()): String = withContext(Dispatchers.IO) {
        val fallback = authKey
        val out = StringBuilder()
        for (id in ids) {
            val rec = store.recorded(id) ?: continue
            val p = Parser(rec.key, fallback)
            val msgs = rec.packets.flatMap { (u, raw, t) -> p.feed(u, raw, t) }.filter { it.cmd != null }
            val batch = buildBatch(msgs, address)
            if (p.problems.isNotEmpty()) batch.put("problems", JSONArray(p.problems))
            val counts = countsOf(batch)
            if (counts.length() > 0) {
                out.append("session $id (${rec.trigger}): $counts\n")
                store.addBatch("reparse", batch.toString())
            }
        }
        out.append("${pushPending()} waiting for Exocortex")
        out.toString()
    }
}
