package com.aitts.v2.ui.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aitts.v2.model.AcousticMapper
import com.aitts.v2.model.ProviderDescriptorRegistry
import com.aitts.v2.model.TtsProviderConfig
import com.aitts.v2.reader.AudiobookExportState
import com.aitts.v2.reader.ReaderTtsState
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.model.ReaderTtsChunkMode
import com.aitts.v2.ui.theme.InkPaperCard

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReaderTtsSheet(
    activeProvider: TtsProviderConfig,
    providers: List<TtsProviderConfig>,
    readerSettings: ReaderSettings,
    ttsState: ReaderTtsState,
    isSessionForBook: Boolean,
    savedBookmarkLabel: String?,
    sleepActive: Boolean,
    sleepRemainingSec: Int,
    floatingSubtitleEnabled: Boolean,
    exportState: AudiobookExportState = AudiobookExportState(),
    onSelectProvider: (String) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onPitchChange: (Float) -> Unit,
    onSetSleepTimer: (Int) -> Unit,
    onToggleSubtitle: (Boolean) -> Unit,
    onUpdateReaderSettings: ((ReaderSettings) -> ReaderSettings) -> Unit,
    onPrevChunk: () -> Unit,
    onTogglePause: () -> Unit,
    onNextChunk: () -> Unit,
    onResumeBookmark: () -> Unit,
    onExportChapterAudio: () -> Unit = {},
    onCancelExportAudio: () -> Unit = {},
    onStopTts: () -> Unit,
    onDismiss: () -> Unit
) {
    val descriptor = remember(activeProvider.type) { ProviderDescriptorRegistry.descriptorFor(activeProvider.type) }
    val acoustic = descriptor.acousticSpec
    val speedRange = acoustic.speedSliderRange
    val showPitch = AcousticMapper.supportsNativePitch(activeProvider.type, activeProvider.voiceId)

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("听书控制台", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                text = "支持 EPUB 划词“从此朗读”或长按起读；更改引擎、语速与分块设置后将自动丢弃旧预取并对下一块即时生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            InkPaperCard(padding = 14.dp) {
                Text("切换发声引擎", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    providers.filter { it.enabled }.forEach { item ->
                        FilterChip(
                            selected = item.id == activeProvider.id,
                            onClick = { onSelectProvider(item.id) },
                            label = { Text(item.name) }
                        )
                    }
                }
            }

            InkPaperCard(padding = 14.dp) {
                Text("语速 ${"%.2f".format(activeProvider.speed)}×", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = activeProvider.speed.coerceIn(speedRange.start, speedRange.endInclusive),
                    onValueChange = onSpeedChange, valueRange = speedRange
                )
                Text(
                    acoustic.speedModeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (showPitch) {
                    acoustic.pitchRange?.let { pr ->
                        val safePitch = activeProvider.pitch.coerceIn(pr.start, pr.endInclusive)
                        Text("音调 ${"%.2f".format(safePitch)}", style = MaterialTheme.typography.labelMedium)
                        Slider(value = safePitch, onValueChange = onPitchChange, valueRange = pr)
                    }
                }
            }

            TtsChunkingCard(readerSettings = readerSettings, onUpdateReaderSettings = onUpdateReaderSettings)

            TtsDialogueAndExportCard(
                activeProvider = activeProvider,
                providers = providers,
                readerSettings = readerSettings,
                exportState = exportState,
                onUpdateReaderSettings = onUpdateReaderSettings,
                onExportChapterAudio = onExportChapterAudio,
                onCancelExportAudio = onCancelExportAudio
            )

            InkPaperCard(padding = 14.dp) {
                Text(
                    text = if (sleepActive) "睡眠定时 (${sleepRemainingSec / 60}m${sleepRemainingSec % 60}s)" else "睡眠定时",
                    style = MaterialTheme.typography.labelMedium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "关闭", 15 to "15分", 30 to "30分", 60 to "60分").forEach { (mins, label) ->
                        FilterChip(selected = (mins == 0 && !sleepActive), onClick = { onSetSleepTimer(mins) }, label = { Text(label) })
                    }
                }
                TtsToggleLine("听书自动滚屏/翻页高亮", readerSettings.autoScrollOnTts) { on ->
                    onUpdateReaderSettings { it.copy(autoScrollOnTts = on) }
                }
                TtsToggleLine("章节结束自动跨章预加载连播", readerSettings.autoNextChapterOnTts) { on ->
                    onUpdateReaderSettings { it.copy(autoNextChapterOnTts = on) }
                }
                TtsToggleLine("悬浮实时字幕", floatingSubtitleEnabled, onToggleSubtitle)
            }

            if (isSessionForBook) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onPrevChunk, enabled = ttsState.canSkipPrev, modifier = Modifier.weight(1f)) { Text("上一句") }
                    Button(onClick = onTogglePause, modifier = Modifier.weight(1f)) {
                        Text(if (ttsState.isPaused) "继续" else "暂停")
                    }
                    OutlinedButton(onClick = onNextChunk, enabled = ttsState.canSkipNext, modifier = Modifier.weight(1f)) { Text("下一句") }
                }
                OutlinedButton(onClick = onStopTts, modifier = Modifier.fillMaxWidth()) { Text("停止当前听书") }
            } else if (!savedBookmarkLabel.isNullOrBlank()) {
                Button(onClick = onResumeBookmark, modifier = Modifier.fillMaxWidth()) {
                    Text("继续上次听书 ($savedBookmarkLabel)")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TtsChunkingCard(
    readerSettings: ReaderSettings,
    onUpdateReaderSettings: ((ReaderSettings) -> ReaderSettings) -> Unit
) {
    InkPaperCard(padding = 14.dp) {
        Text("文本分块与无缝预加载", style = MaterialTheme.typography.labelMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ReaderTtsChunkMode.entries.forEach { mode ->
                FilterChip(
                    selected = readerSettings.ttsChunkMode == mode,
                    onClick = { onUpdateReaderSettings { it.copy(ttsChunkMode = mode) } },
                    label = { Text(mode.displayName) }
                )
            }
        }
        Text(
            text = readerSettings.ttsChunkMode.description,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        StepperSliderRow(
            label = "单块目标字数",
            valueText = "${readerSettings.ttsTargetChunkChars} 字",
            value = readerSettings.ttsTargetChunkChars.toFloat(),
            valueRange = 80f..600f,
            step = 20f,
            onValueChange = { v ->
                val snapped = snapStep(v, 20f).toInt().coerceIn(80, 600)
                onUpdateReaderSettings { it.copy(ttsTargetChunkChars = snapped) }
            }
        )
        Text("后台预解码缓冲深度", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (count in 1..4) {
                FilterChip(
                    selected = readerSettings.ttsPreloadCount == count,
                    onClick = { onUpdateReaderSettings { it.copy(ttsPreloadCount = count) } },
                    label = { Text("$count 块") }
                )
            }
        }
        TtsToggleLine("轻小说注音智能朗读 (<ruby> 符号读注释)", readerSettings.ttsSmartRubyReading) { on ->
            onUpdateReaderSettings { it.copy(ttsSmartRubyReading = on) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TtsDialogueAndExportCard(
    activeProvider: TtsProviderConfig,
    providers: List<TtsProviderConfig>,
    readerSettings: ReaderSettings,
    exportState: AudiobookExportState,
    onUpdateReaderSettings: ((ReaderSettings) -> ReaderSettings) -> Unit,
    onExportChapterAudio: () -> Unit,
    onCancelExportAudio: () -> Unit
) {
    val enabledProviders = providers.filter { it.enabled }
    InkPaperCard(padding = 14.dp) {
        Text("对话分声线与章节导出", style = MaterialTheme.typography.labelMedium)
        TtsToggleLine("旁白 / 对话分声线朗读 (「」/“”)", readerSettings.ttsDialogueSplitEnabled) { on ->
            onUpdateReaderSettings { it.copy(ttsDialogueSplitEnabled = on) }
        }
        if (readerSettings.ttsDialogueSplitEnabled) {
            Text(
                "旁白固定使用上方主引擎 (${activeProvider.name})；请选择引号内对白使用的声线：",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                enabledProviders.forEach { item ->
                    FilterChip(
                        selected = item.id == readerSettings.ttsDialogueProviderId,
                        onClick = { onUpdateReaderSettings { it.copy(ttsDialogueProviderId = item.id) } },
                        label = { Text(if (item.id == activeProvider.id) "${item.name} (同主声线)" else item.name) }
                    )
                }
            }
        }
        if (exportState.isExporting) {
            Text(
                exportState.statusLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
            if (exportState.totalChunks > 0) {
                LinearProgressIndicator(
                    progress = { (exportState.completedChunks.toFloat() / exportState.totalChunks).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(onClick = onCancelExportAudio, modifier = Modifier.fillMaxWidth()) {
                Text("取消章节音频导出")
            }
        } else {
            OutlinedButton(onClick = onExportChapterAudio, modifier = Modifier.fillMaxWidth()) {
                Text("导出当前章为有声书 (WAV 至 Downloads/AI-TTS)")
            }
        }
    }
}

@Composable
private fun TtsToggleLine(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
