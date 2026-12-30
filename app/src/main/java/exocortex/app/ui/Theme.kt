package exocortex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import exocortex.app.R

/** The Exocortex palette (home/public/ui.css): off-white or black, one red accent. */
data class Pal(
    val bg: Color, val card: Color, val text: Color, val muted: Color, val line: Color,
    val dotOff: Color, val red: Color = Color(0xFFD71921), val dist: Color = Color(0xFF8F8F89), val dark: Boolean,
)

val LightPal = Pal(Color(0xFFF0F0EE), Color.White, Color(0xFF0B0B0B), Color(0xFF74746F), Color(0xFFE2E2DE), Color(0xFFDCDCD7), dark = false)
val DarkPal = Pal(Color.Black, Color(0xFF111111), Color(0xFFF2F2F0), Color(0xFF8B8B86), Color(0xFF232323), Color(0xFF2A2A2A), dark = true)

val LocalPal = staticCompositionLocalOf { LightPal }
val pal @Composable get() = LocalPal.current

/** Doto (dot-matrix display) and Space Mono, both SIL Open Font License (android/fonts/). */
val Doto = FontFamily(Font(R.font.doto, FontWeight.ExtraBold, variationSettings = FontVariation.Settings(FontVariation.weight(800))))
val Mono = FontFamily(Font(R.font.spacemono_regular, FontWeight.Normal), Font(R.font.spacemono_bold, FontWeight.Bold))

@Composable
fun ExoTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPal provides if (isSystemInDarkTheme()) DarkPal else LightPal, content = content)
}

fun display(size: TextUnit, color: Color) = TextStyle(fontFamily = Doto, fontWeight = FontWeight.ExtraBold, fontSize = size,
    letterSpacing = 0.02.em, color = color, lineHeight = size)

fun mono(size: TextUnit, color: Color, bold: Boolean = false, spacing: Double = 0.0) = TextStyle(fontFamily = Mono,
    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal, fontSize = size, letterSpacing = spacing.em, color = color,
    lineHeight = size * 1.35)

/** A rounded card, as .card in ui.css. */
@Composable
fun Card(modifier: Modifier = Modifier, padding: Dp = 18.dp, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(pal.card).border(1.dp, pal.line, shape).padding(padding), content = content)
}

/** The small uppercase heading inside a card, with an optional value on the right. */
@Composable
fun CardTitle(text: String, value: String? = null, unit: String? = null) {
    Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.Bottom) {
        Text(text.uppercase(), style = mono(11.sp, pal.text, bold = true, spacing = 0.14))
        Spacer(Modifier.weight(1f))
        if (value != null) {
            Text(value, style = display(20.sp, pal.text))
            if (unit != null) Text(" $unit", style = mono(10.sp, pal.muted, bold = true))
        }
    }
}

/** A section heading outside the cards: red dot, uppercase. */
@Composable
fun SectionTitle(text: String, count: String? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 26.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(pal.red))
        Spacer(Modifier.width(10.dp))
        Text(text.uppercase(), style = mono(12.sp, pal.text, bold = true, spacing = 0.16))
        Spacer(Modifier.weight(1f))
        if (count != null) Text(count, style = mono(12.sp, pal.muted))
    }
}

/** A pill button: primary is solid (text colour), the others outlined. */
@Composable
fun Pill(text: String, modifier: Modifier = Modifier, primary: Boolean = false, danger: Boolean = false,
         enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    val fg = when { primary -> pal.bg; danger -> pal.red; else -> pal.text }
    Box(
        modifier.clip(shape)
            .then(if (primary) Modifier.background(pal.text) else Modifier.border(1.dp, pal.line, shape))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text.uppercase(), style = mono(12.sp, if (enabled) fg else fg.copy(alpha = 0.45f), bold = true, spacing = 0.08)) }
}

/** Label / value rows, as .kv in the web app. */
@Composable
fun KV(rows: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        rows.forEach { (k, v) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Text(k.uppercase(), style = mono(11.sp, pal.muted, spacing = 0.08), modifier = Modifier.padding(top = 1.dp))
                Spacer(Modifier.width(16.dp))
                Text(v, style = mono(13.sp, pal.text).copy(textAlign = androidx.compose.ui.text.style.TextAlign.End), modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
fun Note(text: String, modifier: Modifier = Modifier) {
    Text(text, style = mono(11.sp, pal.muted), modifier = modifier.padding(top = 10.dp))
}

@Composable
fun Empty(title: String, text: String? = null) {
    Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title.uppercase(), style = display(28.sp, pal.text))
        if (text != null) Text(text, style = mono(12.sp, pal.muted).copy(textAlign = androidx.compose.ui.text.style.TextAlign.Center),
            modifier = Modifier.padding(top = 10.dp, start = 20.dp, end = 20.dp))
    }
}

/** A switch in the Exocortex style: a pill track, solid when on. */
@Composable
fun Toggle(checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    val track = if (checked) pal.text else pal.dotOff
    Box(
        Modifier.width(46.dp).height(26.dp).clip(shape).background(if (enabled) track else track.copy(alpha = 0.4f))
            .clickable(enabled = enabled) { onChange(!checked) }.padding(3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) { Box(Modifier.size(20.dp).clip(CircleShape).background(if (checked) pal.bg else pal.card)) }
}

@Composable
fun Divider() = Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))

/** One setting: a title, an optional explanation, and its control on the right. */
@Composable
fun SettingRow(title: String, subtitle: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = mono(14.sp, pal.text))
            if (subtitle != null) Text(subtitle, style = mono(11.sp, pal.muted), modifier = Modifier.padding(top = 3.dp))
        }
        trailing()
    }
}

/** A setting with a few values to pick from, shown as a menu. */
@Composable
fun <T> ChoiceRow(title: String, subtitle: String?, value: T, options: List<T>, label: (T) -> String, onPick: (T) -> Unit) {
    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Box {
        SettingRow(title, subtitle, onClick = { open = true }) {
            Text(label(value).uppercase(), style = mono(12.sp, pal.text, bold = true, spacing = 0.06))
        }
        androidx.compose.material3.DropdownMenu(open, { open = false }, modifier = Modifier.background(pal.card)) {
            options.forEach { o ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(label(o), style = mono(13.sp, if (o == value) pal.red else pal.text, bold = o == value)) },
                    onClick = { open = false; onPick(o) })
            }
        }
    }
}

/** A tile on the home screen: one Exocortex app's settings. */
@Composable
fun Tile(title: String, subtitle: String, dot: Color?, modifier: Modifier = Modifier, glyph: @Composable () -> Unit, onClick: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Column(
        modifier.aspectRatio(1f).clip(shape).background(pal.card).border(1.dp, pal.line, shape).clickable(onClick = onClick).padding(18.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            glyph()
            Spacer(Modifier.weight(1f))
            if (dot != null) Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        }
        Spacer(Modifier.weight(1f))
        Text(title.uppercase(), style = display(26.sp, pal.text))
        Text(subtitle, style = mono(11.sp, pal.muted), modifier = Modifier.padding(top = 6.dp), maxLines = 2)
    }
}
