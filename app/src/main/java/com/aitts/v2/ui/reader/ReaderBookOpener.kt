package com.aitts.v2.ui.reader

import com.aitts.v2.di.AppContainer
import com.aitts.v2.reader.BookImportSupport
import com.aitts.v2.reader.model.BookFormat
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.BookRecord
import com.aitts.v2.reader.model.ChapterRef
import com.aitts.v2.reader.parser.BookFormatRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication

internal sealed interface ReaderOpenOutcome {
    data class Readium(
        val record: BookRecord,
        val index: BookIndex,
        val publication: Publication,
        val initialLocator: Locator?,
        val toc: List<ChapterRef>,
        val initialTitle: String
    ) : ReaderOpenOutcome

    data class Pdf(
        val record: BookRecord,
        val index: BookIndex,
        val initialPage: Int
    ) : ReaderOpenOutcome

    data class Native(
        val record: BookRecord,
        val index: BookIndex,
        val startChapter: Int,
        val startBlock: Int,
        val startCharOffset: Int,
        val fallbackNotice: String? = null
    ) : ReaderOpenOutcome

    data class Failure(val message: String) : ReaderOpenOutcome
}

/**
 * Coordinates opening EPUB (with lazy legacy encoding repair), PDF, and native text/comic books
 * cleanly outside [ReaderViewModel].
 */
internal object ReaderBookOpener {

    suspend fun open(container: AppContainer, bookId: String): ReaderOpenOutcome {
        val record = container.bookLibrary.getBook(bookId)
            ?: return ReaderOpenOutcome.Failure("书籍不存在或已被删除")
        val bookFile = container.bookLibrary.bookFile(record)
        val bookDir = container.bookLibrary.bookDir(bookId)

        if (record.format == BookFormat.PDF) {
            val idx = withContext(Dispatchers.IO) {
                val cached = container.bookLibrary.loadBookIndex(bookId)
                if (cached != null && cached.chapters.size > 1) cached
                else BookImportSupport.indexPdfAndSaveCover(bookFile, record.title, bookDir).first
                    .also { container.bookLibrary.saveBookIndex(bookId, it) }
            }
            val startPage = record.progress.chapterIndex.coerceIn(0, (idx.chapters.size - 1).coerceAtLeast(0))
            return ReaderOpenOutcome.Pdf(record, idx, startPage)
        }

        val epubRewritten = if (record.format == BookFormat.EPUB) {
            withContext(Dispatchers.IO) { BookImportSupport.ensureEpubNormalizedOnOpen(bookDir, bookFile) }
        } else {
            false
        }

        val loadedIndex = withContext(Dispatchers.IO) {
            val cached = if (epubRewritten) null else container.bookLibrary.loadBookIndex(bookId)
            cached ?: BookFormatRegistry.parserFor(record.format)
                .indexBook(bookFile, record.title)
                .also { container.bookLibrary.saveBookIndex(bookId, it) }
        }

        if (record.format == BookFormat.EPUB) {
            val openRes = container.readiumEngine.openPublication(bookFile)
            openRes.onSuccess { pub ->
                val toc = container.readiumEngine.extractTocItems(pub).map {
                    ChapterRef(it.index, it.title, it.locatorJson, depth = it.depth)
                }
                val savedLoc = container.readiumEngine.parseLocator(record.progress.locatorJson)
                    ?: container.readiumEngine.locatorFromChapter(pub, record.progress.chapterIndex)
                val initTitle = toc.firstOrNull { it.index == record.progress.chapterIndex }?.title
                    ?: loadedIndex.chapters.getOrNull(record.progress.chapterIndex)?.title
                    ?: toc.firstOrNull()?.title
                    ?: record.title
                return ReaderOpenOutcome.Readium(record, loadedIndex, pub, savedLoc, toc, initTitle)
            }.onFailure { err ->
                val startChap = record.progress.chapterIndex.coerceIn(0, (loadedIndex.chapters.size - 1).coerceAtLeast(0))
                return ReaderOpenOutcome.Native(
                    record, loadedIndex, startChap, record.progress.blockIndex, record.progress.charOffset,
                    fallbackNotice = "已回退兼容模式: ${err.message}"
                )
            }
        }

        val startChap = record.progress.chapterIndex.coerceIn(0, (loadedIndex.chapters.size - 1).coerceAtLeast(0))
        return ReaderOpenOutcome.Native(record, loadedIndex, startChap, record.progress.blockIndex, record.progress.charOffset)
    }

    suspend fun reindex(container: AppContainer, bookId: String, record: BookRecord): BookIndex = withContext(Dispatchers.IO) {
        val file = container.bookLibrary.bookFile(record)
        val dir = container.bookLibrary.bookDir(bookId)
        val fresh = if (record.format == BookFormat.PDF) {
            BookImportSupport.indexPdfAndSaveCover(file, record.title, dir).first
        } else {
            BookFormatRegistry.parserFor(record.format).indexBook(file, record.title)
        }
        fresh.also { container.bookLibrary.saveBookIndex(bookId, it) }
    }

    fun applyImmediateState(container: AppContainer, outcome: ReaderOpenOutcome, prev: ReaderUiState): ReaderUiState =
        when (outcome) {
            is ReaderOpenOutcome.Failure -> prev.copy(isLoading = false, errorMessage = outcome.message)
            is ReaderOpenOutcome.Pdf -> {
                val total = outcome.index.chapters.size.coerceAtLeast(1)
                val file = container.bookLibrary.bookFile(outcome.record)
                prev.copy(
                    book = outcome.record, bookFile = file, index = outcome.index, currentChapterIndex = outcome.initialPage,
                    currentChapterTitle = "第 ${outcome.initialPage + 1} 页", pendingScrollBlockIndex = outcome.initialPage,
                    currentProgression = ((outcome.initialPage + 1).toFloat() / total).coerceIn(0f, 1f), isLoading = false
                )
            }
            is ReaderOpenOutcome.Readium -> {
                val imgs = container.bookImageExporter.listBookImages(outcome.record, outcome.publication)
                prev.copy(
                    book = outcome.record, index = outcome.index, readiumPublication = outcome.publication,
                    readiumInitialLocator = outcome.initialLocator, readiumToc = outcome.toc, bookImages = imgs,
                    currentChapterIndex = outcome.record.progress.chapterIndex, currentChapterTitle = outcome.initialTitle,
                    currentLocatorJson = outcome.initialLocator?.toJSON()?.toString().orEmpty(),
                    currentProgression = outcome.record.progress.totalProgression, isLoading = false
                )
            }
            is ReaderOpenOutcome.Native -> {
                val imgs = container.bookImageExporter.listBookImages(outcome.record, null)
                prev.copy(book = outcome.record, index = outcome.index, bookImages = imgs)
            }
        }
}
