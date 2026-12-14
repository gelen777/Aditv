package kg.pult.phone

import android.view.HapticFeedbackConstants
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------------------------------------------------------- Theme

/** Colours of PultTV: graphite like a real remote, amber like the TV standby light. */
object Pal {
    val bg = Color(0xFF0C0D11)
    val surface = Color(0xFF14161C)
    val card = Color(0xFF1B1E25)
    val cardHigh = Color(0xFF242832)
    val key = Color(0xFF2A2F3A)
    val line = Color(0xFF323744)
    val text = Color(0xFFEEF0F4)
    val muted = Color(0xFF969DAA)
    val amber = Color(0xFFFFB23F)
    val amberDeep = Color(0xFF3A2A12)
    val onAmber = Color(0xFF1C1200)
    val green = Color(0xFF4ADE80)
    val red = Color(0xFFFF6B5E)
    val redDeep = Color(0xFF3B1714)
}

private val pultColors = darkColorScheme(
    primary = Pal.amber,
    onPrimary = Pal.onAmber,
    primaryContainer = Pal.amberDeep,
    onPrimaryContainer = Color(0xFFFFD9A3),
    secondary = Color(0xFFB9C0CC),
    onSecondary = Pal.bg,
    secondaryContainer = Pal.key,
    onSecondaryContainer = Pal.text,
    tertiary = Pal.green,
    background = Pal.bg,
    onBackground = Pal.text,
    surface = Pal.bg,
    onSurface = Pal.text,
    surfaceVariant = Pal.card,
    onSurfaceVariant = Pal.muted,
    surfaceContainerLowest = Pal.bg,
    surfaceContainerLow = Pal.surface,
    surfaceContainer = Pal.surface,
    surfaceContainerHigh = Pal.card,
    surfaceContainerHighest = Pal.card,
    outline = Pal.line,
    outlineVariant = Pal.line,
    error = Pal.red,
    onError = Color.Black,
    errorContainer = Pal.redDeep,
    onErrorContainer = Color(0xFFFFC9C2),
)

private val pultShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun PultTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = pultColors, shapes = pultShapes, content = content)
}

// ---------------------------------------------------------------- Building blocks

/** Section heading with an optional action on the right. */
@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp,
            color = Pal.muted, modifier = Modifier.weight(1f)
        )
        action?.invoke()
    }
}

/** Short grey hint under a control. */
@Composable
fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 12.sp, color = Pal.muted, lineHeight = 16.sp, modifier = modifier)
}

/** Rounded block used instead of Card everywhere: same colour, same corners. */
@Composable
fun Panel(
    modifier: Modifier = Modifier,
    color: Color = Pal.card,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    Box(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(color)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) { content() }
}

/** Segmented switch: one of several options. */
@Composable
fun Segmented(
    options: List<Pair<String, String>>,
    selected: String,
    modifier: Modifier = Modifier,
    icons: Map<String, ImageVector> = emptyMap(),
    onPick: (String) -> Unit
) {
    Row(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Pal.surface)
            .border(1.dp, Pal.line, RoundedCornerShape(14.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        options.forEach { (key, label) ->
            val on = key == selected
            val bg by animateColorAsState(if (on) Pal.amber else Color.Transparent, label = "seg")
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .background(bg)
                    .clickable { onPick(key) }
                    .padding(horizontal = 8.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                icons[key]?.let {
                    Icon(it, null, Modifier.size(17.dp), tint = if (on) Pal.onAmber else Pal.muted)
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    label, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (on) Pal.onAmber else Pal.text
                )
            }
        }
    }
}

/** Big square tile: icon, title, one-line subtitle. */
@Composable
fun Tile(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit
) {
    Panel(modifier, color = if (accent) Pal.amber else Pal.card, onClick = onClick) {
        Column(Modifier.padding(14.dp)) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (accent) Pal.onAmber.copy(alpha = 0.12f) else Pal.cardHigh),
                contentAlignment = Alignment.Center
            ) { Icon(icon, null, Modifier.size(22.dp), tint = if (accent) Pal.onAmber else Pal.amber) }
            Text(
                title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1,
                color = if (accent) Pal.onAmber else Pal.text, modifier = Modifier.padding(top = 10.dp)
            )
            if (subtitle != null) Text(
                subtitle, fontSize = 12.sp, maxLines = 2, lineHeight = 15.sp,
                color = if (accent) Pal.onAmber.copy(alpha = 0.7f) else Pal.muted
            )
        }
    }
}

/** Row with an icon, a title and something on the right (switch, button…). */
@Composable
fun ListRow(
    icon: ImageVector,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Pal.cardHigh),
            contentAlignment = Alignment.Center
        ) { Icon(icon, null, Modifier.size(22.dp), tint = Pal.amber) }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, fontSize = 12.sp, color = Pal.muted, maxLines = 2)
        }
        trailing?.invoke()
    }
}

/** A heading that opens and closes the block under it. */
@Composable
fun Expandable(
    title: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    startOpen: Boolean = false,
    content: @Composable () -> Unit
) {
    var open by remember { mutableStateOf(startOpen) }
    Panel(modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
            ListRow(icon, title, onClick = { open = !open }) {
                Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = Pal.muted)
            }
            if (open) Column(
                Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) { content() }
        }
    }
}

/**
 * A remote key. Tap sends once; with [repeat] holding it keeps sending (like a real remote),
 * which makes scrolling long lists on the TV easy.
 */
@Composable
fun RemoteKey(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    color: Color = Pal.key,
    pressedColor: Color = Pal.line,
    repeat: Boolean = false,
    repeatMs: Long = 110,
    onPress: () -> Unit,
    content: @Composable () -> Unit
) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    val send by rememberUpdatedState(onPress)
    val bg by animateColorAsState(if (pressed) pressedColor else color, label = "key")
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .pointerInput(repeat) {
                detectTapGestures(onPress = {
                    pressed = true
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    send()
                    val job = if (repeat) scope.launch {
                        delay(420)
                        while (true) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            send()
                            delay(repeatMs)
                        }
                    } else null
                    tryAwaitRelease()
                    job?.cancel()
                    pressed = false
                })
            },
        contentAlignment = Alignment.Center
    ) { content() }
}

/** Icon + small caption inside a remote key. */
@Composable
fun KeyLabel(icon: ImageVector, label: String? = null, tint: Color = Pal.text, size: Dp = 24.dp) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, label, Modifier.size(size), tint = tint)
        if (label != null) Text(label, fontSize = 11.sp, color = Pal.muted, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}

/** Small round status dot. */
@Composable
fun Dot(color: Color, size: Dp = 8.dp) {
    Box(Modifier.size(size).clip(CircleShape).background(color))
}

@Composable
fun VSpace(h: Dp) = Spacer(Modifier.height(h))
