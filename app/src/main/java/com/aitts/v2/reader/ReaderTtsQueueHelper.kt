package com.aitts.v2.reader

import com.aitts.v2.audio.StreamingAudioTrackPlayer
import com.aitts.v2.engine.audio.AudioEnhancer
import com.aitts.v2.engine.synthesis.SynthesisInput
import com.aitts.v2.engine.synthesis.SynthesisOrchestrator
import com.aitts.v2.engine.synthesis.SynthesisSink
import com.aitts.v2.model.GlobalSettings
import com.aitts.v2.model.ProviderCredentials
import com.aitts.v2.model.ReplacementRule
import com.aitts.v2.model.SentenceSegment
import com.aitts.v2.model.TtsProviderConfig
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.parser.BookFormatParser
import com.aitts.v2.reader.parser.EpubBookParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class SavedTtsBookmark(
    val bookId: String,
    val chapterIndex: Int,
    val blockIndex: Int,
    val chapterTitle: String = "",
    val updatedAt: Long = 0L
)

/**
 * Pure queue-pruning and atomic TTS bookmark persistence helpers extracted from
 * [ReaderTtsController] to keep queue memory bounded across long audiobook sessions.
 */
object ReaderTtsQueueHelper {

    const val DEFAULT_REWIND_WINDOW = 20

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun <T, V> prunePlayedQueue(
        queue: MutableList<T>,
        cursor: Int,
        prefetched: MutableMap<Int, Deferred<V>>,
        rewindWindow: Int = DEFAULT_REWIND_WINDOW
    ): Int {
        if (cursor <= rewindWindow || queue.isEmpty()) return cursor
        val dropCount = (cursor - rewindWindow).coerceAtMost(queue.size)
        if (dropCount <= 0) return cursor
        queue.subList(0, dropCount).clear()

        val remapped = HashMap<Int, Deferred<V>>(prefetched.size)
        for ((idx, task) in prefetched) {
            if (idx < dropCount) {
                task.cancel()
            } else {
                remapped[idx - dropCount] = task
            }
        }
        prefetched.clear()
        prefetched.putAll(remapped)
        return (cursor - dropCount).coerceAtLeast(0)
    }

    fun buildInitialQueue(
        parser: BookFormatParser,
        bookFile: File,
        index: BookIndex,
        initialChapter: ChapterContent,
        startBlockIndex: Int,
        rs: ReaderSettings,
        rules: List<ReplacementRule>,
        gs: GlobalSettings
    ): Pair<ArrayList<BookTtsChunk>, Int> {
        val initRef = index.chapters.getOrNull(initialChapter.chapterIndex)
        val initHref = initRef?.locator.orEmpty()
        val resolvedInit = if (parser is EpubBookParser && !rs.ttsSmartRubyReading && initRef != null) {
            parser.loadChapter(bookFile, initRef, smartRubyReading = false)
        } else {
            initialChapter
        }
        val queue = ArrayList(
            ReaderTtsChunker.buildChunks(
                resolvedInit.chapterIndex, resolvedInit.title, initHref, resolvedInit.blocks,
                startBlockIndex.coerceAtLeast(0), rs.ttsChunkMode, rs.ttsTargetChunkChars, rules, gs,
                dialogueSplit = rs.ttsDialogueSplitEnabled
            )
        )
        var nextChapIdx = resolvedInit.chapterIndex + 1
        while (queue.isEmpty() && rs.autoNextChapterOnTts && nextChapIdx < index.chapters.size) {
            queue.addAll(ReaderTtsChunker.loadAndChunkChapter(parser, bookFile, index, nextChapIdx++, rs, rules, gs))
        }
        return queue to nextChapIdx
    }

