package exocortex.app.watch

// The CMF Watch Pro 2 protocol, ported from laptop/cmfwatch.py (itself following
// Gadgetbridge's cmfwatchpro driver). Plain Kotlin, no Android classes, so the unit
// tests run it on the laptop against the Python client's output.
//
// A packet: F5 | len (2) | cmd1 (2) | count (2) | index (2) | cmd2 (2) | payload, big-endian
// header. Payloads are AES-128-CBC with a fixed IV, a CRC32 (little-endian) appended
// before encryption; long messages come in `count` chunks.

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object Uuids {
    const val CMD_READ = "0000fff1-0000-1000-8000-00805f9b34fb"
    const val CMD_WRITE = "0000fff2-0000-1000-8000-00805f9b34fb"
    const val DATA_READ = "02f00000-0000-0000-0000-00000000ffe2"
    const val SHELL_READ = "77d4ff02-2fe2-2334-0d35-9ccd078f529c"
    const val SHELL_WRITE = "77d4ff01-2fe2-2334-0d35-9ccd078f529c"
    const val CCCD = "00002902-0000-1000-8000-00805f9b34fb"
    val NOTIFY = listOf(CMD_READ, DATA_READ, SHELL_READ)
}

enum class Cmd(val c1: Int, val c2: Int) {
    ACTIVITY_DATA(0x0056, 0x0001), ACTIVITY_FETCH_1(0xFFFF, 0x8005), ACTIVITY_FETCH_2(0xFFFF, 0x9057),
    ACTIVITY_FETCH_ACK_1(0xFFFF, 0x0005), ACTIVITY_FETCH_ACK_2(0xFFFF, 0xA057),
    AUTH_NONCE_REPLY(0xFFFF, 0x004C), AUTH_NONCE_REQUEST(0xFFFF, 0x804B),
    AUTH_PAIR_REPLY(0xFFFF, 0x0048), AUTH_PAIR_REQUEST(0xFFFF, 0x8047),
    AUTH_PHONE_NAME(0xFFFF, 0x8049), AUTH_WATCH_MAC(0xFFFF, 0x0049), AUTH_FAILED(0xFFFF, 0xA061),
    AUTHENTICATED_CONFIRM_REPLY(0xFFFF, 0x0004), AUTHENTICATED_CONFIRM_REQUEST(0xFFFF, 0x804D),
    BATTERY(0x005C, 0x0001), FIND_WATCH(0x005D, 0x0001), FIND_PHONE(0x005B, 0x0001),
    FIRMWARE_VERSION_GET(0xFFFF, 0x8006), FIRMWARE_VERSION_RET(0xFFFF, 0x0006),
    HEART_RATE_RESTING(0x00DA, 0x0001), HEART_RATE_MANUAL_AUTO(0x0053, 0x0001), HEART_RATE_WORKOUT(0x00E0, 0x0001),
    SLEEP_DATA(0x0058, 0x0001), SPO2(0x0055, 0x0001), STRESS(0x009D, 0x0001), TIME(0xFFFF, 0x8004),
    GOALS_SET(0x005E, 0x0001),
    HEART_MONITORING_ENABLED_SET(0x009B, 0x0001), HEART_MONITORING_ALERTS(0xFFFF, 0x9059),
    APP_NOTIFICATION(0x0065, 0x0001), WEATHER_SET_1(0xFFFF, 0x906B), GPS_COORDS(0xFFFF, 0x906A),
    WORKOUT_SUMMARY(0x0057, 0x0001), WORKOUT_SUMMARY_V3(0x0160, 0x0001), WORKOUT_GPS(0xFFFF, 0xA05A);

    /** Sent and received unencrypted (the pairing exchange). */
    val plaintext get() = this == AUTH_PAIR_REQUEST || this == AUTH_PAIR_REPLY

    companion object {
        private val byCode = entries.associateBy { (it.c1 shl 16) or it.c2 }
        fun of(c1: Int, c2: Int) = byCode[(c1 shl 16) or c2]
    }
}

/** One decoded message. cmd is null for commands nobody has decoded; shell carries shell text. */
class Msg(val cmd: Cmd?, val payload: ByteArray, val code: String, val shell: String? = null)

