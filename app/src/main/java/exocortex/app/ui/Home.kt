package exocortex.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import exocortex.app.Api
import exocortex.app.watch.Watch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** The apps with settings here: a tile each. Add an app by adding a tile and a screen. */
enum class Screen { HOME, WATCH }

@Composable
fun Home(open: (Screen) -> Unit) {
    val status by Watch.status.collectAsState()
    var exo by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            exo = withContext(Dispatchers.IO) { runCatching { Api.call("watch", "settings", timeoutMs = 4000); true }.getOrDefault(false) }
            delay(30_000)
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text("EXOCORTEX", style = display(44.sp, pal.text))
        Text(DateTimeFormatter.ofPattern("EEE dd MMM").format(LocalDate.now()).uppercase(),
            style = mono(12.sp, pal.muted, spacing = 0.1), modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Tile("Watch", watchLine(status), watchDot(status), Modifier.weight(1f), glyph = { WatchGlyph(pal.text, pal.red) }) {
                open(Screen.WATCH)
            }
            Spacer(Modifier.weight(1f))     // more apps' tiles go here
        }

        SectionTitle("Exocortex")
        Card {
            KV(listOf("On this phone" to when (exo) { null -> "checking…"; true -> "running"; false -> "not running" }))
            Note(if (exo == false) "Start Exocortex in Termux: syncs wait on this phone until it runs."
                 else "Data is in the Exocortex web apps, on the phone and the laptop. Settings live here.")
        }
    }
}

private fun watchLine(s: Watch.Status): String {
    val link = when (s.link) {
        Watch.Conn.READY -> if (s.syncing) "Syncing…" else "Connected"
        Watch.Conn.CONNECTING -> "Connecting…"
        Watch.Conn.WAITING -> "Not connected"
        Watch.Conn.NO_KEY -> "Not paired"
        Watch.Conn.NO_PERMISSION -> "Needs Bluetooth"
        Watch.Conn.OFF -> "Off"
    }
    return link + (s.battery?.let { " · $it%" } ?: "")
}

@Composable
private fun watchDot(s: Watch.Status): Color? = when {
    s.last?.ok == false || s.link == Watch.Conn.NO_KEY || s.link == Watch.Conn.NO_PERMISSION -> pal.red
    s.link == Watch.Conn.READY -> null
    else -> pal.muted
}

/** A watch drawn in dots: a round face of dots on a 5x5 grid, the centre dot red. */
@Composable
fun WatchGlyph(ink: Color, accent: Color) {
    Canvas(Modifier.size(34.dp)) {
        val step = size.width / 5
        for (y in 0 until 5) for (x in 0 until 5) {
            val corner = (x == 0 || x == 4) && (y == 0 || y == 4)
            val edge = x == 0 || x == 4 || y == 0 || y == 4
            val centre = x == 2 && y == 2
            if (corner || (!edge && !centre)) continue
            drawCircle(if (centre) accent else ink, step * (if (centre) 0.42f else 0.3f), Offset(step * (x + 0.5f), step * (y + 0.5f)))
        }
    }
}
