package exocortex.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import exocortex.app.watch.OpenMeteo
import exocortex.app.watch.Watch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/** What the Watch screen needs from the activity: permissions and system settings. */
class Setup(
    val needsBluetooth: Boolean, val requestBluetooth: () -> Unit,
    val batteryExempt: Boolean, val requestBatteryExemption: () -> Unit,
    val notificationAccess: Boolean, val openNotificationAccess: () -> Unit,
    val hasLocation: Boolean, val requestLocation: () -> Unit,
)

private fun ago(t: Long?): String {
    if (t == null) return "never"
    val s = System.currentTimeMillis() / 1000 - t
    return when {
        s < 90 -> "just now"; s < 3600 -> "${(s / 60.0).roundToInt()} min ago"
        s < 86400 -> "${(s / 3600.0).roundToInt()} h ago"; else -> "${(s / 86400.0).roundToInt()} d ago"
    }
}

@Composable
fun WatchScreen(setup: Setup, back: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by Watch.status.collectAsState()
    val s by Watch.settings.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    var runs by remember { mutableStateOf<JSONArray?>(null) }
    LaunchedEffect(status.last?.at) {
        runCatching { Watch.loadSettings() }.onFailure { error = it.message }.onSuccess { error = null }
        runs = runCatching { Watch.recentSyncs() }.getOrNull()
    }
    val toast = { m: String -> Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show() }
    val save = { patch: JSONObject ->
        scope.launch { runCatching { Watch.saveSettings(patch) }.onFailure { toast(it.message ?: "Not saved") } }
        Unit
    }

    Text("‹ EXOCORTEX", style = mono(11.sp, pal.muted, bold = true, spacing = 0.12),
        modifier = Modifier.clickable(onClick = back).padding(vertical = 8.dp, horizontal = 2.dp))
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 18.dp), verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text("WATCH", style = display(44.sp, pal.text))
            Text(when (status.link) {
                Watch.Conn.READY -> if (status.syncing) "SYNCING…" else "CONNECTED"
                Watch.Conn.CONNECTING -> "CONNECTING…"; Watch.Conn.WAITING -> "NOT CONNECTED"
                Watch.Conn.NO_KEY -> "NOT PAIRED"; Watch.Conn.NO_PERMISSION -> "NEEDS BLUETOOTH"; Watch.Conn.OFF -> "OFF"
            } + " · SYNCED ${ago(Watch.lastSyncAt).uppercase()}", style = mono(11.sp, pal.muted, spacing = 0.08), modifier = Modifier.padding(top = 8.dp))
        }
        status.battery?.let { Text("$it%", style = display(30.sp, pal.text)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Pill(if (status.syncing) "Syncing" else "Sync now", Modifier.weight(1f), primary = true, enabled = !status.syncing) {
            scope.launch {
                val r = Watch.sync("button")
                toast(if (r.ok) "Synced: " + r.counts.entries.joinToString(", ") { "${it.value} ${it.key.replace('_', ' ')}" }.ifEmpty { "nothing new" }
                      else "Sync failed: ${r.error}")
            }
        }
        Pill("Find watch", Modifier.weight(1f)) { scope.launch { runCatching { Watch.findWatch() }.onFailure { toast(it.message ?: "") } } }
    }
    if (status.pending > 0) Note("${status.pending} sync(s) waiting for Exocortex.")

    val st = s
    if (st == null) {
        Empty("Offline", error ?: "Loading the settings from Exocortex…")
    } else {
        Goals(st, save)
        Health(st, save)
        PhoneFeatures(st, setup, save)
    }

    SectionTitle("Syncs", runs?.length()?.toString())
    Card(padding = 14.dp) {
        val list = runs?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } } ?: emptyList()
        if (list.isEmpty()) Text("NO SYNCS YET", style = mono(11.sp, pal.muted), modifier = Modifier.padding(8.dp))
        val today = LocalDate.now()
        list.forEachIndexed { i, r ->
            if (i > 0) Divider()
            val d = OffsetDateTime.parse(r.getString("started_at")).atZoneSameInstant(ZoneId.systemDefault())
            val counts = r.optJSONObject("counts")?.let { c -> c.keys().asSequence().filter { c.optInt(it) > 0 }
                .joinToString(", ") { "${c.getInt(it)} ${it.replace('_', ' ')}" } } ?: ""
            Row(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
                Text((if (d.toLocalDate() == today) "" else DateTimeFormatter.ofPattern("dd MMM ").format(d)) + DateTimeFormatter.ofPattern("HH:mm").format(d),
                    style = mono(12.sp, pal.muted), modifier = Modifier.width(96.dp))
                val ok = r.optBoolean("ok")
                Text("${r.getString("trigger")} · " + if (ok) counts.ifEmpty { "nothing new" } else r.optString("error", "failed"),
                    style = mono(12.sp, if (ok) pal.text else pal.red), modifier = Modifier.weight(1f))
            }
        }
    }

    ThisPhone(setup)
}