val A5 = byteArrayOf(0xA5.toByte())
private val IV = byteArrayOf(0x50, 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x60, 0x61, 0x62, 0x63, 0x64, 0x65, 0x66, 0x5A)

fun aes(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray =
    Cipher.getInstance("AES/CBC/PKCS5Padding").run {   // PKCS5 in Java is PKCS7 for 16-byte blocks
        init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(IV))
        doFinal(data)
    }

fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
    parts.forEach { update(it) }; digest()
}

fun crc32(b: ByteArray): Long = CRC32().run { update(b); value }
fun le32(v: Long): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
private fun u16be(b: ByteArray, o: Int) = (u8(b, o) shl 8) or u8(b, o + 1)
private fun u16(b: ByteArray, o: Int) = u8(b, o) or (u8(b, o + 1) shl 8)
private fun i32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)
private fun u32(b: ByteArray, o: Int) = i32(b, o).toLong() and 0xFFFFFFFFL
private fun ByteArray.pieces(n: Int) = (indices step n).map { copyOfRange(it, minOf(it + n, size)) }

/** The packets that carry one command, sized for the link's ATT MTU. */
fun packets(cmd: Cmd, payload: ByteArray, key: ByteArray?, mtu: Int): List<ByteArray> {
    val m = maxOf(mtu, 23)
    val chunks = if (cmd.plaintext) {
        val size = (m - 3) - 11 - 4 - 2
        payload.pieces(size).ifEmpty { listOf(ByteArray(0)) }.map { it + le32(crc32(it)) }
    } else {
        val size = (((m - 3) - 11) / 16) * 16 - 5
        requireNotNull(key) { "no session key" }
        payload.pieces(size).map { aes(key, it + le32(crc32(it)), true) }.ifEmpty { listOf(ByteArray(0)) }
    }
    return chunks.mapIndexed { i, ch ->
        ByteBuffer.allocate(11 + ch.size).order(ByteOrder.BIG_ENDIAN).put(0xF5.toByte())
            .putShort(ch.size.toShort()).putShort(cmd.c1.toShort()).putShort(chunks.size.toShort())
            .putShort((i + 1).toShort()).putShort(cmd.c2.toShort()).put(ch).array()
    }
}

/**
 * Turns the watch's BLE notifications into messages: reassembles packets, decrypts them
 * and joins multi-chunk messages. Used live and to decode recorded sessions again, so
 * both always agree. dropRepeats: BlueZ (the laptop) delivers every notification twice;
 * recordings made there need it, Android's don't.
 */
class Parser(
    @Volatile var key: ByteArray? = null,          // the session key (the pairing key while logging in)
    @Volatile var fallback: ByteArray? = null,     // the pairing key: the watch uses it before and during login
    private val dropRepeats: Boolean = false,
) {
    private val bufs = HashMap<String, ByteArray>()
    private val chunks = HashMap<String, ByteArrayOutputStream>()
    private val lastRaw = HashMap<String, Pair<ByteArray, Double>>()
    val problems = mutableListOf<String>()
    var onProblem: ((String) -> Unit)? = null

    private fun problem(msg: String) {
        problems += msg
        onProblem?.invoke(msg)
    }

    @Synchronized
    fun feed(uuid: String, raw: ByteArray, t: Double): List<Msg> {
        val u = uuid.lowercase()
        if (dropRepeats) {
            val last = lastRaw[u]
            if (last != null && last.first.contentEquals(raw) && t - last.second < 0.3) return emptyList()
            lastRaw[u] = raw to t
        }
        if (u == Uuids.SHELL_READ) return listOf(Msg(null, raw, "shell", String(raw, Charsets.UTF_8).trim()))
        val buf = (bufs[u] ?: ByteArray(0)) + raw
        if (buf.isEmpty() || u8(buf, 0) != 0xF5) {
            bufs[u] = ByteArray(0); return emptyList()
        }
        if (buf.size < 11 || u16be(buf, 1) > buf.size - 11) {
            bufs[u] = buf; return emptyList()
        }
        val plen = u16be(buf, 1)
        bufs[u] = ByteArray(0)
        val c1 = u16be(buf, 3); val count = u16be(buf, 5); val idx = u16be(buf, 7); val c2 = u16be(buf, 9)
        val cmd = Cmd.of(c1, c2)
        val code = "%04x/%04x".format(c1, c2)
        var payload = ByteArray(0)
        if (plen > 0) {
            if (cmd?.plaintext != true) {
                // Try the session key, then the pairing key (ffff/a062, sent as soon as the watch
                // connects, uses that). A packet neither opens is skipped, never fatal: its raw
                // bytes stay in the recording.
                val body = buf.copyOfRange(11, 11 + plen)
                var ok: ByteArray? = null
                for (k in listOfNotNull(key, fallback).distinctBy { hex(it) }) {
                    val dec = try { aes(k, body, false) } catch (e: Exception) { continue }
                    if (dec.size >= 4 && crc32(dec.copyOf(dec.size - 4)) == u32(dec, dec.size - 4)) {
                        ok = dec.copyOf(dec.size - 4); break
                    }
                }
                if (ok == null) {
                    problem("${cmd?.name ?: code}: couldn't decrypt $plen bytes: ${hex(buf.copyOf(minOf(64, buf.size)))}")
                    return emptyList()
                }
                payload = ok
            } else {
                payload = buf.copyOfRange(11, buf.size)
            }
        }
        if (count > 1) {
            val acc = chunks.getOrPut(code) { ByteArrayOutputStream() }
            if (idx == 1) acc.reset()
            acc.write(payload)
            if (idx != count) return emptyList()
            payload = acc.toByteArray()
            chunks.remove(code)
        }
        return listOf(Msg(cmd, payload, code))
    }
}

