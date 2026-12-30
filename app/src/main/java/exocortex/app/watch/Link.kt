package exocortex.app.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Collections
import java.util.TimeZone
import java.util.UUID

private const val TAG = "watch.link"
private val PHONE_NAME = "Exocortex phone".toByteArray()

/**
 * One GATT connection to the watch, and the watch protocol over it. Android's GATT API is
 * callback-based and allows one request at a time: every request goes through op(), which
 * waits for its callback. Every notification is written to the Store first (the current
 * recording session), then decoded.
 */
@SuppressLint("MissingPermission")   // the controller only creates a Link once BLUETOOTH_CONNECT is granted
class Link(private val ctx: Context, private val device: BluetoothDevice, private val store: Store,
           authKey: ByteArray) : BluetoothGattCallback() {

    private var gatt: BluetoothGatt? = null
    private val ops = Mutex()
    @Volatile private var pending: CompletableDeferred<Int>? = null
    private val connected = CompletableDeferred<Unit>()
    val dropped = CompletableDeferred<String>()
    private val chars = HashMap<String, BluetoothGattCharacteristic>()
    @Volatile var mtu = 23
        private set

    val parser = Parser(key = authKey, fallback = authKey).apply { onProblem = { Log.w(TAG, "skipped a packet: $it") } }
    private val q = Channel<Msg>(Channel.UNLIMITED)
    private val shell = Channel<String>(Channel.UNLIMITED)
    /** Every decoded message since the last clearMessages() (the current sync). */
    val messages: MutableList<Msg> = Collections.synchronizedList(mutableListOf())

    /** The recording session notifications go to; a new "idle" one starts when null. */
    @Volatile var session: Long? = null
    /** Off while pairing: the key exchange is never recorded. */
    @Volatile var recording = true
    /** Messages the watch sends on its own (find my phone, ...), handled as they arrive. */
    @Volatile var onEvent: ((Msg) -> Unit)? = null

    // ---- GATT plumbing

    fun open() {
        gatt = device.connectGatt(ctx, true, this, BluetoothDevice.TRANSPORT_LE)
    }

    suspend fun awaitConnected() = connected.await()

    fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        if (!dropped.isCompleted) dropped.complete("closed")
        pending?.completeExceptionally(IOException("link closed"))
    }

    private suspend fun op(what: String, start: (BluetoothGatt) -> Boolean): Int = ops.withLock {
        val g = gatt ?: throw IOException("watch not connected")
        val d = CompletableDeferred<Int>()
        pending = d
        try {
            if (!start(g)) throw IOException("$what: Android refused the request")
            val status = withTimeout(10_000) { d.await() }
            if (status != BluetoothGatt.GATT_SUCCESS) throw IOException("$what failed (GATT status $status)")
            status
        } finally {
            pending = null
        }
    }

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        Log.i(TAG, "connection state $newState (status $status)")
        if (newState == BluetoothProfile.STATE_CONNECTED) connected.complete(Unit)
        else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            pending?.completeExceptionally(IOException("watch disconnected"))
            if (!dropped.isCompleted) dropped.complete("disconnected (status $status)")
        }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { pending?.complete(status) }
    override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
        pending?.complete(status)
    }
    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { pending?.complete(status) }
    override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { pending?.complete(status) }

    override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
        val t = Store.now()
        val uuid = c.uuid.toString()
        if (recording) {
            // Saved first, decoded after: a decoding mistake can be fixed and the session decoded again
            val sid = session ?: store.newSession("idle", parser.key).also { session = it }
            store.packet(sid, uuid, value, t)
        }
        for (m in parser.feed(uuid, value, t)) {
            when {
                m.shell != null -> shell.trySend(m.shell)
                m.cmd == null -> Log.d(TAG, "undecoded command ${m.code}: ${hex(m.payload)}")
                else -> {
                    if (m.cmd == Cmd.FIND_PHONE) onEvent?.invoke(m)
                    messages += m; q.trySend(m)
                }
            }
        }
    }

    /** Services, MTU and notifications, once connected. */
    suspend fun prepare() {
        op("service discovery") { it.discoverServices() }
        runCatching { op("MTU") { it.requestMtu(517) } }
        for (s in gatt!!.services) for (c in s.characteristics) chars[c.uuid.toString().lowercase()] = c
        for (u in Uuids.NOTIFY) {
            val c = chars[u] ?: continue
            gatt!!.setCharacteristicNotification(c, true)
            val d = c.getDescriptor(UUID.fromString(Uuids.CCCD)) ?: continue
            op("notifications on $u") {
                it.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
            }
        }
        if (chars[Uuids.CMD_WRITE] == null) throw IOException("this doesn't look like the watch (no command characteristic)")
    }

    private suspend fun write(uuid: String, data: ByteArray) {
        val c = chars[uuid] ?: throw IOException("characteristic $uuid missing")
        op("write") { it.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS }
    }

    // ---- protocol

    suspend fun send(cmd: Cmd, payload: ByteArray = ByteArray(0)) {
        for (p in packets(cmd, payload, parser.key, mtu)) write(Uuids.CMD_WRITE, p)
    }

    suspend fun expect(vararg cmds: Cmd, timeoutMs: Long = 15_000): Msg {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val m = withTimeout(maxOf(100, deadline - System.currentTimeMillis())) { q.receive() }
            if (m.cmd == Cmd.AUTH_FAILED) throw IOException("watch: auth failed (${hex(m.payload)})")
            if (cmds.isEmpty() || m.cmd in cmds) return m
        }
    }

    /** Drops what arrived between syncs and starts collecting for a new one. */
    fun clearMessages() {
        while (q.tryReceive().isSuccess) Unit
        messages.clear()
        parser.problems.clear()
    }

    /** One-time pairing: negotiates a new pairing key (unbinds whatever app the watch had). */
    suspend fun pair(): ByteArray {
        recording = false
        try {
            write(Uuids.SHELL_WRITE, "AT GETSECRET".toByteArray())
            val resp = withTimeout(10_000) { shell.receive() }
            if (!(resp.startsWith("GETSECRET:") && resp.endsWith(",OK"))) throw IOException("GETSECRET failed: $resp")
            val secret = unhex(resp.substring(10, 42))
            val r1 = ByteArray(16).also { SecureRandom().nextBytes(it) }
            send(Cmd.AUTH_PAIR_REQUEST, r1 + sha256(r1, secret))
            val p = expect(Cmd.AUTH_PAIR_REPLY).payload
            val r2 = p.copyOfRange(0, 16)
            if (!sha256(r2, secret).contentEquals(p.copyOfRange(16, 48))) throw IOException("watch signature mismatch")
            return sha256(r1, r2, secret).copyOf(16).also { parser.key = it; parser.fallback = it }
        } finally {
            recording = true
        }
    }

    suspend fun login(authKey: ByteArray) {
        parser.key = authKey
        parser.fallback = authKey
        send(Cmd.AUTH_PHONE_NAME, A5 + PHONE_NAME)
        expect(Cmd.AUTH_WATCH_MAC)
        send(Cmd.AUTH_NONCE_REQUEST, A5)
        val nonce = expect(Cmd.AUTH_NONCE_REPLY).payload
        val key = sha256(nonce, authKey).copyOf(16)
        parser.key = key
        session?.let { store.setSessionKey(it, key) }
        send(Cmd.AUTHENTICATED_CONFIRM_REQUEST, A5)
        expect(Cmd.AUTHENTICATED_CONFIRM_REPLY)
    }

    suspend fun setTime() {
        val now = System.currentTimeMillis()
        val off = TimeZone.getDefault().getOffset(now)
        send(Cmd.TIME, ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt((now / 1000).toInt()).putInt(off).array())
    }

    /** Sends a setting unless the same bytes were sent last time (store kv "sent.<group>"). */
    suspend fun sendIfChanged(group: String, cmd: Cmd, payload: ByteArray): Boolean {
        val sig = hex(payload)
        if (store["sent.$group"] == sig) return false
        send(cmd, payload)
        store["sent.$group"] = sig
        Log.i(TAG, "sent $group to the watch: $sig")
        return true
    }

    /** The watch settings from Exocortex (watch.settings()); null ones are left as the watch has them. */
    suspend fun applySettings(s: org.json.JSONObject) {
        sendIfChanged("goals", Cmd.GOALS_SET, goalsPayload(s.getInt("step_goal"), s.getInt("distance_goal_m"), s.getInt("calorie_goal")))
        for ((key, which) in listOf("hr_monitoring" to 1, "spo2_monitoring" to 2, "stress_monitoring" to 4)) {
            if (!s.isNull(key)) sendIfChanged(key, Cmd.HEART_MONITORING_ENABLED_SET, monitoringPayload(which, s.getBoolean(key)))
        }
        val alerts = listOf("hr_alert_low", "hr_alert_high", "hr_alert_active_high", "spo2_alert_low")
        if (alerts.any { !s.isNull(it) }) {
            val v = alerts.map { if (s.isNull(it)) 0 else s.getInt(it) }
            sendIfChanged("alerts", Cmd.HEART_MONITORING_ALERTS, alertsPayload(v[0], v[1], v[2], v[3]))
        }
    }

    /** Asks for everything the watch hasn't handed over yet; the data lands in [messages]. */
    suspend fun fetch() {
        send(Cmd.FIRMWARE_VERSION_GET)
        send(Cmd.ACTIVITY_FETCH_1, A5)
        while (true) {
            val m = try {
                expect(timeoutMs = 30_000)
            } catch (e: TimeoutCancellationException) {
                Log.i(TAG, "no more data from the watch (timed out)"); break
            }
            if (m.cmd == Cmd.ACTIVITY_FETCH_ACK_1 && m.payload.isNotEmpty()) {
                when (m.payload[0].toInt()) {
                    1 -> send(Cmd.ACTIVITY_FETCH_2, A5)
                    2 -> break
                }
            }
        }
    }
}