// ---- goals

@Composable
private fun Goals(s: JSONObject, save: (JSONObject) -> Unit) {
    var cal by remember(s.toString()) { mutableStateOf(s.optInt("calorie_goal").toString()) }
    var steps by remember(s.toString()) { mutableStateOf(s.optInt("step_goal").toString()) }
    var dist by remember(s.toString()) { mutableStateOf((s.optInt("distance_goal_m") / 1000.0).toString().removeSuffix(".0")) }
    SectionTitle("Daily goals")
    Card {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field("Calories (kcal)", pal.red, cal, Modifier.weight(1f)) { cal = it }
            Field("Steps", pal.text, steps, Modifier.weight(1f)) { steps = it }
            Field("Distance (km)", pal.dist, dist, Modifier.weight(1f), decimal = true) { dist = it }
        }
        val changed = cal != s.optInt("calorie_goal").toString() || steps != s.optInt("step_goal").toString() ||
            dist.toDoubleOrNull()?.let { (it * 1000).roundToInt() } != s.optInt("distance_goal_m")
        Pill("Save", Modifier.fillMaxWidth().padding(top = 12.dp), primary = true, enabled = changed) {
            val c = cal.toIntOrNull(); val st = steps.toIntOrNull(); val d = dist.toDoubleOrNull()
            if (c != null && st != null && d != null)
                save(JSONObject().put("calorie_goal", c).put("step_goal", st).put("distance_goal_m", (d * 1000).roundToInt()))
        }
        Note("The rings in the web app, and the watch's own goals (sent at the next sync).")
    }
}

@Composable
private fun Field(label: String, dot: Color, value: String, modifier: Modifier, decimal: Boolean = false, onChange: (String) -> Unit) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(6.dp))
            Text(label, style = mono(10.sp, pal.muted), maxLines = 1)
        }
        val shape = RoundedCornerShape(12.dp)
        BasicTextField(value, { v -> onChange(v.filter { it.isDigit() || (decimal && it == '.') }) },
            singleLine = true, textStyle = mono(15.sp, pal.text, bold = true).copy(textAlign = TextAlign.Center),
            cursorBrush = SolidColor(pal.red),
            keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number),
            modifier = Modifier.padding(top = 6.dp).fillMaxWidth().clip(shape).border(1.dp, pal.line, shape).padding(vertical = 10.dp))
    }
}

// ---- health monitoring

private const val NOT_SET = "Not set here: the watch keeps its own"

@Composable
private fun Health(s: JSONObject, save: (JSONObject) -> Unit) {
    SectionTitle("Health monitoring")
    Card(padding = 18.dp) {
        @Composable
        fun monitor(key: String, title: String, what: String) {
            val v = if (s.isNull(key)) null else s.getBoolean(key)
            SettingRow(title, if (v == null) NOT_SET else what) { Toggle(v == true) { save(JSONObject().put(key, it)) } }
        }
        monitor("hr_monitoring", "Continuous heart rate", "Measures your heart rate all day")
        Divider()
        monitor("spo2_monitoring", "All-day SpO2", "Blood oxygen through the day (uses more battery)")
        Divider()
        monitor("stress_monitoring", "Stress", "Stress levels through the day")
    }
    Spacer(Modifier.padding(top = 12.dp))
    Card(padding = 18.dp) {
        Text("ALERTS", style = mono(11.sp, pal.text, bold = true, spacing = 0.14), modifier = Modifier.padding(bottom = 2.dp))
        @Composable
        fun alert(key: String, title: String, unit: String, options: List<Int>) {
            val v = if (s.isNull(key)) 0 else s.getInt(key)
            ChoiceRow(title, null, v, (listOf(0) + options).distinct(), { if (it == 0) "Off" else "$it $unit" }) { save(JSONObject().put(key, it)) }
        }
        alert("hr_alert_high", "High heart rate", "bpm", (100..180 step 10).toList())
        Divider()
        alert("hr_alert_active_high", "High heart rate in a workout", "bpm", (150..210 step 10).toList())
        Divider()
        alert("hr_alert_low", "Low heart rate", "bpm", (40..60 step 5).toList())
        Divider()
        alert("spo2_alert_low", "Low SpO2", "%", listOf(80, 85, 88, 90, 92, 95))
        Note("The watch vibrates when you're above or below these while resting (or in a workout).")
    }
}

