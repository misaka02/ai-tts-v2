package com.aitts.v2.ui.reader

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.aitts.v2.di.AppContainer
import com.aitts.v2.model.GlobalSettings
import com.aitts.v2.model.TtsProviderConfig
import com.aitts.v2.reader.ReaderTtsState
import com.aitts.v2.reader.addReadingTime
import com.aitts.v2.reader.importCustomFont
import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.BookRecord
import com.aitts.v2.reader.model.ReaderSettings
import com.aitts.v2.reader.parser.BookFormatRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Locator

class ReaderViewModel(
    private val container: AppContainer,
    private val bookId: String
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReaderUiState())
    val uiState: StateFlow<ReaderUiState> = _uiState.asStateFlow()

    val readerSettingsFlow: StateFlow<ReaderSettings> = container.bookLibrary.settingsFlow
    val ttsStateFlow: StateFlow<ReaderTtsState> = container.readerTts.stateFlow
    val settingsFlow: StateFlow<GlobalSettings> = container.preferences.settingsFlow
    val providersFlow: StateFlow<List<TtsProviderConfig>> = container.preferences.providersFlow
    val activeProviderFlow: StateFlow<TtsProviderConfig> = combine(
        container.preferences.settingsFlow,
        container.preferences.providersFlow
    ) { _, _ -> container.preferences.getActiveProvider() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), container.preferences.getActiveProvider())

    val sleepActiveFlow: StateFlow<Boolean> = container.sleepTimer.isActiveFlow
    val sleepRemainingFlow: StateFlow<Int> = container.sleepTimer.remainingSecondsFlow

    private val goToLocatorChannel = Channel<Locator>(capacity = 8)
    val goToLocatorEvents = goToLocatorChannel.receiveAsFlow()
    val readiumEngine get() = container.readiumEngine
    internal val ttsSearch = ReaderTtsSearchHelper(container, bookId, viewModelScope, _uiState)
    internal val media = ReaderMediaHelper(container, viewModelScope, _uiState)
    internal val annotations = ReaderAnnotationHelper(container, bookId, viewModelScope, _uiState)

    private var lastSavedChapter = -1
    private var lastSavedBlock = -1
    private var lastSavedCharOffset = 0
    private var lastSavedTimeMs = 0L

    init {
        viewModelScope.launch {
            val outcome = ReaderBookOpener.open(container, bookId)
            _uiState.update { ReaderBookOpener.applyImmediateState(container, outcome, it) }
            when (outcome) {
                is ReaderOpenOutcome.Readium -> {
                    val positions = container.readiumEngine.loadPositions(outcome.publication)
                    _uiState.update { it.copy(readiumPositions = positions) }
                }
                is ReaderOpenOutcome.Native -> {
                    loadNativeChapter(outcome.record, outcome.index, outcome.startChapter, outcome.startBlock, outcome.startCharOffset)
                    outcome.fallbackNotice?.let { msg -> _uiState.update { it.copy(statusMessage = msg) } }
                }
                else -> Unit
            }
        }
        viewModelScope.launch {
            while (isActive) {
                delay(15_000L)
                if (!_uiState.value.isLoading && _uiState.value.book != null) {
                    container.bookLibrary.addReadingTime(bookId, 15_000L)
                }
            }
        }
        viewModelScope.launch {
            container.bookLibrary.booksFlow.collect { books ->
                books.firstOrNull { it.id == bookId }?.let { updated -> _uiState.update { it.copy(book = updated) } }
            }
        }
        viewModelScope.launch {
            ttsSearch.observeTtsSync(
                onReadiumChapterJump = { chapIdx, href ->
                    _uiState.value.readiumPublication?.let { pub ->
                        val loc = container.readiumEngine.locatorFromHref(pub, href)
                            ?: container.readiumEngine.locatorFromChapter(pub, chapIdx)
                        loc?.let { goToLocatorChannel.trySend(it) }
                    }
                },
                onNativeChapterLoad = { rec, idx, chapIdx, blk -> loadNativeChapter(rec, idx, chapIdx, blk) }
            )
        }
    }

    fun onReadiumLocatorChanged(chapterIdx: Int, locatorJson: String, totalProg: Float, chapterTitle: String, posIdx: Int) {
        val total = _uiState.value.readiumPublication?.readingOrder?.size ?: _uiState.value.index?.chapters?.size ?: 1
        _uiState.update {
            it.copy(
                currentChapterIndex = chapterIdx, currentChapterTitle = chapterTitle,
                currentProgression = totalProg, currentLocatorJson = locatorJson, currentPositionIndex = posIdx
            )
        }
        val now = System.currentTimeMillis()
        if (chapterIdx != lastSavedChapter || now - lastSavedTimeMs >= 1500L) {
            lastSavedChapter = chapterIdx; lastSavedTimeMs = now
            container.bookLibrary.updateReadiumProgress(bookId, chapterIdx, locatorJson, totalProg, total)
        }
    }

    fun onPdfPageChanged(pageIndex: Int, totalPages: Int) {
        val total = totalPages.coerceAtLeast(1)
        val clamped = pageIndex.coerceIn(0, total - 1)
        val prog = ((clamped + 1).toFloat() / total).coerceIn(0f, 1f)
        _uiState.update { it.copy(currentChapterIndex = clamped, currentChapterTitle = "第 ${clamped + 1} 页", currentProgression = prog) }
        val now = System.currentTimeMillis()
        if (clamped != lastSavedChapter || now - lastSavedTimeMs >= 1000L) {
            lastSavedChapter = clamped; lastSavedTimeMs = now
            container.bookLibrary.updateProgress(bookId, clamped, 0, total, 0)
        }
    }

    fun reindexBook() {
        val record = _uiState.value.book ?: return
        viewModelScope.launch {
            val fresh = ReaderBookOpener.reindex(container, bookId, record)
            _uiState.update { it.copy(index = fresh, showBookInfoDialog = false, statusMessage = "已重建目录索引 (${fresh.chapters.size} 章)") }
        }
    }

    fun goToChapter(chapterIndex: Int, targetBlockIndex: Int = 0, landOnLastPage: Boolean = false) {
        val st = _uiState.value
        val pub = st.readiumPublication
        if (pub != null) {
            val targetLoc = st.readiumToc.getOrNull(chapterIndex)?.locator?.let { container.readiumEngine.parseLocator(it) }
                ?: container.readiumEngine.locatorFromChapter(pub, chapterIndex)
            if (targetLoc != null) { goToLocatorChannel.trySend(targetLoc); _uiState.update { it.copy(activeSheet = null) } }
            return
        }
        val record = st.book ?: return
        val index = st.index ?: return
        if (chapterIndex !in index.chapters.indices) return
        if (record.format == BookFormat.PDF) {
            _uiState.update { it.copy(pendingScrollBlockIndex = chapterIndex, activeSheet = null) }
            onPdfPageChanged(chapterIndex, index.chapters.size)
            return
        }
        viewModelScope.launch {
            loadNativeChapter(record, index, chapterIndex, targetBlockIndex, 0, landOnLastPage)
            if (!landOnLastPage) {
                lastSavedChapter = chapterIndex; lastSavedBlock = targetBlockIndex; lastSavedCharOffset = 0
                lastSavedTimeMs = System.currentTimeMillis()
                container.bookLibrary.updateProgress(bookId, chapterIndex, targetBlockIndex, index.chapters.size, 0)
            } else lastSavedChapter = -1
        }
    }

    fun stepChapter(delta: Int, landOnLastPage: Boolean = false) {
        val st = _uiState.value
        val pub = st.readiumPublication
        if (pub != null) {
            val nextIdx = (st.currentChapterIndex + delta).coerceIn(0, (pub.readingOrder.size - 1).coerceAtLeast(0))
            container.readiumEngine.locatorFromChapter(pub, nextIdx)?.let { goToLocatorChannel.trySend(it) }
            return
        }
        if (st.book?.format == BookFormat.PDF) {
            goToChapter(st.currentChapterIndex + delta, 0, false)
            return
        }
        st.chapter?.chapterIndex?.let { goToChapter(it + delta, 0, landOnLastPage) }
    }

    fun seekByProgression(fraction: Float) {
        val st = _uiState.value
        val pub = st.readiumPublication
        if (pub != null) {
            container.readiumEngine.locatorForProgression(pub, st.readiumPositions, fraction.toDouble())?.let {
                val prev = st.currentLocatorJson.takeIf { j -> j.isNotBlank() }
                _uiState.update { cur -> cur.copy(jumpBackLocatorJson = prev) }
                goToLocatorChannel.trySend(it)
            }
            return
        }
        val chapters = st.index?.chapters ?: return
        if (chapters.isNotEmpty()) goToChapter((fraction.coerceIn(0f, 0.999f) * chapters.size).toInt().coerceIn(0, chapters.lastIndex), 0)
    }

    fun openFootnote(resolvedHref: String) =
        annotations.openFootnote(resolvedHref, _uiState.value.readiumPublication) { goToLocatorChannel.trySend(it) }

    fun jumpToLocatorJson(
        locatorJson: String,
        fallbackChapter: Int,
        fallbackBlock: Int,
        recordJumpBack: Boolean = false,
        clearJumpBack: Boolean = false
    ) {
        val curLoc = _uiState.value.currentLocatorJson.takeIf { it.isNotBlank() }
        val loc = if (_uiState.value.readiumPublication != null) container.readiumEngine.parseLocator(locatorJson) else null
        if (loc != null) {
            val nextBack = when {
                clearJumpBack -> null
                recordJumpBack -> curLoc
                else -> _uiState.value.jumpBackLocatorJson
            }
            _uiState.update { it.copy(activeSheet = null, jumpBackLocatorJson = nextBack) }
            goToLocatorChannel.trySend(loc)
        } else {
            goToChapter(fallbackChapter, fallbackBlock)
        }
    }

    private suspend fun loadNativeChapter(
        record: BookRecord,
        index: BookIndex,
        chapterIndex: Int,
        targetBlockIndex: Int,
        targetCharOffset: Int = 0,
        landOnLastPage: Boolean = false
    ) {
        _uiState.update { it.copy(isLoading = true, errorMessage = null) }
        val res = withContext(Dispatchers.IO) {
            runCatching {
                BookFormatRegistry.parserFor(record.format)
                    .loadChapter(container.bookLibrary.bookFile(record), index.chapters[chapterIndex])
            }
        }
        res.fold(
            onSuccess = { loaded ->
                lastSavedBlock = targetBlockIndex; lastSavedCharOffset = targetCharOffset
                val total = index.chapters.size.coerceAtLeast(1)
                _uiState.update {
                    it.copy(
                        chapter = loaded, currentChapterIndex = loaded.chapterIndex, currentChapterTitle = loaded.title,
                        currentProgression = ((loaded.chapterIndex + 1).toFloat() / total).coerceIn(0f, 1f),
                        isLoading = false, visibleBlockIndex = targetBlockIndex, pendingScrollBlockIndex = targetBlockIndex,
                        pendingScrollCharOffset = targetCharOffset, pendingLandOnLastPage = landOnLastPage, activeSheet = null
                    )
                }
            },
            onFailure = { err -> _uiState.update { it.copy(isLoading = false, errorMessage = "章节加载失败: ${err.message}") } }
        )
    }

    fun consumePendingScroll() = _uiState.update {
        it.copy(pendingScrollBlockIndex = null, pendingScrollCharOffset = 0, pendingLandOnLastPage = false)
    }

    fun onVisibleBlockChanged(blockIndex: Int, charOffset: Int = 0) {
        val chapIdx = _uiState.value.chapter?.chapterIndex ?: return
        val total = _uiState.value.index?.chapters?.size ?: 1
        _uiState.update { it.copy(visibleBlockIndex = blockIndex) }
        val now = System.currentTimeMillis()
        val changed = chapIdx != lastSavedChapter || kotlin.math.abs(blockIndex - lastSavedBlock) >= 3 ||
            (blockIndex == lastSavedBlock && charOffset != lastSavedCharOffset && now - lastSavedTimeMs >= 800L)
        if (changed || now - lastSavedTimeMs >= 2000L) {
            lastSavedChapter = chapIdx; lastSavedBlock = blockIndex; lastSavedCharOffset = charOffset; lastSavedTimeMs = now
            container.bookLibrary.updateProgress(bookId, chapIdx, blockIndex, total, charOffset)
        }
    }

    fun toggleChrome() = _uiState.update { it.copy(showChrome = !it.showChrome) }
    fun openSheet(sheet: ReaderSheet?) = _uiState.update {
        it.copy(activeSheet = sheet, showChrome = if (sheet == ReaderSheet.APPEARANCE) false else it.showChrome)
    }
    fun setDialogFlags(
        jump: Boolean? = null, info: Boolean? = null, paragraph: Pair<Int, String>? = null,
        clearPara: Boolean = false, clearFootnote: Boolean = false
    ) = _uiState.update {
        it.copy(
            showJumpDialog = jump ?: it.showJumpDialog, showBookInfoDialog = info ?: it.showBookInfoDialog,
            longPressParagraph = if (clearPara) null else (paragraph ?: it.longPressParagraph),
            activeFootnote = if (clearFootnote) null else it.activeFootnote
        )
    }

    fun controlAutoScroll(active: Boolean? = null, paused: Boolean? = null, speedDelta: Int = 0) {
        if (speedDelta != 0) updateReaderSettings { it.copy(autoScrollSpeed = (it.autoScrollSpeed + speedDelta).coerceIn(1, 10)) }
        _uiState.update {
            it.copy(
                autoScrollActive = active ?: it.autoScrollActive,
                autoScrollPaused = paused ?: it.autoScrollPaused,
                showChrome = if (active == true) false else it.showChrome
            )
        }
    }

    fun consumeStatusMessage() = _uiState.update { it.copy(statusMessage = null) }

    fun togglePlayPause() {
        val tts = container.readerTts.stateFlow.value
        if (tts.isSessionActive && tts.bookId == bookId) {
            container.readerTts.togglePauseResume()
            return
        }
        val fmt = _uiState.value.book?.format
        if (fmt == BookFormat.PDF || fmt == BookFormat.CBZ) {
            _uiState.update { it.copy(statusMessage = "当前格式（${fmt.label}）为图像/版面渲染，暂不支持语音朗读") }
            return
        }
        ttsSearch.startTtsFromBlock(_uiState.value.visibleBlockIndex)
    }

    fun updateReaderSettings(transform: (ReaderSettings) -> ReaderSettings) =
        container.bookLibrary.updateSettings(transform(container.bookLibrary.settingsFlow.value))

    fun importCustomFont(uri: Uri) = container.bookLibrary.importCustomFont(uri).fold(
        onSuccess = { path ->
            updateReaderSettings { it.copy(customFontPath = path) }
            _uiState.update { it.copy(statusMessage = "已应用自定义字体") }
        },
        onFailure = { err -> _uiState.update { it.copy(statusMessage = "字体导入失败: ${err.message}") } }
    )

    suspend fun loadBookImage(resourcePath: String) =
        _uiState.value.book?.let { container.epubImageLoader.loadBookResource(it, resourcePath) }

    override fun onCleared() {
        container.bookLibrary.flushPendingWrites(); runCatching { _uiState.value.readiumPublication?.close() }; super.onCleared()
    }

    class Factory(private val container: AppContainer, private val bookId: String) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ReaderViewModel(container, bookId) as T
    }
}
