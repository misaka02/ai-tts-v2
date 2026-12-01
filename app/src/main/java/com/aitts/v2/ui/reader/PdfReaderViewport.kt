package com.aitts.v2.ui.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.aitts.v2.reader.model.ReaderPageAnimation
import com.aitts.v2.reader.model.ReaderReadingMode
import com.aitts.v2.reader.model.ReaderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private class PdfRenderSession(file: File) {
    private val mutex = Mutex()
    private val cache = LruCache<Int, Bitmap>(4)
    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    var pageCount: Int = 0
        private set

    init {
        runCatching {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            val r = PdfRenderer(fd)
            pfd = fd
            renderer = r
            pageCount = r.pageCount
        }
    }

    suspend fun renderPage(index: Int, targetWidthPx: Int): Bitmap? {
        cache.get(index)?.let { if (!it.isRecycled) return it }
        return withContext(Dispatchers.IO) {
            mutex.withLock {
                cache.get(index)?.let { if (!it.isRecycled) return@withLock it }
                val r = renderer ?: return@withLock null
                if (index !in 0 until pageCount) return@withLock null
                runCatching {
                    r.openPage(index).use { page ->
                        val w = targetWidthPx.coerceIn(360, 1800)
                        val h = ((w.toFloat() / page.width.coerceAtLeast(1)) * page.height.coerceAtLeast(1))
                            .toInt().coerceIn(360, 3200)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        cache.put(index, bmp)
                        bmp
                    }
                }.getOrNull()
            }
        }
    }

    fun close() {
        runCatching { renderer?.close() }
        runCatching { pfd?.close() }
        renderer = null
        pfd = null
        cache.evictAll()
    }
}