// ---- what the phone does for the watch

@Composable
private fun PhoneFeatures(s: JSONObject, setup: Setup, save: (JSONObject) -> Unit) {
    var pickApps by remember { mutableStateOf(false) }
    var pickPlace by remember { mutableStateOf(false) }
    val apps = s.optJSONArray("notify_apps")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    SectionTitle("Phone")
    Card(padding = 18.dp) {
        SettingRow("Notifications", "Forward this phone's notifications to the watch") {
            Toggle(s.optBoolean("notify_enabled")) { save(JSONObject().put("notify_enabled", it)) }
        }
        if (s.optBoolean("notify_enabled")) {
            SettingRow("Apps", if (apps.isEmpty()) "None chosen yet" else "${apps.size} app${if (apps.size > 1) "s" else ""}",
                onClick = { pickApps = true }) { Text("CHOOSE", style = mono(12.sp, pal.text, bold = true)) }
            if (!setup.notificationAccess) SettingRow("Notification access", "Android has to allow Exocortex to read notifications",
                onClick = setup.openNotificationAccess) { Text("ALLOW", style = mono(12.sp, pal.red, bold = true)) }
        }
        Divider()
        SettingRow("Find my phone", "The watch can make this phone ring, even on silent") {
            Toggle(s.optBoolean("find_phone", true)) { save(JSONObject().put("find_phone", it)) }
        }
        Divider()
        SettingRow("Weather", "Forecast on the watch, from Open-Meteo, hourly") {
            Toggle(s.optBoolean("weather_enabled")) { on ->
                save(JSONObject().put("weather_enabled", on))
                if (on && s.isNull("weather_lat")) pickPlace = true
            }
        }
        if (s.optBoolean("weather_enabled")) SettingRow("Place", s.optString("weather_place").ifBlank { "Not chosen" },
            onClick = { pickPlace = true }) { Text("CHANGE", style = mono(12.sp, pal.text, bold = true)) }
        Divider()
        SettingRow("GPS help", if (setup.hasLocation) "Sends this phone's location so workouts find GPS sooner"
                               else "Needs location access, to send this phone's location") {
            Toggle(s.optBoolean("gps_assist")) { on ->
                if (on && !setup.hasLocation) setup.requestLocation()
                save(JSONObject().put("gps_assist", on))
            }
        }
        Note("Weather sends only the place's coordinates to Open-Meteo. Everything else stays on this phone.")
    }
    if (pickApps) AppPicker(apps, { pickApps = false }) { chosen -> save(JSONObject().put("notify_apps", JSONArray(chosen))); pickApps = false }
    if (pickPlace) PlacePicker({ pickPlace = false }) { name, lat, lon ->
        save(JSONObject().put("weather_place", name).put("weather_lat", lat).put("weather_lon", lon).put("weather_enabled", true))
        pickPlace = false
    }
}

@Composable
private fun AppPicker(chosen: List<String>, dismiss: () -> Unit, done: (List<String>) -> Unit) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var sel by remember { mutableStateOf(chosen.toSet()) }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.ResolveInfoFlags.of(0))
                .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
                .filter { it.first != ctx.packageName }.distinctBy { it.first }
                .sortedWith(compareBy({ it.first !in chosen }, { it.second.lowercase() }))
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Notifications from") },
        text = {
            val list = apps
            if (list == null) Text("Loading apps…")
            else LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(list, key = { it.first }) { (pkg, label) ->
                    Row(Modifier.fillMaxWidth().clickable { sel = if (pkg in sel) sel - pkg else sel + pkg }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = mono(13.sp, pal.text), modifier = Modifier.weight(1f))
                        Toggle(pkg in sel) { sel = if (it) sel + pkg else sel - pkg }
                    }
                }
            }
        },
        confirmButton = { TextButton({ done(sel.toList().sorted()) }) { Text("Save") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
        containerColor = pal.card,
    )
}

