package com.opencadcloud.bench

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.opencadcloud.bench.session.DocumentTab
import com.opencadcloud.bench.session.DocumentTabs

@Composable
internal fun DocumentChoice(current: String, next: String?, choose: (Boolean?) -> Unit) {
    AlertDialog(
        onDismissRequest = { choose(null) },
        title = { Text(photoLabel("Çizimi aç", "Open drawing")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                next?.let { Text(it, maxLines=2, overflow=TextOverflow.Ellipsis, fontWeight=FontWeight.SemiBold) }
                Text(photoLabel("Açık çizim", "Current drawing") + " · " + current,
                    maxLines=2, overflow=TextOverflow.Ellipsis, style=MaterialTheme.typography.bodyMedium)
                Button(onClick={ choose(true) }, modifier=Modifier.fillMaxWidth()) {
                    Text(photoLabel("Sekmede aç", "Open in tab"))
                }
                OutlinedButton(onClick={ choose(false) }, modifier=Modifier.fillMaxWidth()) {
                    Text(photoLabel("Açık DWG’yi kapat", "Close current DWG"))
                }
            }
        },
        confirmButton = { TextButton(onClick={ choose(null) }) { Text(ui("İptal")) } },
    )
}

private val lightInk = listOf(
    Color(0xFF345578), Color(0xFF336654), Color(0xFF725072), Color(0xFF835338),
    Color(0xFF386572), Color(0xFF844B59), Color(0xFF595885), Color(0xFF606538),
)
private val darkInk = listOf(
    Color(0xFFBBD4F0), Color(0xFFAFDAC6), Color(0xFFDFC0DC), Color(0xFFECC8AB),
    Color(0xFFB2D8DF), Color(0xFFECC0CA), Color(0xFFCCC8EE), Color(0xFFD4D7AC),
)
private fun documentInk(tone: Int, light: Boolean): Color {
    val palette = if (light) lightInk else darkInk
    return palette.getOrNull(tone) ?: Color.hsl((tone * 137.508f) % 360f, .24f, if (light) .32f else .81f)
}

@Composable
internal fun BoxScope.DocumentStrip(
    tabs: DocumentTabs, expanded: Boolean, expand: () -> Unit,
    select: (String) -> Unit, close: (String) -> Unit,
) {
    val current = tabs.current ?: return
    val layout = LocalAppLayout.current
    val light = MaterialTheme.colorScheme.background.luminance() > .5f
    val pair = tabs.items.size == 2
    val listHeight = if (pair) layout.dockHeight else 38.dp * minOf(3,tabs.items.size) + 6.dp
    val rowHeight = if (pair) (listHeight - 6.dp) / 2 else 38.dp
    val first = (tabs.items.indexOf(current)-1).coerceIn(0, (tabs.items.size-3).coerceAtLeast(0))
    val state = rememberLazyListState(first)
    LaunchedEffect(tabs.active, tabs.items.size) {
        val start = state.firstVisibleItemIndex
        if (tabs.items.indexOf(current) !in start..start+2 || state.firstVisibleItemScrollOffset != 0)
            state.scrollToItem(first)
    }

    @Composable fun entry(tab: DocumentTab, compact: Boolean) {
        val active = tab.key == tabs.active
        val tint = documentInk(tab.tone, light)
        val expandLabel = photoLabel("Açık çizimleri göster", "Show open drawings")
        Row(Modifier.fillMaxWidth().height(if (compact) 38.dp else rowHeight)
            .background(if (active) tint.copy(alpha=.12f) else Color.Transparent,
                RoundedCornerShape(13.dp)), verticalAlignment=Alignment.CenterVertically) {
            Row(Modifier.weight(1f).fillMaxHeight().semantics { selected = active }
                .clickable(role=Role.Button, onClickLabel=if (compact) expandLabel else null) {
                    if (compact) expand() else select(tab.key)
                }.padding(start=10.dp), verticalAlignment=Alignment.CenterVertically) {
                if (compact) {
                    Box(Modifier.size(16.dp).rotate(180f)) { Glyph("down",tint) }
                    Text(tabs.items.size.toString(), color=tint, fontSize=12.sp, fontWeight=FontWeight.Bold)
                    Spacer(Modifier.width(7.dp))
                }
                Text(tab.name, color=tint, fontSize=13.sp, lineHeight=15.sp,
                    fontWeight=if(active) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines=if (compact) 1 else 2, overflow=TextOverflow.Ellipsis)
            }
            val label = ui("Kapat") + " " + tab.name
            Box(Modifier.width(42.dp).fillMaxHeight().semantics { contentDescription=label }
                .clickable(role=Role.Button) { close(tab.key) },contentAlignment=Alignment.Center) {
                Box(Modifier.size(17.dp)) { Glyph("close",tint) }
            }
        }
    }

    BoxWithConstraints(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
        val room = (maxWidth-layout.dockWidth)/2 - layout.edge
        val beside = room >= 160.dp
        val width = if (beside) minOf(room, 248.dp) else minOf(maxWidth-layout.edge*2, 230.dp)
        Glass(Modifier.padding(start=layout.edge, bottom=if (beside) layout.dockBottom else layout.popupBottom),
            RoundedCornerShape(16.dp)) {
            AnimatedContent(
                targetState=expanded,
                contentAlignment=Alignment.BottomStart,
                transitionSpec={
                    (fadeIn(tween(160,delayMillis=60)) togetherWith fadeOut(tween(110)))
                        .using(SizeTransform { _, _ -> tween(240,easing=FastOutSlowInEasing) })
                },
                label="Drawing tabs",
            ) { open ->
                if (open) {
                    LazyColumn(state=state, userScrollEnabled=tabs.items.size > 3,
                        modifier=Modifier.width(width).height(listHeight).padding(horizontal=4.dp,vertical=3.dp)) {
                        items(tabs.items, key={ it.key }) { tab -> entry(tab, false) }
                    }
                } else {
                    Box(Modifier.width(minOf(width,198.dp)).padding(horizontal=4.dp,vertical=3.dp)) {
                        entry(current, true)
                    }
                }
            }
        }
    }
}