/** One workout summary (layout from Gadgetbridge's CmfWorkoutSummaryParser, v1). */
fun parseWorkout(p: ByteArray): JSONObject {
    val w = JSONObject()
        .put("start", u32(p, 0)).put("end", u32(p, 26)).put("sport", u8(p, 6)).put("duration_s", u16(p, 4))
        .put("hr_avg", u8(p, 7)).put("calories", u16(p, 8)).put("steps", u32(p, 10)).put("distance_m", u32(p, 14))
        .put("pace_s_km", u16(p, 18)).put("has_gps", u8(p, 30) == 1).put("raw", hex(p))
    if (p.size >= 54) {
        val tenth = { v: Int -> BigDecimal(v).movePointLeft(2).setScale(1, RoundingMode.HALF_EVEN).toDouble() }
        w.put("training_load", u16(p, 32)).put("aerobic", tenth(u16(p, 34))).put("anaerobic", tenth(u16(p, 36)))
            .put("recovery_min", u16(p, 38)).put("zones_min", JSONArray((0 until 5).map { u16(p, 40 + it * 2) }))
            .put("score", Math.rint(u32(p, 50) / 1000.0).toLong())
    }
    return w
}

/** Decoded messages -> a watch.ingest batch. Sleep, SpO2 and stress aren't kept (they stay in the recording). */
fun buildBatch(messages: List<Msg>, address: String): JSONObject {
    val device = JSONObject().put("address", address)
    val activity = mutableListOf<JSONArray>(); val hr = mutableListOf<JSONArray>(); val resting = mutableListOf<JSONArray>()
    val workouts = mutableListOf<JSONObject>(); val gps = mutableListOf<JSONArray>()
    for (m in messages) {
        val p = m.payload
        when (m.cmd) {
            Cmd.BATTERY -> if (p.isNotEmpty()) device.put("battery", u8(p, 0)).put("charging", p.size > 1 && u8(p, 1) == 1)
            Cmd.FIRMWARE_VERSION_RET -> device.put("firmware", p.joinToString(".") { (it.toInt() and 0xFF).toString() })
            // 32 bytes: time, steps, distance (m), calories (kcal, 2 bytes: the next byte is something else)
            Cmd.ACTIVITY_DATA -> for (i in 0 until p.size - p.size % 32 step 32)
                activity += JSONArray(listOf(u32(p, i), u32(p, i + 4), u32(p, i + 8), u16(p, i + 12)))
            Cmd.HEART_RATE_MANUAL_AUTO, Cmd.HEART_RATE_WORKOUT -> {
                val src = if (m.cmd == Cmd.HEART_RATE_WORKOUT) "workout" else "auto"
                for (i in 0 until p.size - p.size % 8 step 8) hr += JSONArray(listOf(u32(p, i), i32(p, i + 4), src))
            }
            Cmd.HEART_RATE_RESTING -> for (i in 0 until p.size - p.size % 5 step 5)
                resting += JSONArray(listOf(u32(p, i), u8(p, i + 4)))
            Cmd.WORKOUT_SUMMARY -> {   // 54 bytes a workout on the Watch Pro 2 (32 on the first Watch Pro)
                val size = if (p.size % 54 == 0) 54 else if (p.size % 32 == 0) 32 else 0
                if (size > 0) for (i in 0 until p.size step size) workouts += parseWorkout(p.copyOfRange(i, i + size))
            }
            Cmd.WORKOUT_GPS -> for (i in 0 until p.size - p.size % 12 step 12)
                gps += JSONArray(listOf(u32(p, i), i32(p, i + 8) / 1e7, i32(p, i + 4) / 1e7))
            else -> Unit
        }
    }
    // The watch repeats some readings: keep one per timestamp (the last one, in first-seen order)
    fun byTs(rows: List<JSONArray>) = JSONArray(LinkedHashMap<Long, JSONArray>().apply { rows.forEach { put(it.getLong(0), it) } }.values)
    return JSONObject().put("device", device).put("activity", byTs(activity)).put("heart_rate", byTs(hr))
        .put("resting_hr", byTs(resting)).put("gps", byTs(gps))
        .put("workouts", JSONArray(LinkedHashMap<Long, JSONObject>().apply { workouts.forEach { put(it.getLong("start"), it) } }.values))
}