@Composable
private fun PlacePicker(dismiss: () -> Unit, done: (String, Double, Double) -> Unit) {
    val scope = rememberCoroutineScope()
    var q by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<OpenMeteo.Place>?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    val search = {
        scope.launch {
            err = null
            runCatching { withContext(Dispatchers.IO) { OpenMeteo.search(q.trim()) } }
                .onSuccess { results = it; if (it.isEmpty()) err = "No place called that" }.onFailure { err = it.message }
        }
        Unit
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("Weather for") },
        text = {
            Column {
                val shape = RoundedCornerShape(12.dp)
                BasicTextField(q, { q = it }, singleLine = true, textStyle = mono(14.sp, pal.text), cursorBrush = SolidColor(pal.red),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }),
                    decorationBox = { inner -> Box { if (q.isEmpty()) Text("Town or city", style = mono(14.sp, pal.muted)); inner() } },
                    modifier = Modifier.fillMaxWidth().clip(shape).border(1.dp, pal.line, shape).padding(12.dp))
                err?.let { Text(it, style = mono(11.sp, pal.red), modifier = Modifier.padding(top = 8.dp)) }
                results?.forEach { p ->
                    Column(Modifier.fillMaxWidth().clickable { done(p.name, p.lat, p.lon) }.padding(vertical = 10.dp)) {
                        Text(p.name, style = mono(14.sp, pal.text, bold = true))
                        Text(p.detail, style = mono(11.sp, pal.muted))
                    }
                }
            }
        },
        confirmButton = { TextButton(search) { Text("Search") } },
        dismissButton = { TextButton(dismiss) { Text("Cancel") } },
        containerColor = pal.card,
    )
}

// ---- this phone

@Composable
private fun ThisPhone(setup: Setup) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirmPair by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var reparseOut by remember { mutableStateOf<String?>(null) }
    SectionTitle("This phone")
    Card(padding = 18.dp) {
        SettingRow("Bluetooth", if (setup.needsBluetooth) "Exocortex needs Bluetooth access to reach the watch" else "Allowed",
            onClick = if (setup.needsBluetooth) setup.requestBluetooth else null) {
            if (setup.needsBluetooth) Text("ALLOW", style = mono(12.sp, pal.red, bold = true))
        }
        Divider()
        SettingRow("Background", if (setup.batteryExempt) "Unrestricted: the watch stays connected"
                                 else "Battery-optimised: Android may cut the connection",
            onClick = if (setup.batteryExempt) null else setup.requestBatteryExemption) {
            if (!setup.batteryExempt) Text("FIX", style = mono(12.sp, pal.red, bold = true))
        }
        Divider()
        SettingRow("Pairing key", if (Watch.authKey != null) "Set" else "Missing: hand it over with adb, or pair")
        Divider()
        SettingRow("Decode recordings again", "After a decoding fix: decodes every saved sync and resends it",
            onClick = { scope.launch { reparseOut = runCatching { Watch.reparse() }.getOrElse { it.message } } })
        Divider()
        SettingRow("Delete saved recordings", "Everything already in Exocortex: decoding again then has nothing to work from",
            onClick = { confirmClear = true }) { Text("DELETE", style = mono(12.sp, pal.red, bold = true)) }
        Divider()
        SettingRow("Pair with the watch", "Makes a new pairing key: the watch then works only with this phone",
            onClick = { confirmPair = true }) { Text("PAIR", style = mono(12.sp, pal.red, bold = true)) }
    }
    if (confirmPair) AlertDialog(
        onDismissRequest = { confirmPair = false },
        title = { Text("Pair with the watch?") },
        text = { Text("This negotiates a new pairing key with the watch. Any other app paired with it stops working.") },
        confirmButton = { TextButton({
            confirmPair = false
            scope.launch {
                runCatching { Watch.pair() }.onSuccess { Toast.makeText(ctx, "Paired", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(ctx, "Pairing failed: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }) { Text("Pair") } },
        dismissButton = { TextButton({ confirmPair = false }) { Text("Cancel") } },
        containerColor = pal.card,
    )
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Delete saved recordings?") },
        text = { Text("Deletes every raw recording of the watch's syncs kept on this phone. What's already in Exocortex stays; the pairing key and any sync still waiting to be sent are kept. This can't be undone.") },
        confirmButton = { TextButton({
            confirmClear = false
            scope.launch {
                runCatching { Watch.clearRecordings() }
                    .onSuccess { Toast.makeText(ctx, "Deleted $it recordings", Toast.LENGTH_SHORT).show() }
                    .onFailure { Toast.makeText(ctx, it.message ?: "Not deleted", Toast.LENGTH_LONG).show() }
            }
        }) { Text("Delete", color = pal.red) } },
        dismissButton = { TextButton({ confirmClear = false }) { Text("Cancel") } },
        containerColor = pal.card,
    )
    reparseOut?.let { out ->
        AlertDialog(onDismissRequest = { reparseOut = null }, confirmButton = { TextButton({ reparseOut = null }) { Text("OK") } },
            title = { Text("Decoded again") }, text = { Text(out, style = mono(11.sp, pal.text)) }, containerColor = pal.card)
    }
}
