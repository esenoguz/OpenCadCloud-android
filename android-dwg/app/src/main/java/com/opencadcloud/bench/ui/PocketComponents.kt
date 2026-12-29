package com.opencadcloud.bench

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Share a static grain tile across panels without sampling the Vulkan surface.
private val frostGrain by lazy {
    val random = kotlin.random.Random(731)
    val pixels =
        IntArray(96 * 96) {
            val alpha = random.nextInt(14)
            (alpha shl 24) or if (random.nextBoolean()) 0xffffff else 0
        }
    android.graphics.Bitmap.createBitmap(pixels, 96, 96, android.graphics.Bitmap.Config.ARGB_8888)
        .asImageBitmap()
}

internal val Pill = RoundedCornerShape(28.dp)

@Composable
internal fun Glass(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = Pill,
    content: @Composable () -> Unit,
) {
    val light = MaterialTheme.colorScheme.background.luminance() > .5f
    val fog =
        if (light) listOf(Color(0xF5FAFDFF), Color(0xE8EAF2FA), Color(0xEFF4F8FC))
        else listOf(Color(0xEF465869), Color(0xE4334354), Color(0xED293746))
    val edge =
        if (light) listOf(Color.White, Color(0x60869BB4), Color(0x8095ADC2))
        else listOf(Color(0xA6E3F3FF), Color(0x428FAAC0), Color(0x597F9BB6))
    Box(
        modifier
            .shadow(9.dp, shape, clip = false)
            .clip(shape)
            .border(1.dp, Brush.verticalGradient(edge), shape)
            .drawWithCache {
                val base = Brush.verticalGradient(fog)
                val haze =
                    Brush.linearGradient(
                        listOf(Color(0x18FFFFFF), Color.Transparent, Color(0x117FCFFF)),
                        end = Offset(size.width, size.height),
                    )
                val grain =
                    ShaderBrush(ImageShader(frostGrain, TileMode.Repeated, TileMode.Repeated))
                onDrawBehind {
                    drawRect(base)
                    drawRect(haze)
                    drawRect(grain)
                }
            }
    ) {
        content()
    }
}

/** Shared icon-over-label content for every bottom action. */
@Composable
internal fun OfflineBadge() {
    val colors = MaterialTheme.colorScheme
    Surface(color = colors.errorContainer, contentColor = colors.onErrorContainer, shape = Pill) {
        Text(
            ui("Çevrimdışı"),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

@Composable
internal fun DockLabel(icon: String, label: String, color: Color = LocalContentColor.current) {
    val layout = LocalAppLayout.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(icon, color)
        Spacer(Modifier.height(4.dp))
        Text(
            ui(label),
            color = color,
            fontSize = layout.label,
            lineHeight = layout.labelLine,
            fontWeight = FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2,
        )
    }
}

@Composable
internal fun DockButton(
    icon: String,
    label: String,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    val Ink = MaterialTheme.colorScheme.onBackground
    val Accent = MaterialTheme.colorScheme.primary
    val interaction =
        remember(icon, label) { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val layout = LocalAppLayout.current
    Column(
        modifier
            .then(LocalDockSlotWidth.current?.let { Modifier.width(it) } ?: Modifier)
            .height(layout.actionHeight)
            .widthIn(min = 48.dp)
            .clip(Pill)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = action,
            )
            .semantics {
                contentDescription = label
                this.selected = selected
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val color = (if (selected) Accent else Ink).copy(alpha = if (enabled) 1f else .38f)
        DockLabel(icon, label, color)
    }
}

@Composable
internal fun Entry(
    title: String,
    sub: String,
    icon: String,
    trailing: @Composable () -> Unit = { Glyph("next") },
    action: () -> Unit,
) {
    val Accent = MaterialTheme.colorScheme.primary
    val Muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 57.dp)
            .clickable(onClick = action)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, Accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            if (sub.isNotEmpty())
                Text(sub, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        trailing()
    }
}