    fun fillUpcomingChapters(
        queue: MutableList<BookTtsChunk>,
        minQueueSize: Int,
        parser: BookFormatParser,
        bookFile: File,
        index: BookIndex,
        nextChapterIdx: Int,
        rs: ReaderSettings,
        rules: List<ReplacementRule>,
        gs: GlobalSettings
    ): Int {
        var nextIdx = nextChapterIdx
        while (rs.autoNextChapterOnTts && queue.size <= minQueueSize && nextIdx < index.chapters.size) {
            queue.addAll(ReaderTtsChunker.loadAndChunkChapter(parser, bookFile, index, nextIdx++, rs, rules, gs))
        }
        return nextIdx
    }

    fun resolveChunkProvider(
        chunk: BookTtsChunk,
        activeProvider: TtsProviderConfig,
        allProviders: List<TtsProviderConfig>,
        rs: ReaderSettings
    ): TtsProviderConfig {
        if (!rs.ttsDialogueSplitEnabled || !chunk.isDialogue) return activeProvider
        val dialogueId = rs.ttsDialogueProviderId.trim()
        if (dialogueId.isEmpty() || dialogueId == activeProvider.id) return activeProvider
        return allProviders.firstOrNull { it.id == dialogueId && it.enabled } ?: activeProvider
    }

    fun enqueueLookahead(
        workScope: CoroutineScope,
        queue: List<BookTtsChunk>,
        cursor: Int,
        lookahead: Int,
        prefetched: MutableMap<Int, Deferred<Result<ByteArray>>>,
        orchestrator: SynthesisOrchestrator,
        provider: TtsProviderConfig,
        allProviders: List<TtsProviderConfig>,
        readerSettings: ReaderSettings,
        input: SynthesisInput,
        sessionId: String,
        targetRate: Int
    ) {
        val end = minOf(cursor + 1 + lookahead, queue.size)
        for (k in (cursor + 1) until end) {
            if (!prefetched.containsKey(k)) {
                val targetProvider = resolveChunkProvider(queue[k], provider, allProviders, readerSettings)
                val creds = ReaderTtsChunker.rotateCredentials(input.credentialsLookup(targetProvider.id), k)
                prefetched[k] = workScope.async {
                    orchestrator.synthesizeSegmentPcm(queue[k].text, targetProvider, creds, input, sessionId, targetRate)
                }
            }
        }
    }

    suspend fun playSingleChunk(
        chunk: BookTtsChunk,
        provider: TtsProviderConfig,
        creds: ProviderCredentials,
        input: SynthesisInput,
        gain: Float,
        sessionId: String,
        prefetchedPcm: Deferred<Result<ByteArray>>?,
        orchestrator: SynthesisOrchestrator,
        player: StreamingAudioTrackPlayer,
        isGenerationAlive: () -> Boolean,
        onAudioStarted: () -> Unit
    ) {
        currentCoroutineContext().ensureActive()
        if (!isGenerationAlive()) return
        if (prefetchedPcm != null) {
            val rawPcm = prefetchedPcm.await().getOrElse { throw it }
            onAudioStarted()
            emitPcmChunked(rawPcm, gain, player, isGenerationAlive)
            return
        }
        var streamError: Throwable? = null
        val scopeCtx = currentCoroutineContext()
        val sink = object : SynthesisSink {
            override fun onStart(sampleRate: Int) = isGenerationAlive()
            override fun onPcmChunk(pcm16Bytes: ByteArray) {
                scopeCtx.ensureActive()
                if (!isGenerationAlive()) return
                onAudioStarted()
                player.writeChunk(pcm16Bytes)
            }
            override fun onDone() = Unit
            override fun onError(error: Throwable) { streamError = error }
        }
        orchestrator.streamSegmentToSink(SentenceSegment(chunk.text, chunk.blockIndex), provider, creds, input, gain, sessionId, sink)
        streamError?.let { throw it }
    }