/**
 * Native Android `PdfRenderer` Compose viewport supporting horizontal paged reading,
 * vertical continuous scroll, pinch-to-zoom, tap zones, volume-key paging, and eye-care filters.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PdfReaderViewport(
    bookFile: File,
    initialPageIndex: Int,
    pendingJumpPageIndex: Int?,
    readerSettings: ReaderSettings,
    colors: ResolvedReaderColors,
    showChrome: Boolean,
    pageTurnEvents: Flow<Int>,
    onConsumedJump: () -> Unit,
    onPageChanged: (pageIndex: Int, totalPages: Int) -> Unit,
    onTapCenter: () -> Unit
) {
    val stableSysPad = rememberStableSystemBarPadding()
    val density = LocalDensity.current
    val widthDp = LocalConfiguration.current.screenWidthDp
    val renderWidthPx = remember(widthDp, density) { with(density) { (widthDp.dp.toPx() * 1.35f).toInt().coerceIn(720, 1600) } }
    val session = remember(bookFile.absolutePath) { PdfRenderSession(bookFile) }
    DisposableEffect(session) { onDispose { session.close() } }

    val pageCount = session.pageCount.coerceAtLeast(1)
    val startPage = initialPageIndex.coerceIn(0, pageCount - 1)
    val imgFilter = remember(readerSettings.nightImageFilter) { resolveImageColorFilter(readerSettings.nightImageFilter) }

    if (session.pageCount <= 0) {
        Box(modifier = Modifier.fillMaxSize().background(colors.background), contentAlignment = Alignment.Center) {
            Text("无法解析该 PDF 文件页面（可能已损坏或受密码保护）", color = colors.text)
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).padding(stableSysPad)) {
        if (readerSettings.readingMode == ReaderReadingMode.PAGED) {
            val pagerState = rememberPagerState(initialPage = startPage, pageCount = { pageCount })
            val scope = rememberCoroutineScope()
            var activePage by remember { mutableStateOf(startPage) }

            LaunchedEffect(pendingJumpPageIndex) {
                val target = pendingJumpPageIndex ?: return@LaunchedEffect
                pagerState.scrollToPage(target.coerceIn(0, pageCount - 1))
                onConsumedJump()
            }
            LaunchedEffect(pagerState) {
                snapshotFlow { pagerState.settledPage }.distinctUntilChanged().collect { p ->
                    activePage = p
                    onPageChanged(p, pageCount)
                }
            }
            LaunchedEffect(pageTurnEvents, pageCount) {
                pageTurnEvents.collect { delta ->
                    val next = (pagerState.currentPage + delta).coerceIn(0, pageCount - 1)
                    if (next != pagerState.currentPage) {
                        if (readerSettings.pageAnimation == ReaderPageAnimation.SLIDE) pagerState.animateScrollToPage(next)
                        else pagerState.scrollToPage(next)
                    }
                }
            }

            if (readerSettings.showHeaderBar) {
                ReaderMiniHeaderBar("第 ${activePage + 1} 页", readerSettings.horizontalPaddingDp, colors.secondaryText)
            }
            HorizontalPager(state = pagerState, modifier = Modifier.fillMaxWidth().weight(1f)) { idx ->
                PdfZoomablePage(
                    session = session,
                    pageIndex = idx,
                    renderWidthPx = renderWidthPx,
                    colorFilter = imgFilter,
                    onTapZone = { fx, fy ->
                        handleTapZone(
                            mode = readerSettings.tapZoneMode,
                            fractionX = fx,
                            fractionY = fy,
                            showChrome = showChrome,
                            turnPage = { d ->
                                val next = (pagerState.currentPage + d).coerceIn(0, pageCount - 1)
                                scope.launch {
                                    if (readerSettings.pageAnimation == ReaderPageAnimation.SLIDE) pagerState.animateScrollToPage(next)
                                    else pagerState.scrollToPage(next)
                                }
                            },
                            onCenter = onTapCenter
                        )
                    }
                )
            }
            if (readerSettings.showFooterBar) {
                val pct = (((activePage + 1).toFloat() / pageCount) * 100f).toInt().coerceIn(0, 100)
                ReaderMiniFooterBar(
                    leftLabel = "第 ${activePage + 1}/$pageCount 页",
                    rightLabel = "PDF $pct%",
                    showBatteryTime = readerSettings.showBatteryTime,
                    horizontalPaddingDp = readerSettings.horizontalPaddingDp,
                    textColor = colors.secondaryText,
                    accentColor = colors.accent
                )
            }
        } else {
            val listState = rememberLazyListState(initialFirstVisibleItemIndex = startPage)
            var activePage by remember { mutableStateOf(startPage) }
            LaunchedEffect(pendingJumpPageIndex) {
                val target = pendingJumpPageIndex ?: return@LaunchedEffect
                listState.scrollToItem(target.coerceIn(0, pageCount - 1))
                onConsumedJump()
            }
            LaunchedEffect(listState) {
                snapshotFlow { listState.firstVisibleItemIndex }.distinctUntilChanged().collect { p ->
                    activePage = p
                    onPageChanged(p, pageCount)
                }
            }
            if (readerSettings.showHeaderBar) {
                ReaderMiniHeaderBar("第 ${activePage + 1} 页", readerSettings.horizontalPaddingDp, colors.secondaryText)
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(vertical = 8.dp, horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(pageCount, key = { it }) { idx ->
                    PdfZoomablePage(
                        session = session,
                        pageIndex = idx,
                        renderWidthPx = renderWidthPx,
                        colorFilter = imgFilter,
                        onTapZone = { _, _ -> onTapCenter() }
                    )
                }
            }
            if (readerSettings.showFooterBar) {
                val pct = (((activePage + 1).toFloat() / pageCount) * 100f).toInt().coerceIn(0, 100)
                ReaderMiniFooterBar(
                    leftLabel = "第 ${activePage + 1}/$pageCount 页",
                    rightLabel = "PDF $pct%",
                    showBatteryTime = readerSettings.showBatteryTime,
                    horizontalPaddingDp = readerSettings.horizontalPaddingDp,
                    textColor = colors.secondaryText,
                    accentColor = colors.accent
                )
            }
        }
    }
}

@Composable
private fun PdfZoomablePage(
    session: PdfRenderSession,
    pageIndex: Int,
    renderWidthPx: Int,
    colorFilter: ColorFilter?,
    onTapZone: (Float, Float) -> Unit
) {
    var bmp by remember(session, pageIndex) { mutableStateOf<Bitmap?>(null) }
    var scale by remember(pageIndex) { mutableFloatStateOf(1f) }
    var offset by remember(pageIndex) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(session, pageIndex, renderWidthPx) {
        bmp = session.renderPage(pageIndex, renderWidthPx)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(pageIndex) {
                detectTapGestures(
                    onDoubleTap = {
                        scale = if (scale > 1.2f) 1f else 2f
                        if (scale == 1f) offset = Offset.Zero
                    },
                    onTap = { pos ->
                        val fx = if (size.width > 0) pos.x / size.width else 0.5f
                        val fy = if (size.height > 0) pos.y / size.height else 0.5f
                        onTapZone(fx, fy)
                    }
                )
            }
            .pointerInput(pageIndex, scale > 1.02f) {
                if (scale > 1.02f) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 3f)
                        scale = nextScale
                        offset = if (nextScale <= 1.02f) Offset.Zero else offset + pan
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val loaded = bmp
        if (loaded == null) {
            CircularProgressIndicator()
        } else {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = "第 ${pageIndex + 1} 页",
                contentScale = ContentScale.Fit,
                colorFilter = colorFilter,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y
                    )
            )
        }
    }
}
