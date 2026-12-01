@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package com.aitts.v2.ui.reader

import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import com.aitts.v2.reader.ReadiumCssOverrideInjector
import com.aitts.v2.reader.ReadiumEngine
import com.aitts.v2.reader.model.BookHighlight
import com.aitts.v2.reader.model.BookIndex
import com.aitts.v2.reader.model.ReaderPageAnimation
import com.aitts.v2.reader.model.ReaderReadingMode
import com.aitts.v2.reader.model.ReaderSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.Decoration
import org.readium.r2.navigator.epub.EpubNavigatorFactory
import org.readium.r2.navigator.epub.EpubNavigatorFragment
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.preferences.ReadingProgression
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import java.io.File

/**
 * Hosts Readium 3.0.0 `EpubNavigatorFragment` inside Compose with CSS/FontFace override injection,
 * safe center tap zones, multi-chapter footnote & image bridges, interactive highlights, and running bars.
 */
@Composable
fun ReadiumEpubViewport(
    bookId: String,
    publication: Publication,
    bookIndex: BookIndex? = null,
    readiumEngine: ReadiumEngine,
    initialLocator: Locator?,
    readerSettings: ReaderSettings,
    colors: ResolvedReaderColors,
    highlights: List<BookHighlight>,
    chapterTitle: String,
    positionIndex: Int,
    positionsTotal: Int,
    totalProgression: Float,
    showChrome: Boolean,
    isTtsActive: Boolean,
    activeTtsSentence: String,
    autoScrollActive: Boolean,
    autoScrollPaused: Boolean,
    pageTurnEvents: Flow<Int>,
    goToLocatorEvents: Flow<Locator>,
    onLocatorChanged: (chapterIdx: Int, locatorJson: String, totalProg: Float, title: String, posIdx: Int) -> Unit,
    onTapCenter: () -> Unit,
    onCreateHighlight: (quote: String, locatorJson: String, colorHex: Long, openNoteDialog: Boolean) -> Unit,
    onHighlightTapped: (highlightId: String) -> Unit,
    onImageTapped: (resourcePath: String) -> Unit,
    onFootnoteTapped: (resolvedHrefWithFragment: String) -> Unit,
    onSpeakSelection: (quote: String, locatorJson: String) -> Unit,
    onSearchSelection: (quote: String) -> Unit
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity ?: return
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val containerId = remember(bookId) { View.generateViewId() }
    val appIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val appBgArgb = MaterialTheme.colorScheme.background.toArgb()
    val appTextArgb = MaterialTheme.colorScheme.onBackground.toArgb()
    val stableSysPad = rememberStableSystemBarPadding()

    val currentSettings by rememberUpdatedState(readerSettings)
    val currentColors by rememberUpdatedState(colors)
    val currentShowChrome by rememberUpdatedState(showChrome)
    val currentTapCenter by rememberUpdatedState(onTapCenter)
    val currentLocatorCb by rememberUpdatedState(onLocatorChanged)
    val currentCreateHighlight by rememberUpdatedState(onCreateHighlight)
    val currentHighlightTap by rememberUpdatedState(onHighlightTapped)
    val currentImageTap by rememberUpdatedState(onImageTapped)
    val currentFootnoteTap by rememberUpdatedState(onFootnoteTapped)
    val currentSpeakSelection by rememberUpdatedState(onSpeakSelection)
    val currentSearchSelection by rememberUpdatedState(onSearchSelection)

    var navigatorRef by remember(bookId, publication) { mutableStateOf<EpubNavigatorFragment?>(null) }
    var containerViewRef by remember(bookId, publication) { mutableStateOf<FragmentContainerView?>(null) }
    var latestLocator by remember(bookId, publication) { mutableStateOf(initialLocator) }
    var currentHref by remember(bookId, publication) { mutableStateOf("") }
    var lastSubmittedPrefs by remember(bookId, publication) { mutableStateOf<EpubPreferences?>(null) }
    var lastTtsChapIdx by remember(bookId, publication) { mutableStateOf(-1) }
    var lastTtsProg by remember(bookId, publication) { mutableStateOf(0.0) }

    var debouncedSettings by remember { mutableStateOf(readerSettings) }
    LaunchedEffect(readerSettings) { delay(90L); debouncedSettings = readerSettings }

    val prefs = remember(debouncedSettings, appIsDark, appBgArgb, appTextArgb, publication) {
        readiumEngine.buildPreferences(debouncedSettings, appIsDark, appBgArgb, appTextArgb, publication)
    }

    suspend fun syncWebView(nav: EpubNavigatorFragment) {
        val st = currentSettings
        val cl = currentColors
        val customPath = st.customFontPath.trim()
        val hasCustom = customPath.isNotBlank() && File(customPath).isFile
        val css = ReadiumCssOverrideInjector.buildOverrideCss(st, toHexRgb(cl.text.toArgb()), toHexRgb(cl.background.toArgb()), hasCustom)
        val js = ReadiumCssOverrideInjector.buildInjectScript(css, hasCustom, customPath, st.scriptConvert.code, st.verticalText)
        runCatching { nav.evaluateJavascript(READER_INTERACTION_JS) }
        runCatching { nav.evaluateJavascript(js) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(stableSysPad)) {
        if (readerSettings.showHeaderBar) {
            ReaderMiniHeaderBar(
                chapterTitle.ifBlank { publication.metadata.title.orEmpty() },
                debouncedSettings.horizontalPaddingDp,
                colors.secondaryText
            )
        }
        AndroidView(
            factory = { ctx -> FragmentContainerView(ctx).apply { id = containerId; containerViewRef = this } },
            modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = debouncedSettings.verticalPaddingDp.coerceIn(4f, 40f).dp)
        )
        if (readerSettings.showFooterBar) {
            val leftLabel = if (positionsTotal > 0 && positionIndex > 0) "第 $positionIndex/$positionsTotal 位置" else "EPUB 精排"
            val pct = (totalProgression * 100f).toInt().coerceIn(0, 100)
            val rightLabel = if (isTtsActive) "朗读中 · $pct%" else "全书 $pct%"
            ReaderMiniFooterBar(
                leftLabel = leftLabel, rightLabel = rightLabel, showBatteryTime = readerSettings.showBatteryTime,
                horizontalPaddingDp = debouncedSettings.horizontalPaddingDp, textColor = colors.secondaryText,
                accentColor = colors.accent, highlightRight = isTtsActive
            )
        }
    }

    DisposableEffect(bookId, publication, containerViewRef) {
        val hostView = containerViewRef ?: return@DisposableEffect onDispose {}
        val fm = activity.supportFragmentManager
        val fragmentTag = "readium_epub_$bookId"
        val navigatorHolder = arrayOfNulls<EpubNavigatorFragment>(1)

        val selectionCallback = buildSelectionActionCallback(
            context = context, scope = scope, navigatorProvider = { navigatorHolder[0] },
            onHighlight = { q, loc, color, openNote -> currentCreateHighlight(q, loc, color, openNote) },
            onSpeak = { q, loc -> currentSpeakSelection(q, loc) },
            onSearch = { q -> currentSearchSelection(q) }
        )

        val navConfig = EpubNavigatorFragment.Configuration(
            selectionActionModeCallback = selectionCallback,
            shouldApplyInsetsPadding = false
        ).apply {
            registerJavascriptInterface("AiTtsReaderBridge") { link ->
                ReadiumJsBridge(
                    baseHref = link.href.toString(),
                    customFontPathProvider = { currentSettings.customFontPath },
                    onImageResolved = { resolved -> mainHandler.post { currentImageTap(resolved) } },
                    onFootnoteResolved = { resolved -> mainHandler.post { currentFootnoteTap(resolved) } }
                )
            }
        }

        val paginationListener = object : EpubNavigatorFragment.PaginationListener {
            override fun onPageLoaded() { navigatorHolder[0]?.let { nav -> scope.launch { syncWebView(nav) } } }
            override fun onPageChanged(pageIndex: Int, totalPages: Int, locator: Locator) = Unit
        }

        val initialPrefs = prefs
        lastSubmittedPrefs = initialPrefs
        val fragFactory = EpubNavigatorFactory(publication).createFragmentFactory(
            initialLocator = latestLocator ?: initialLocator, initialPreferences = initialPrefs,
            paginationListener = paginationListener, configuration = navConfig
        )
        val frag = fragFactory.instantiate(activity.classLoader, EpubNavigatorFragment::class.java.name) as EpubNavigatorFragment
        navigatorHolder[0] = frag

        val existing = fm.findFragmentByTag(fragmentTag)
        fm.beginTransaction().apply {
            if (existing != null) remove(existing)
            replace(hostView.id, frag, fragmentTag)
        }.commitNowAllowingStateLoss()

        frag.addInputListener(object : InputListener {
            override fun onTap(event: TapEvent): Boolean {
                val targetView = frag.view ?: hostView
                val w = targetView.width.takeIf { it > 0 } ?: return false
                val h = targetView.height.takeIf { it > 0 } ?: return false
                val fx = (event.point.x / w.toFloat()).coerceIn(0f, 1f)
                val fy = (event.point.y / h.toFloat()).coerceIn(0f, 1f)
                val isRtl = frag.overflow.value.readingProgression == ReadingProgression.RTL || currentSettings.verticalText
                return handleEpubTapZone(currentSettings, fx, fy, currentShowChrome, isRtl, frag) { currentTapCenter() }
            }
        })
        frag.addDecorationListener("user-highlights", object : DecorableNavigator.Listener {
            override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                currentHighlightTap(event.decoration.id); return true
            }
        })
        navigatorRef = frag

        onDispose {
            navigatorRef = null
            if (!fm.isStateSaved) {
                fm.findFragmentByTag(fragmentTag)?.let { fm.beginTransaction().remove(it).commitAllowingStateLoss() }
            }
        }
    }

    LaunchedEffect(navigatorRef, prefs, debouncedSettings, colors, currentHref) {
        val nav = navigatorRef ?: return@LaunchedEffect
        if (lastSubmittedPrefs != prefs) {
            lastSubmittedPrefs = prefs
            nav.submitPreferences(prefs)
            delay(60L)
        } else {
            delay(25L)
        }
        syncWebView(nav)
    }

    LaunchedEffect(navigatorRef) {
        val nav = navigatorRef ?: return@LaunchedEffect
        nav.currentLocator.collect { loc ->
            latestLocator = loc
            currentHref = loc.href.toString().substringBefore('#')
            val chapIdx = readiumEngine.resolveChapterIndex(publication, loc)
            val totalProg = (loc.locations.totalProgression ?: 0.0).toFloat()
            val posIdx = loc.locations.position ?: 0
            val title = resolveReadiumChapterTitle(publication, chapIdx, loc, bookIndex)
            currentLocatorCb(chapIdx, loc.toJSON().toString(), totalProg, title, posIdx)
        }
    }

    LaunchedEffect(navigatorRef, highlights) {
        val nav = navigatorRef ?: return@LaunchedEffect
        val decorations = highlights.mapNotNull { h ->
            val loc = readiumEngine.parseLocator(h.locatorJson) ?: return@mapNotNull null
            Decoration(id = h.id, locator = loc, style = Decoration.Style.Highlight(tint = h.colorHex.toInt(), isActive = true))
        }
        nav.applyDecorations(decorations, group = "user-highlights")
    }

    LaunchedEffect(isTtsActive) {
        if (!isTtsActive) {
            lastTtsChapIdx = -1
            lastTtsProg = 0.0
        }
    }

    LaunchedEffect(navigatorRef, activeTtsSentence, readerSettings.autoScrollOnTts) {
        val nav = navigatorRef ?: return@LaunchedEffect
        val snippet = activeTtsSentence.replace(Regex("^[\\s「」『』“”\"…—]+"), "").trim().take(36)
        if (snippet.length < 4) { nav.applyDecorations(emptyList(), group = "tts-active"); return@LaunchedEffect }
        val hits = readiumEngine.searchPublication(publication, snippet, maxResults = 15)
        val curChap = readiumEngine.resolveChapterIndex(publication, nav.currentLocator.value)
        if (curChap != lastTtsChapIdx) { lastTtsChapIdx = curChap; lastTtsProg = 0.0 }
        val chapHits = hits.filter { it.hit.chapterIndex == curChap }
            .mapNotNull { readiumEngine.parseLocator(it.locatorJson) }
        val matchLoc = chapHits.firstOrNull { (it.locations.progression ?: 0.0) >= (lastTtsProg - 0.02) }
            ?: chapHits.firstOrNull()
            ?: hits.firstOrNull()?.let { readiumEngine.parseLocator(it.locatorJson) }
        if (matchLoc != null) {
            matchLoc.locations.progression?.let { p ->
                if (readiumEngine.resolveChapterIndex(publication, matchLoc) == curChap) lastTtsProg = p
            }
            nav.applyDecorations(
                listOf(Decoration("tts-now", matchLoc, Decoration.Style.Highlight(tint = colors.accent.toArgb()))),
                group = "tts-active"
            )
            if (readerSettings.autoScrollOnTts) nav.go(matchLoc, animated = true)
        }
    }

    LaunchedEffect(navigatorRef, autoScrollActive, autoScrollPaused, readerSettings.autoScrollSpeed, readerSettings.readingMode) {
        val nav = navigatorRef ?: return@LaunchedEffect
        if (!autoScrollActive || autoScrollPaused) return@LaunchedEffect
        val spd = readerSettings.autoScrollSpeed.coerceIn(1, 10)
        while (true) {
            if (readerSettings.readingMode == ReaderReadingMode.SCROLL) {
                delay(45L); runCatching { nav.evaluateJavascript("window.scrollBy(0, ${spd + 1});") }
            } else {
                delay((14_000L - spd * 1100L).coerceIn(2500L, 13_000L))
                nav.goForward(animated = readerSettings.pageAnimation == ReaderPageAnimation.SLIDE)
            }
        }
    }

    LaunchedEffect(navigatorRef, pageTurnEvents) {
        val nav = navigatorRef ?: return@LaunchedEffect
        pageTurnEvents.collect { delta ->
            val anim = currentSettings.pageAnimation == ReaderPageAnimation.SLIDE
            if (delta < 0) nav.goBackward(animated = anim) else nav.goForward(animated = anim)
        }
    }

    LaunchedEffect(navigatorRef, goToLocatorEvents) {
        val nav = navigatorRef ?: return@LaunchedEffect
        goToLocatorEvents.collect { loc -> nav.go(loc, animated = currentSettings.pageAnimation == ReaderPageAnimation.SLIDE) }
    }
}
