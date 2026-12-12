package com.opencadcloud.bench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun RecentDrawingsPanel(
    files: List<LocalDrawing>,
    onPick: () -> Unit,
    onOpen: (LocalDrawing) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (files.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(bottom = 82.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                androidx.compose.foundation.Image(
                    androidx.compose.ui.res.painterResource(R.drawable.opencadcloud_mark),
                    contentDescription = ui("OpenCadCloud logosu"),
                    modifier = Modifier.size(96.dp),
                )
                Spacer(Modifier.height(20.dp))
                TextButton(
                    onClick = onPick,
                    modifier = Modifier.height(32.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                ) {
                    Glyph("files", colors.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(ui("Cihazdan aç"))
                }
            }
        }
        return
    }
    Column(
        Modifier.fillMaxSize().padding(start = 18.dp, end = 18.dp, top = 28.dp, bottom = 82.dp)
    ) {
        Box(Modifier.fillMaxWidth().padding(bottom = 16.dp), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.Image(
                androidx.compose.ui.res.painterResource(R.drawable.opencadcloud_mark),
                contentDescription = ui("OpenCadCloud logosu"),
                modifier = Modifier.size(64.dp),
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                ui("Son açılanlar"),
                fontSize = 20.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onPick,
                modifier = Modifier.height(32.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
            ) {
                Glyph("files", colors.primary)
                Spacer(Modifier.width(7.dp))
                Text(ui("Cihazdan aç"), fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        LazyColumn(Modifier.fillMaxWidth()) {
            items(files, key = { it.file.absolutePath }) { file ->
                Row(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .clickable { onOpen(file) }
                        .padding(horizontal = 5.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph("file", colors.primary)
                    Spacer(Modifier.width(11.dp))
                    Text(
                        file.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Glyph("next", colors.onSurfaceVariant)
                }
            }
        }
    }
}