/** {kind: rows} for the non-empty lists of a batch. */
fun countsOf(batch: JSONObject): JSONObject {
    val c = JSONObject()
    for (k in batch.keys()) {
        val v = batch.opt(k)
        if (k != "problems" && v is JSONArray && v.length() > 0) c.put(k, v.length())
    }
    return c
}


// ---- what the app sends to the watch (layouts from Gadgetbridge's CmfPreferences / CmfWatchProSupport)

private fun be(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)

fun goalsPayload(steps: Int, distanceM: Int, calories: Int): ByteArray =
    be(10).putShort(0).putShort(steps.toShort()).putShort(0).putShort(distanceM.toShort()).putShort(calories.toShort()).array()

/** HEART_MONITORING_ENABLED_SET: which = 1 continuous heart rate, 2 all-day SpO2, 4 stress. */
fun monitoringPayload(which: Int, on: Boolean) = byteArrayOf(which.toByte(), if (on) 1 else 0)

/** HEART_MONITORING_ALERTS; a threshold of 0 is off. */
fun alertsPayload(hrLow: Int, hrHigh: Int, hrActiveHigh: Int, spo2Low: Int): ByteArray =
    if (hrLow == 0 && hrHigh == 0 && hrActiveHigh == 0 && spo2Low == 0) byteArrayOf(0)
    else byteArrayOf(1, hrLow.toByte(), (if (hrHigh != 0) hrHigh else 255).toByte(),
        (if (hrActiveHigh != 0) hrActiveHigh else 255).toByte(), spo2Low.toByte(), 0, 0, 0, 0)

/** UTF-8 of s, cut to at most max bytes without splitting a character. */
fun utf8(s: String, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val b = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
        if (out.size() + b.size > max) break
        out.write(b)
        i += Character.charCount(cp)
    }
    return out.toByteArray()
}

/** APP_NOTIFICATION: icon, 0, time (s), title length, title (20 bytes max), body (128 bytes max). */
fun notificationPayload(icon: Int, whenS: Long, title: String, body: String): ByteArray {
    val t = utf8(title, 20); val b = utf8(body, 128)
    return be(7 + t.size + b.size).put(icon.toByte()).put(0).putInt(whenS.toInt()).put(t.size.toByte()).put(t).put(b).array()
}