    suspend fun emitPcmChunked(
        rawPcm: ByteArray,
        gain: Float,
        player: StreamingAudioTrackPlayer,
        isGenerationAlive: () -> Boolean
    ) {
        if (!isGenerationAlive() || rawPcm.isEmpty()) return
        val finalPcm = if (gain < 0.999f) AudioEnhancer().processPcm(rawPcm, 1, gain, trimSilence = false) else rawPcm
        var off = 0
        while (off < finalPcm.size && isGenerationAlive()) {
            currentCoroutineContext().ensureActive()
            val len = minOf(2048, finalPcm.size - off)
            player.writeChunk(finalPcm.copyOfRange(off, off + len))
            off += len
        }
    }

    fun syncConfigChange(
        lastChunkSig: String,
        chunkSig: String,
        lastFp: String,
        fp: String,
        prefetched: MutableMap<Int, Deferred<Result<ByteArray>>>,
        queue: MutableList<BookTtsChunk>,
        cursor: Int,
        parser: BookFormatParser,
        bookFile: File,
        index: BookIndex,
        nextChapIdx: Int,
        rs: ReaderSettings,
        rules: List<ReplacementRule>,
        gs: GlobalSettings
    ): Int {
        var resolvedNext = nextChapIdx
        if (lastChunkSig.isNotEmpty() && lastChunkSig != chunkSig && cursor > 0) {
            prefetched.values.forEach { it.cancel() }; prefetched.clear()
            resolvedNext = ReaderTtsChunker.rebuildRemainingChapterQueue(queue, cursor - 1, parser, bookFile, index, rs, rules, gs)
        }
        if (lastFp.isNotEmpty() && lastFp != fp) {
            prefetched.values.forEach { it.cancel() }; prefetched.clear()
        }
        return resolvedNext
    }

    suspend fun advanceCursorAfterChunk(
        isGenerationAlive: () -> Boolean,
        pausedFlow: StateFlow<Boolean>,
        pendingSkipDelta: AtomicInteger,
        player: StreamingAudioTrackPlayer,
        targetRate: Int,
        queue: MutableList<BookTtsChunk>,
        cursor: Int,
        playedChapterIndex: Int,
        prefetched: MutableMap<Int, Deferred<Result<ByteArray>>>,
        parser: BookFormatParser,
        bookFile: File,
        index: BookIndex,
        nextChapIdx: Int,
        rs: ReaderSettings,
        rules: List<ReplacementRule>,
        gs: GlobalSettings
    ): Pair<Int, Int> {
        var nextChap = nextChapIdx
        val skip = pendingSkipDelta.getAndSet(0)
        if (skip != 0) {
            if (skip > 0) {
                nextChap = fillUpcomingChapters(queue, cursor + skip, parser, bookFile, index, nextChap, rs, rules, gs)
            }
            return (cursor + skip).coerceIn(0, (queue.size - 1).coerceAtLeast(0)) to nextChap
        }
        if (isGenerationAlive() && gs.sentencePauseMs > 0 && cursor + 1 < queue.size) {
            pausedFlow.first { !it }
            val silenceBytes = ((targetRate * 2) * (gs.sentencePauseMs / 1000.0)).toInt() and 0x7FFFFFFE
            if (silenceBytes > 0) player.writeChunk(ByteArray(silenceBytes))
        }
        var nextCur = cursor + 1
        if (nextCur < queue.size && queue[nextCur].chapterIndex != playedChapterIndex) {
            nextCur = prunePlayedQueue(queue, nextCur, prefetched)
        }
        return nextCur to nextChap
    }

    fun loadBookmark(file: File): SavedTtsBookmark? {
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<SavedTtsBookmark>(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveBookmark(file: File, bookmark: SavedTtsBookmark) {
        val parent = file.parentFile ?: return
        parent.mkdirs()
        val tmp = File(parent, "${file.name}.tmp")
        runCatching {
            tmp.writeText(json.encodeToString(bookmark), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { tmp.delete() }
    }

    fun clearBookmark(file: File) {
        if (file.exists()) runCatching { file.delete() }
    }
}
