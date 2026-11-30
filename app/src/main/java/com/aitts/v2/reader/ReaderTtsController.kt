package com.aitts.v2.reader

import android.content.Context
import com.aitts.v2.audio.StreamingAudioTrackPlayer
import com.aitts.v2.data.AppPreferencesRepository
import com.aitts.v2.engine.synthesis.SynthesisInput
import com.aitts.v2.engine.synthesis.SynthesisOrchestrator
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.BookRecord
import com.aitts.v2.reader.model.ChapterContent
import com.aitts.v2.reader.parser.BookFormatParser
import com.aitts.v2.reader.parser.BookFormatRegistry
import com.aitts.v2.service.FloatingSubtitleOverlay
import com.aitts.v2.service.ReaderPlaybackService
import com.aitts.v2.service.SleepTimerController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private class SkipChunkException : CancellationException("Skipped by user")

/**
 * Continuous cross-chapter book TTS controller using pre-decoded 24kHz PCM lookahead,
 * single-AudioTrack gapless transitions, pause/resume/skip transport, and foreground media playback.
 */
class ReaderTtsController(
    context: Context,
    private val orchestrator: SynthesisOrchestrator,
    private val previewPlayer: StreamingAudioTrackPlayer,
    private val preferences: AppPreferencesRepository,
    private val bookLibrary: BookLibraryRepository,
    private val sleepTimer: SleepTimerController,
    private val subtitleOverlay: FloatingSubtitleOverlay,
    private val onBeforeStart: () -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bookmarkFile = File(appContext.filesDir, "books/last_tts_session.json")

    private val _stateFlow = MutableStateFlow(ReaderTtsState())
    val stateFlow: StateFlow<ReaderTtsState> = _stateFlow.asStateFlow()

    private val _savedBookmarkFlow = MutableStateFlow(ReaderTtsQueueHelper.loadBookmark(bookmarkFile))
    val savedBookmarkFlow: StateFlow<SavedTtsBookmark?> = _savedBookmarkFlow.asStateFlow()

    private val pausedFlow = MutableStateFlow(false)
    private val pendingSkipDelta = AtomicInteger(0)
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var pausedByAudioFocus = false
    @Volatile
    private var activeChunkJob: Job? = null
    private var activeJob: Job? = null
    private var activeSessionId: String? = null

    init {
        scope.launch {
            sleepTimer.expiredFlow.collect {
                if (_stateFlow.value.isSessionActive) {
                    stop()
                    _stateFlow.update { it.copy(errorMessage = "睡眠定时结束，已停止听书") }
                }
            }
        }
    }

    fun startReading(record: BookRecord, index: BookIndex, initialChapter: ChapterContent, startBlockIndex: Int) {
        onBeforeStart()
        val generation = generationCounter.incrementAndGet()
        val previousJob = stopInternal(clearBookContext = false)
        _stateFlow.value = ReaderTtsState(
            bookId = record.id,
            bookTitle = record.title,
            chapterIndex = initialChapter.chapterIndex,
            chapterTitle = initialChapter.title,
            activeBlockIndex = startBlockIndex.coerceAtLeast(0),
            isSynthesizing = true
        )
        ReaderPlaybackService.start(appContext)
        activeJob = scope.launch {
            previousJob?.cancelAndJoin()
            if (generation != generationCounter.get()) return@launch
            runContinuousQueue(generation, record, index, initialChapter, startBlockIndex)
        }
    }

    fun pause(fromAudioFocus: Boolean = false) {
        val cur = _stateFlow.value
        if (!cur.isSessionActive || cur.isPaused) return
        pausedByAudioFocus = fromAudioFocus
        pausedFlow.value = true
        previewPlayer.pause()
        _stateFlow.update {
            it.copy(isPaused = true, pausedByAudioFocus = fromAudioFocus, isPlaying = false, isSynthesizing = false)
        }
        persistBookmark(cur.bookId, cur.chapterIndex, cur.activeBlockIndex, cur.chapterTitle)
        bookLibrary.flushPendingWrites()
    }

    fun resume() {
        val cur = _stateFlow.value
        if (!cur.isSessionActive || !cur.isPaused) return
        pausedByAudioFocus = false
        pausedFlow.value = false
        previewPlayer.resume()
        _stateFlow.update { it.copy(isPaused = false, pausedByAudioFocus = false, isPlaying = true) }
    }

    fun resumeIfPausedByFocus() {
        if (pausedByAudioFocus) resume()
    }

    fun togglePauseResume() {
        if (_stateFlow.value.isPaused) resume() else pause(fromAudioFocus = false)
    }

    fun skipRelative(delta: Int) {
        if (delta == 0 || !_stateFlow.value.isSessionActive) return
        pendingSkipDelta.addAndGet(delta)
        if (_stateFlow.value.isPaused) resume()
        previewPlayer.flushBuffer()
        activeChunkJob?.cancel(SkipChunkException())
    }

    fun stop() {
        generationCounter.incrementAndGet()
        stopInternal(clearBookContext = true)
    }

    fun clearError() {
        _stateFlow.update { it.copy(errorMessage = null) }
    }

    private fun stopInternal(clearBookContext: Boolean): Job? {
        activeSessionId?.let { orchestrator.cancelSession(it) }
        activeSessionId = null
        activeChunkJob?.cancel()
        activeChunkJob = null
        pausedFlow.value = false
        pausedByAudioFocus = false
        pendingSkipDelta.set(0)
        val previous = activeJob
        previous?.cancel()
        activeJob = null
        previewPlayer.stop()
        if (clearBookContext) {
            ReaderPlaybackService.stop(appContext)
            if (preferences.settingsFlow.value.isFloatingSubtitleEnabled) subtitleOverlay.hide()
            bookLibrary.flushPendingWrites()
        }
        _stateFlow.update {
            if (clearBookContext) ReaderTtsState()
            else it.copy(isSynthesizing = false, isPlaying = false, isPaused = false, pausedByAudioFocus = false, errorMessage = null)
        }
        return previous
    }

    private suspend fun runContinuousQueue(
        generation: Long,
        record: BookRecord,
        index: BookIndex,
        initialChapter: ChapterContent,
        startBlockIndex: Int
    ) {
        val sessionId = "book_${UUID.randomUUID().toString().take(6)}"
        activeSessionId = sessionId
        val parser = BookFormatRegistry.parserFor(record.format)
        val bookFile = bookLibrary.bookFile(record)
        val (queue, nextChapIdx) = ReaderTtsQueueHelper.buildInitialQueue(
            parser, bookFile, index, initialChapter, startBlockIndex,
            bookLibrary.settingsFlow.value, preferences.rulesFlow.value, preferences.settingsFlow.value
        )
        if (queue.isEmpty()) {
            if (generation == generationCounter.get()) {
                _stateFlow.update { it.copy(isSynthesizing = false, isPlaying = false, isPaused = false) }
            }
            return
        }

        previewPlayer.ensureStreamOpen(TARGET_RATE)
        try {
            coroutineScope { runQueueLoop(this, generation, sessionId, record, index, parser, bookFile, queue, nextChapIdx) }
            if (generation == generationCounter.get()) {
                previewPlayer.finishStream()
                ReaderPlaybackService.stop(appContext)
                if (preferences.settingsFlow.value.isFloatingSubtitleEnabled) subtitleOverlay.hide()
                _stateFlow.value = ReaderTtsState()
            }
        } catch (_: CancellationException) {
            if (generation == generationCounter.get()) {
                previewPlayer.stop()
                _stateFlow.update { it.copy(isSynthesizing = false, isPlaying = false, isPaused = false) }
            }
        } catch (e: Throwable) {
            if (generation == generationCounter.get()) {
                previewPlayer.stop()
                ReaderPlaybackService.stop(appContext)
                _stateFlow.update {
                    it.copy(isSynthesizing = false, isPlaying = false, isPaused = false, errorMessage = "听书合成失败: ${e.message ?: "未知错误"}")
                }
            }
        }
    }

    private suspend fun runQueueLoop(
        workScope: CoroutineScope,
        generation: Long,
        sessionId: String,
        record: BookRecord,
        index: BookIndex,
        parser: BookFormatParser,
        bookFile: File,
        queue: ArrayList<BookTtsChunk>,
        startNextChapIdx: Int
    ) {
        val prefetched = HashMap<Int, Deferred<Result<ByteArray>>>()
        var nextChapIdx = startNextChapIdx
        var lastFingerprint = ""
        var lastChunkSig = ""
        var cursor = 0
        while (cursor < queue.size && generation == generationCounter.get()) {
            pausedFlow.first { !it }
            val liveProvider = preferences.getActiveProvider()
            val liveGlobal = preferences.settingsFlow.value
            val liveReader = bookLibrary.settingsFlow.value
            val fp = ReaderTtsChunker.configFingerprint(liveProvider, liveGlobal)
            val chunkSig = ReaderTtsChunker.chunkFingerprint(liveReader)
            nextChapIdx = ReaderTtsQueueHelper.syncConfigChange(
                lastChunkSig, chunkSig, lastFingerprint, fp, prefetched, queue, cursor,
                parser, bookFile, index, nextChapIdx, liveReader, preferences.rulesFlow.value, liveGlobal
            )
            lastFingerprint = fp; lastChunkSig = chunkSig

            val lookahead = liveReader.ttsPreloadCount.coerceIn(1, 4)
            nextChapIdx = ReaderTtsQueueHelper.fillUpcomingChapters(
                queue, cursor + lookahead + 1, parser, bookFile, index, nextChapIdx, liveReader, preferences.rulesFlow.value, liveGlobal
            )
            val allProviders = preferences.providersFlow.value
            val input = SynthesisInput(
                "", liveGlobal, liveProvider, allProviders, preferences.rulesFlow.value,
                credentialsLookup = { preferences.getCredentials(it) }, fadeGainProvider = { sleepTimer.getFadeVolumeFactor() }
            )
            ReaderTtsQueueHelper.enqueueLookahead(
                workScope, queue, cursor, lookahead, prefetched, orchestrator, liveProvider,
                allProviders, liveReader, input, sessionId, TARGET_RATE
            )

            val canNext = cursor + 1 < queue.size || (liveReader.autoNextChapterOnTts && nextChapIdx < index.chapters.size)
            val chunk = queue[cursor]
            val chunkProvider = ReaderTtsQueueHelper.resolveChunkProvider(chunk, liveProvider, allProviders, liveReader)
            onChunkStarting(record, index.chapters.size, chunk, chunkProvider.name, prefetched[cursor] == null, cursor > 0, canNext)
            coroutineScope {
                val chunkJob = launch {
                    val creds = ReaderTtsChunker.rotateCredentials(preferences.getCredentials(chunkProvider.id), cursor)
                    val gain = sleepTimer.getFadeVolumeFactor().coerceIn(0f, 1.0f)
                    ReaderTtsQueueHelper.playSingleChunk(
                        chunk, chunkProvider, creds, input, gain, sessionId, prefetched.remove(cursor),
                        orchestrator, previewPlayer, { generation == generationCounter.get() }, ::markPlayingIfNeeded
                    )
                }
                activeChunkJob = chunkJob
                try { chunkJob.join() } finally { activeChunkJob = null }
            }

            val (nextCursor, updatedChapIdx) = ReaderTtsQueueHelper.advanceCursorAfterChunk(
                { generation == generationCounter.get() }, pausedFlow, pendingSkipDelta, previewPlayer, TARGET_RATE,
                queue, cursor, chunk.chapterIndex, prefetched, parser, bookFile, index,
                nextChapIdx, liveReader, preferences.rulesFlow.value, liveGlobal
            )
            cursor = nextCursor
            nextChapIdx = updatedChapIdx
        }
    }

    private fun markPlayingIfNeeded() {
        val st = _stateFlow.value
        if (!st.isPaused && (st.isSynthesizing || !st.isPlaying)) {
            _stateFlow.update { it.copy(isSynthesizing = false, isPlaying = true) }
        }
    }

    private fun onChunkStarting(
        record: BookRecord,
        totalChapters: Int,
        chunk: BookTtsChunk,
        providerName: String,
        synthesizing: Boolean,
        canPrev: Boolean,
        canNext: Boolean
    ) {
        _stateFlow.update { cur ->
            ReaderTtsState(
                bookId = record.id, bookTitle = record.title, chapterIndex = chunk.chapterIndex,
                chapterHref = chunk.chapterHref, chapterTitle = chunk.chapterTitle,
                activeBlockIndex = chunk.blockIndex, activeSentenceText = chunk.text,
                highlightAnchor = chunk.highlightAnchor, providerName = providerName,
                isSynthesizing = synthesizing && !cur.isPlaying, isPlaying = cur.isPlaying,
                isPaused = cur.isPaused, canSkipPrev = canPrev, canSkipNext = canNext
            )
        }
        bookLibrary.updateProgress(record.id, chunk.chapterIndex, chunk.blockIndex, totalChapters)
        persistBookmark(record.id, chunk.chapterIndex, chunk.blockIndex, chunk.chapterTitle)
        if (preferences.settingsFlow.value.isFloatingSubtitleEnabled) subtitleOverlay.updateText(chunk.text)
    }

    private fun persistBookmark(bookId: String?, chapterIndex: Int, blockIndex: Int, chapterTitle: String) {
        if (bookId.isNullOrBlank()) return
        val mark = SavedTtsBookmark(bookId, chapterIndex, blockIndex.coerceAtLeast(0), chapterTitle, System.currentTimeMillis())
        _savedBookmarkFlow.value = mark
        ReaderTtsQueueHelper.saveBookmark(bookmarkFile, mark)
    }

    companion object {
        private const val TARGET_RATE = 24000
    }
}
