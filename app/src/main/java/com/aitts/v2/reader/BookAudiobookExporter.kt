package com.aitts.v2.reader

import android.content.Context
import com.aitts.v2.audio.MediaStoreAudioExporter
import com.aitts.v2.data.AppPreferencesRepository
import com.aitts.v2.engine.audio.WavCodec
import com.aitts.v2.engine.synthesis.SynthesisInput
import com.aitts.v2.engine.synthesis.SynthesisOrchestrator
import com.aitts.v2.reader.model.BookRecord
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.parser.BookFormatRegistry
import com.aitts.v2.reader.parser.EpubBookParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

data class AudiobookExportState(
    val isExporting: Boolean = false,
    val completedChunks: Int = 0,
    val totalChunks: Int = 0,
    val statusLabel: String = ""
)

/**
 * Synthesizes an entire book chapter offline/batch to 24kHz PCM16, joins segments with
 * configurable sentence pauses, and exports a single WAV file via MediaStore Downloads.
 */
object BookAudiobookExporter {

    private const val TARGET_RATE = 24000
    private const val MAX_PCM_BYTES = 96 * 1024 * 1024

    suspend fun exportChapter(
        context: Context,
        record: BookRecord,
        bookFile: File,
        chapterRef: ChapterRef,
        readerSettings: ReaderSettings,
        preferences: AppPreferencesRepository,
        orchestrator: SynthesisOrchestrator,
        onProgress: (AudiobookExportState) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            onProgress(AudiobookExportState(isExporting = true, statusLabel = "正在解析章节..."))
            val chunks = loadChapterChunks(record, bookFile, chapterRef, readerSettings, preferences)
            if (chunks.isEmpty()) throw IOException("当前章节没有可朗读的文本")

            val rawPcm = synthesizeChunksToPcm(chunks, readerSettings, preferences, orchestrator, onProgress)
            ensureActive()
            onProgress(AudiobookExportState(true, chunks.size, chunks.size, "正在写入 WAV 音频..."))
            val wavBytes = WavCodec.encodeToWav(rawPcm, sampleRate = TARGET_RATE, channels = 1)
            val safePrefix = "${record.title}_${chapterRef.title}"
                .replace(Regex("[^\\p{L}\\p{Nd}_-]+"), "_")
                .trim('_')
                .take(40)
                .ifBlank { "AITTS_Chapter" }
            MediaStoreAudioExporter.exportToDownloads(
                context = context,
                audioBytes = wavBytes,
                sampleRate = TARGET_RATE,
                prefix = safePrefix
            ).getOrThrow()
        }
    }

    private fun loadChapterChunks(
        record: BookRecord,
        bookFile: File,
        chapterRef: ChapterRef,
        readerSettings: ReaderSettings,
        preferences: AppPreferencesRepository
    ): List<BookTtsChunk> {
        val parser = BookFormatRegistry.parserFor(record.format)
        val chapter = if (parser is EpubBookParser) {
            parser.loadChapter(bookFile, chapterRef, readerSettings.ttsSmartRubyReading)
        } else {
            parser.loadChapter(bookFile, chapterRef)
        }
        return ReaderTtsChunker.buildChunks(
            chapterIndex = chapter.chapterIndex,
            chapterTitle = chapter.title,
            chapterHref = chapterRef.locator,
            blocks = chapter.blocks,
            startBlockIndex = 0,
            mode = readerSettings.ttsChunkMode,
            targetChars = readerSettings.ttsTargetChunkChars,
            rules = preferences.rulesFlow.value,
            globalSettings = preferences.settingsFlow.value,
            dialogueSplit = readerSettings.ttsDialogueSplitEnabled
        )
    }

    private suspend fun synthesizeChunksToPcm(
        chunks: List<BookTtsChunk>,
        readerSettings: ReaderSettings,
        preferences: AppPreferencesRepository,
        orchestrator: SynthesisOrchestrator,
        onProgress: (AudiobookExportState) -> Unit
    ): ByteArray {
        val globalSettings = preferences.settingsFlow.value
        val activeProvider = preferences.getActiveProvider()
        val allProviders = preferences.providersFlow.value
        val input = SynthesisInput(
            rawText = "",
            settings = globalSettings,
            activeConfig = activeProvider,
            allProviders = allProviders,
            rules = preferences.rulesFlow.value,
            credentialsLookup = { preferences.getCredentials(it) }
        )
        val sessionId = "exp_${UUID.randomUUID().toString().take(6)}"
        val pcmOut = ByteArrayOutputStream()
        val silenceBytes = ((TARGET_RATE * 2) * (globalSettings.sentencePauseMs / 1000.0)).toInt() and 0x7FFFFFFE

        for ((idx, chunk) in chunks.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(AudiobookExportState(true, idx, chunks.size, "正在合成第 ${idx + 1}/${chunks.size} 段..."))
            val targetProvider = ReaderTtsQueueHelper.resolveChunkProvider(
                chunk, activeProvider, allProviders, readerSettings
            )
            val creds = ReaderTtsChunker.rotateCredentials(preferences.getCredentials(targetProvider.id), idx)
            val segPcm = orchestrator.synthesizeSegmentPcm(
                chunk.text, targetProvider, creds, input, sessionId, TARGET_RATE
            ).getOrThrow()

            if (pcmOut.size() + segPcm.size > MAX_PCM_BYTES) {
                throw IOException("章节音频超出单文件 96 MB 上限，请分段导出")
            }
            pcmOut.write(segPcm)
            if (silenceBytes > 0 && idx + 1 < chunks.size && pcmOut.size() + silenceBytes <= MAX_PCM_BYTES) {
                pcmOut.write(ByteArray(silenceBytes))
            }
        }
        return pcmOut.toByteArray()
    }
}
