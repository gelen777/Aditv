package kg.pult.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Same colours as the phone remote: graphite and amber. */
object Pal {
    val bg = Color(0xFF0C0D11)
    val panel = Color(0xFF16181F)
    val card = Color(0xFF1E2129)
    val key = Color(0xFF2A2F3A)
    val line = Color(0xFF323744)
    val text = Color(0xFFEEF0F4)
    val muted = Color(0xFF969DAA)
    val amber = Color(0xFFFFB23F)
    val amberDeep = Color(0xFF3A2A12)
    val onAmber = Color(0xFF1C1200)
    val green = Color(0xFF4ADE80)
    val red = Color(0xFFFF6B5E)
}

@Composable
fun TvTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(primary = Pal.amber, onPrimary = Pal.onAmber, background = Pal.bg, surface = Pal.bg),
        content = content
    )
}

/**
 * A TV button: the focused one is amber and slightly bigger, so it is easy to see from the sofa.
 * [highlight] marks a step that still needs to be done.
 */
@Composable
fun TvButton(
    text: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    highlight: Boolean = false,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val s by animateFloatAsState(if (focused) 1.06f else 1f, label = "focus")
    Button(
        onClick = onClick,
        modifier = modifier
            .scale(s)
            .onFocusChanged { focused = it.isFocused }
            .border(2.dp, if (focused) Color.White.copy(alpha = 0.9f) else Color.Transparent, RoundedCornerShape(14.dp)),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = when {
                focused -> Pal.amber
                highlight -> Pal.amberDeep
                else -> Pal.key
            },
            contentColor = when {
                focused -> Pal.onAmber
                highlight -> Pal.amber
                else -> Pal.text
            }
        )
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One setup step: number (or ✓ when done), title and a short note. The whole row is a button. */
@Composable
fun TvStep(
    number: Int,
    title: String,
    note: String,
    done: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val s by animateFloatAsState(if (focused) 1.03f else 1f, label = "focus")
    Button(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .scale(s)
            .onFocusChanged { focused = it.isFocused }
            .border(2.dp, if (focused) Color.White.copy(alpha = 0.9f) else Color.Transparent, RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (focused) Pal.amber else Pal.card,
            contentColor = if (focused) Pal.onAmber else Pal.text
        )
    ) {
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(
                when {
                    focused -> Pal.onAmber.copy(alpha = 0.15f)
                    done -> Pal.green.copy(alpha = 0.18f)
                    else -> Pal.amberDeep
                }
            ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (done) "✓" else "$number", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = when {
                    focused -> Pal.onAmber
                    done -> Pal.green
                    else -> Pal.amber
                }
            )
        }
        Column(Modifier.weight(1f).padding(start = 14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                note, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 16.sp,
                color = if (focused) Pal.onAmber.copy(alpha = 0.75f) else Pal.muted
            )
        }
    }
}

/** Small uppercase heading. */
@Composable
fun TvLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text.uppercase(), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp,
        color = Pal.muted, modifier = modifier
    )
}

@Composable
fun TvPanel(modifier: Modifier = Modifier, color: Color = Pal.panel, content: @Composable () -> Unit) {
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(color)) { content() }
}

@Composable
fun StatusDot(on: Boolean) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(if (on) Pal.green else Pal.red))
}

@Composable
fun TvRowSpacer() = Spacer(Modifier.width(12.dp))
