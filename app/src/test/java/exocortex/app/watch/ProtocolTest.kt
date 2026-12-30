package exocortex.app.watch

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class ProtocolTest {
    private val key = ByteArray(16) { it.toByte() }

    private fun le(vararg ints: Pair<Long, Int>): ByteArray {   // (value, size in bytes), little-endian
        val out = java.io.ByteArrayOutputStream()
        for ((v, n) in ints) for (i in 0 until n) out.write(((v shr (8 * i)) and 0xFF).toInt())
        return out.toByteArray()
    }

    @Test fun packetsRoundTrip() {
        val hr = le(1798650000L to 4, 72L to 4, 1798650060L to 4, 75L to 4)
        val summary = le(1798640000L to 4, 600L to 2, 1L to 1, 110L to 1, 50L to 2, 900L to 4, 700L to 4, 857L to 2) +
            ByteArray(6) + le(1798640600L to 4, 1L to 1) + ByteArray(1) +
            le(10L to 2, 150L to 2, 20L to 2, 60L to 2, 1L to 2, 5L to 2, 3L to 2, 1L to 2, 0L to 2, 9000L to 4)
        assertEquals(54, summary.size)
        val gps = le(1798640100L to 4, 758890466L to 4, 111399700L to 4)
        // a small MTU so the summary needs two chunks
        val feed = packets(Cmd.HEART_RATE_MANUAL_AUTO, hr, key, 247) + packets(Cmd.WORKOUT_SUMMARY, summary, key, 50) +
            packets(Cmd.WORKOUT_GPS, gps, key, 247) +
            listOf(byteArrayOf(0xF5.toByte(), 0, 13, 0xFF.toByte(), 0xFF.toByte(), 0, 1, 0, 1, 0xA0.toByte(), 0x62) + ByteArray(13))
        assertTrue("summary split", packets(Cmd.WORKOUT_SUMMARY, summary, key, 50).size > 1)
        val p = Parser(key)
        val msgs = feed.flatMap { p.feed(Uuids.CMD_READ, it, 0.0) }
        assertEquals(1, p.problems.size)    // the undecodable packet is skipped, not fatal
        val b = buildBatch(msgs, "AA")
        assertEquals(2, b.getJSONArray("heart_rate").length())
        val w = b.getJSONArray("workouts").getJSONObject(0)
        assertEquals(1, w.getInt("sport")); assertEquals(600, w.getInt("duration_s")); assertEquals(700, w.getInt("distance_m"))
        assertEquals(1.5, w.getDouble("aerobic"), 0.0); assertEquals(listOf(1, 5, 3, 1, 0), (0 until 5).map { w.getJSONArray("zones_min").getInt(it) })
        assertEquals(9, w.getInt("score"))
        val g = b.getJSONArray("gps").getJSONArray(0)
        assertEquals(11.13997, g.getDouble(1), 1e-9); assertEquals(75.8890466, g.getDouble(2), 1e-9)
    }

    @Test fun fallbackKey() {
        val auth = ByteArray(16) { 7 }
        val p = Parser(key, auth)
        val m = packets(Cmd.BATTERY, byteArrayOf(80, 0), auth, 247).flatMap { p.feed(Uuids.CMD_READ, it, 0.0) }
        assertEquals(Cmd.BATTERY, m.single().cmd)
    }

    /**
     * Real recorded sessions, decoded here and compared with the decoded output saved
     * alongside them (made by the earlier Python client, which agreed with this decoder). The fixture is private data, made by hand
     * and never committed: CMF_FIXTURE=/path/to/fixture.json
     */
    @Test fun matchesRecordedSessions() {
        val path = System.getenv("CMF_FIXTURE")
        assumeTrue("set CMF_FIXTURE to run", path != null)
        val fx = JSONObject(File(path!!).readText())
        val auth = Base64.getDecoder().decode(fx.getString("authkey"))
        val sessions = fx.getJSONArray("sessions")
        var checked = 0
        for (i in 0 until sessions.length()) {
            val s = sessions.getJSONObject(i)
            val p = Parser(s.optString("key").takeIf { it.isNotEmpty() }?.let { Base64.getDecoder().decode(it) }, auth, dropRepeats = true)
            val pk = s.getJSONArray("packets")
            val msgs = (0 until pk.length()).flatMap { j ->
                val a = pk.getJSONArray(j)
                p.feed(a.getString(0), Base64.getDecoder().decode(a.getString(1)), a.getDouble(2))
            }.filter { it.cmd != null }
            val mine = buildBatch(msgs, fx.getString("address"))
            if (p.problems.isNotEmpty()) mine.put("problems", JSONArray(p.problems))
            val theirs = s.getJSONObject("expected")
            assertEquals("session ${s.getInt("id")}", canon(theirs), canon(mine))
            checked++
        }
        println("matched the saved output on $checked recorded sessions")
    }

    @Test fun settingsPayloads() {
        assertEquals("00001f40000013880190", hex(goalsPayload(8000, 5000, 400)))
        assertEquals("0101", hex(monitoringPayload(1, true))); assertEquals("0400", hex(monitoringPayload(4, false)))
        assertEquals("00", hex(alertsPayload(0, 0, 0, 0)))
        assertEquals("01" + "28" + "96" + "ff" + "5a" + "00000000", hex(alertsPayload(40, 150, 0, 90)))
        assertEquals(16, gpsPayload(1798640100, 11.13997, 75.8890466).size)
    }

    @Test fun notificationPayload() {
        val p = notificationPayload(8, 1798640000, "Ammu ❤️ with a long name", "hi")
        assertEquals(8, p[0].toInt()); assertEquals(0, p[1].toInt())
        val tlen = p[6].toInt()
        assertTrue("title cut to 20 bytes", tlen <= 20)
        val title = String(p.copyOfRange(7, 7 + tlen), Charsets.UTF_8)
        assertTrue("no broken character: $title", !title.contains('\uFFFD'))
        assertEquals("hi", String(p.copyOfRange(7 + tlen, p.size), Charsets.UTF_8))
        assertEquals(128, utf8("é".repeat(100), 128).size)
    }

    @Test fun weatherPayload() {
        val day = 1798588800L      // a midnight
        val days = (0 until 7).map { Forecast.Day(if (it == 0) 0 else 61, 31, 24, 70, 8, 12, day + it * 86400 + 6 * 3600, day + it * 86400 + 18 * 3600) }
        val now = day + 20 * 3600 + 600           // 20:10, after sunset
        val hours = (0 until 48).map { Triple(day + it * 3600L, 20 + it % 10, 3) }
        val p = weatherPayload(Forecast("Kozhikode", now, days, 27, 0, 80, hours))
        assertEquals(199, p.size)
        assertEquals(23, p[0].toInt())              // clear, at night: the moon icon
        assertEquals(127, p[1].toInt() and 0xFF)    // 27 °C + 100
        assertEquals(4, p[9].toInt())               // tomorrow: rain
        assertEquals(20 + 21 % 10 + 100, p[63].toInt() and 0xFF)   // first hour: 21:00
        assertEquals("Kozhikode", String(p.copyOfRange(111, 120), Charsets.UTF_8))
        assertEquals(day + 6 * 3600, java.nio.ByteBuffer.wrap(p, 143, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong())
    }

    /** Same JSON up to key order and number formatting (11.13997 vs 11.13997000). */
    private fun canon(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().sorted().associateWith { canon(v.get(it)) }
        is JSONArray -> (0 until v.length()).map { canon(v.get(it)) }
        is Number -> v.toDouble()
        else -> v
    }
}