/** The watch's notification icons, by Android package. 255: a generic icon. */
fun notificationIcon(pkg: String): Int = when (pkg) {
    "com.whatsapp" -> 8; "com.snapchat.android" -> 9; "com.whatsapp.w4b" -> 10; "com.truecaller" -> 11
    "org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram" -> 12
    "com.facebook.orca" -> 13; "com.imo.android.imoim" -> 14; "com.callapp.contacts" -> 15
    "com.facebook.katana" -> 17; "com.instagram.android" -> 18; "com.zhiliaoapp.musically" -> 19
    "jp.naver.line.android" -> 20; "com.discord" -> 21; "com.google.android.apps.googlevoice" -> 22
    "com.google.android.gm" -> 27; "com.microsoft.office.outlook" -> 29
    "com.google.android.apps.messaging", "com.android.mms", "com.nothing.messaging" -> 0
    else -> 255
}

/** GPS_COORDS: the phone's position, so the watch's GPS finds a fix sooner. */
fun gpsPayload(whenS: Long, lat: Double, lon: Double): ByteArray =
    be(16).putInt(whenS.toInt()).putInt((lat * 1e7).toInt()).putInt((lon * 1e7).toInt()).array()

/** The watch's weather icons, from Open-Meteo's WMO weather codes. */
fun weatherIcon(wmo: Int): Int = when (wmo) {
    0 -> 1                                  // clear
    1, 2 -> 26                              // sun with cloud
    3 -> 3                                  // overcast
    45, 48 -> 6                             // fog
    51, 53, 55, 56, 57, 61, 63, 65, 80, 81, 82 -> 4   // drizzle, rain, showers
    66, 67 -> 14                            // freezing rain: sleet
    71, 73, 75, 77, 85, 86 -> 11            // snow
    95, 96, 99 -> 9                         // thunderstorm
    else -> 2                               // cloudy
}

private fun nightIcon(icon: Int) = when (icon) { 1 -> 23; 26 -> 24; 25 -> 22; else -> icon }

class Forecast(
    val place: String,
    val now: Long,
    /** today first, then the next days: WMO code, max and min (°C), humidity (%), UV index, wind (km/h), sunrise, sunset */
    val days: List<Day>,
    val currentTemp: Int, val currentCode: Int, val currentHumidity: Int,
    /** hourly: time, °C, WMO code */
    val hours: List<Triple<Long, Int, Int>>,
) {
    class Day(val code: Int, val max: Int, val min: Int, val humidity: Int, val uv: Int, val wind: Int, val sunrise: Long, val sunset: Long)
}

/**
 * WEATHER_SET_1, 199 bytes: today and 6 days of 9 bytes each, 24 hours of 2 bytes, the place
 * (32 bytes), then sunrise/sunset for 7 days (little-endian). Temperatures are °C + 100.
 */
fun weatherPayload(f: Forecast): ByteArray {
    val buf = be(7 * 9 + 24 * 2 + 32 + 7 * 8)
    fun t(c: Int) = (c + 100).coerceIn(0, 255).toByte()
    fun isDay(ts: Long) = f.days.any { ts >= it.sunrise && ts < it.sunset }
    val today = f.days.first()
    var icon = weatherIcon(f.currentCode)
    if (!isDay(f.now)) icon = nightIcon(icon)
    buf.put(icon.toByte()).put(t(f.currentTemp)).put(t(today.max)).put(t(today.min)).put(f.currentHumidity.toByte())
        .putShort(0).put(today.uv.toByte()).put(today.wind.toByte())
    for (i in 1..6) {
        val d = f.days.getOrNull(i)
        if (d != null) buf.put(weatherIcon(d.code).toByte()).put(t(d.max)).put(t(d.max)).put(t(d.min)).put(d.humidity.toByte())
            .putShort(0).put(d.uv.toByte()).put(d.wind.toByte())
        else buf.put(0).put(1).put(1).put(1).put(0).putShort(0).put(0).put(0)
    }
    val nextHour = (f.now + 3599) / 3600 * 3600
    var written = 0
    for ((ts, temp, code) in f.hours) {
        if (ts < nextHour || written == 24) continue
        var hi = weatherIcon(code)
        if (!isDay(ts)) hi = nightIcon(hi)
        buf.put(t(temp)).put(hi.toByte())
        written++
    }
    while (written++ < 24) buf.put(1).put(0)
    val place = utf8(f.place, 30)
    buf.put(place).put(ByteArray(32 - place.size))
    buf.order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until 7) {
        val d = f.days.getOrNull(i) ?: f.days.last()
        buf.putInt(d.sunrise.toInt()).putInt(d.sunset.toInt())
    }
    return buf.array()
}
