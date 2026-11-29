package com.aitts.v2.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aitts.v2.reader.ReaderTtsState

@Composable
fun ReaderMiniTtsBar(
    ttsState: ReaderTtsState,
    speed: Float,
    onPrev: () -> Unit,
    onTogglePause: () -> Unit,
    onNext: () -> Unit,
    onCycleSpeed: () -> Unit,
    onOpenConsole: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Icon(
                Icons.Outlined.GraphicEq,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp).padding(start = 2.dp)
            )
            Text(
                text = ttsState.activeSentenceText.ifBlank {
                    when {
                        ttsState.isPaused -> "听书已暂停"
                        ttsState.isSynthesizing -> "准备朗读..."
                        else -> "正在听书"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 4.dp)
            )
            IconButton(onClick = onPrev, enabled = ttsState.canSkipPrev, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.SkipPrevious, contentDescription = "上一句", modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onTogglePause, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = if (ttsState.isPaused) Icons.Outlined.PlayArrow else Icons.Outlined.Pause,
                    contentDescription = if (ttsState.isPaused) "继续" else "暂停",
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onNext, enabled = ttsState.canSkipNext, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.SkipNext, contentDescription = "下一句", modifier = Modifier.size(18.dp))
            }
            TextButton(onClick = onCycleSpeed) { Text("${"%.2f".format(speed)}×") }
            IconButton(onClick = onOpenConsole, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Tune, contentDescription = "控制台", modifier = Modifier.size(17.dp))
            }
            IconButton(onClick = onStop, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Outlined.Stop, contentDescription = "停止听书", modifier = Modifier.size(18.dp))
            }
        }
    }
}
