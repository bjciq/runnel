package io.github.xccxcxxc.runnel.ui.reader

import android.annotation.SuppressLint
import android.content.*
import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.Base64
import android.view.*
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.*
import androidx.activity.compose.BackHandler
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.xccxcxxc.runnel.*
import io.github.xccxcxxc.runnel.content.*
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.ReaderArticle
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.ui.ArticleActions
import io.github.xccxcxxc.runnel.ui.components.*
import io.github.xccxcxxc.runnel.ui.nav.*
import io.github.xccxcxxc.runnel.ui.settings.*
import io.github.xccxcxxc.runnel.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.net.URLEncoder
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.*
import kotlin.math.*

internal class ReaderArticleCache(private val scope: CoroutineScope, private val capacity: Int = 24, private val read: suspend (Long) -> ReaderArticle?) {
    private val cached = LinkedHashMap<Long, ReaderArticle>(16, 0.75f, true)
    private val pending = HashMap<Long, Deferred<ReaderArticle?>>()
    init { require(capacity > 0) }
    fun cachedIds(): Set<Long> = cached.keys.toSet()
    fun peek(id: Long): ReaderArticle? = cached[id]
    fun put(a: ReaderArticle) { cached[a.id] = a; if (cached.size > capacity) cached.remove(cached.keys.first()) }

    suspend fun load(id: Long): ReaderArticle? = cached[id] ?: pending.getOrPut(id) {
        scope.async(start = CoroutineStart.LAZY) {
            try { read(id)?.also(::put) } finally { pending.remove(id) }
        }
    }.await()
}

private object ReaderScrollMemory {
    private val positions = object : LinkedHashMap<String, Int>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>) = size > 100
    }
    operator fun get(id: String): Int = positions[id] ?: 0
    operator fun set(id: String, y: Int) { if (y > 0) positions[id] = y else positions.remove(id) }
}

private class ScrollRestore(var target: Int) { var settled = target <= 0; var parked = false; var revealed by mutableStateOf(target <= 0) }

@Stable
class ReaderState(private val graph: AppGraph, private val account: AccountSession, private val scope: CoroutineScope) {
    val accountId: String get() = account.id
    private val cache = ReaderArticleCache(scope) { account.repo.reader(it) }
    internal fun cachedArticleIds(): Set<Long> = cache.cachedIds()
    var canPrefetch by mutableStateOf(false); private set
    fun onCurrentPagePainted() { canPrefetch = true }

    val fullText = mutableStateMapOf<Long, String>()
    val showFull = mutableStateMapOf<Long, Boolean>()
    val loadingFull = mutableStateMapOf<Long, Boolean>()
    var message by mutableStateOf<String?>(null); private set
    val pull: MutableFloatState = mutableFloatStateOf(0f)
    val pullProgress: MutableFloatState = mutableFloatStateOf(0f)
    val webViews = HashMap<Long, WebView>()
    var barsVisible by mutableStateOf(true)
    var currentId: Long = -1L
    private val autoTried = HashSet<Long>()

    fun onWebScroll(id: Long, y: Int, oldY: Int) {
        if (id != currentId) return
        if (!graph.prefs.settings.value.autoHideBars) { barsVisible = true; return }
        val dy = y - oldY
        if (y < 40 || dy < -10) barsVisible = true else if (dy > 6) barsVisible = false
    }

    private fun shouldAutoFullText(a: ReaderArticle): Boolean =
        account.prefs.settings.value.autoReaderView(a.feedId) || PageVideo.shouldFetch(a.url, a.html)

    private fun prepare(a: ReaderArticle) {
        a.fullHtml?.let { if (a.id !in fullText) fullText[a.id] = it }
        if (a.fullHtml != null && a.id !in autoTried && shouldAutoFullText(a)) { autoTried += a.id; if (showFull[a.id] != true) showFull[a.id] = true }
    }

    fun peek(id: Long): ReaderArticle? = (cache.peek(id) ?: account.repo.peekReader(id)?.also(cache::put))?.also(::prepare)

    suspend fun load(id: Long): ReaderArticle? = cache.load(id)?.also(::prepare)

    suspend fun autoFullText(id: Long) {
        if (id in autoTried) return
        val a = load(id) ?: return
        if (!shouldAutoFullText(a)) return
        autoTried += id
        if (showFull[id] != true && a.url != null) toggleFullText(a)
    }

    fun toggleFullText(article: ReaderArticle) {
        val id = article.id
        if (showFull[id] == true) { showFull[id] = false; return }
        if (fullText[id] != null) { showFull[id] = true; return }
        if (article.url == null || loadingFull[id] == true) return
        loadingFull[id] = true
        scope.launch {
            runCatching { account.repo.fetchFullText(article) }
                .onSuccess { fullText[id] = it; showFull[id] = true }
                .onFailure { toast("抓取全文失败：${it.message ?: "未知错误"}") }
            loadingFull[id] = false
        }
    }

    fun toast(text: String) { message = text; scope.launch { delay(2200); if (message == text) message = null } }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ReaderScreen(session: ReaderSession, onBack: () -> Unit) {
    val graph = Graph.get(); val account = LocalAccount.current; val entry = LocalNavEntry.current
    val state = entry.retain("reader") { ReaderState(graph, account, entry.scope) }
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    val colors = Runnel.colors; val scope = rememberCoroutineScope(); val view = LocalView.current; val navigator = LocalNavigator.current
    val pagerState = remember(session) { PagerState(currentPage = session.currentIndex) { session.ids.size } }
    val pullThreshold = with(LocalDensity.current) { 220.dp.toPx() }

    LaunchedEffect(pagerState) {
        var firstSettled = true
        snapshotFlow { pagerState.settledPage }.collect { page ->
            session.currentIndex = page
            val id = session.ids.getOrNull(page) ?: -1L
            state.currentId = id
            val waitTransition = firstSettled && navigator != null
            if (firstSettled) { firstSettled = false; PerfMonitor.recordReaderOpened(id) }
            state.barsVisible = true
            if (id != -1L && account.prefs.settings.value.markReadOnOpen) {
                val prior = account.repo.flags.read[id]
                account.scope.launch {
                    if (waitTransition) withTimeoutOrNull(380L) { snapshotFlow { !navigator.transitioning }.first { it } }
                    if (account.repo.flags.read[id] == prior) account.repo.markReadIfUnread(id)
                }
            }
            if (id != -1L) state.autoFullText(id)
        }
    }

        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val topPad = (statusTop + BarHeight).value.roundToInt() + 4; val bottomPad = (navBottom + ToolbarHeight).value.roundToInt() + 56
        fun goTo(page: Int) { if (page in 0 until session.ids.size) scope.launch { if (settings.animArticleSwitch) pagerState.animateScrollToPage(page, animationSpec = Motion.ios(0.45f)) else pagerState.scrollToPage(page) } }
        val nextSource by produceState<ArticleSource?>(null, pagerState.currentPage, session.source, settings.autoNextFeed) {
            value = if (settings.autoNextFeed && pagerState.currentPage == session.ids.size - 1) account.repo.nextSource(session.source, session.filter, session.sequence) else null
        }
        fun advance() {
            val next = nextSource ?: return; val previous = session.source
            scope.launch {
                account.repo.markAllRead(previous, Long.MAX_VALUE)
                val list = account.repo.loadOrdered(next, session.filter).ifEmpty { return@launch }
                session.source = next; session.ids = list.map { it.id }; session.currentIndex = 0; pagerState.scrollToPage(0)
                state.toast("已读完「${previous.title}」，进入「${next.title}」")
            }
        }

        Box(Modifier.fillMaxSize().background(colors.background)) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides NoBringIntoView) {
                VerticalPager(
                    state = pagerState, userScrollEnabled = false, beyondViewportPageCount = 1, key = { session.ids[it] },
                    modifier = Modifier.fillMaxSize().then(if (settings.pullToSwitch) Modifier.pullToSwitch(pagerState, state, session, view, pullThreshold, scope, ::goTo, { nextSource != null }, ::advance) else Modifier).testTag("reader_pager"),
                ) { page ->
                    Box(Modifier.fillMaxSize().graphicsLayer { translationY = if (page == pagerState.currentPage) state.pull.floatValue else 0f }) {
                        ArticlePage(session.ids[page], page == pagerState.currentPage, if (page > pagerState.currentPage) 220L else 450L, state, settings, topPad, bottomPad)
                    }
                }
            }
            val current = pagerState.currentPage.coerceIn(0, session.ids.lastIndex); val currentId = session.ids[current]
            var article by remember(currentId) { mutableStateOf(state.peek(currentId)) }
            LaunchedEffect(currentId) { if (article == null) article = state.load(currentId) }
            @Composable fun neighborTitle(offset: Int) = produceState<String?>(null, current) {
                val id = session.ids.getOrNull(current + offset) ?: run { value = null; return@produceState }
                snapshotFlow { state.canPrefetch }.first { it }; value = state.load(id)?.title
            }.value
            PullHint(RunnelIcons.PullChevron, if (current > 0) "上一篇" else "已是第一篇", neighborTitle(-1), { state.pullProgress.floatValue.coerceIn(0f, 1f) }, Modifier.align(Alignment.TopCenter).padding(top = statusTop + BarHeight + 12.dp))
            PullHint(RunnelIcons.PullChevronUp, when { current < session.ids.size - 1 -> "下一篇"; nextSource != null -> "读完了，下一个订阅源"; else -> "已是最后一篇" }, if (current < session.ids.size - 1) neighborTitle(1) else nextSource?.title, { (-state.pullProgress.floatValue).coerceIn(0f, 1f) }, Modifier.align(Alignment.BottomCenter).padding(bottom = navBottom + ToolbarHeight + 12.dp))

            var stylePanel by remember { mutableStateOf(false) }
            val barsHidden = animateFloatAsState(if (state.barsVisible) 0f else 1f, Motion.ios(0.3f), label = "bars")
            Box(Modifier.align(Alignment.TopCenter).graphicsLayer { translationY = -barsHidden.value * size.height }.fillMaxWidth().background(colors.background).pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }.windowInsetsPadding(WindowInsets.statusBars).height(BarHeight)) {
                BarButton(RunnelIcons.Close, "关闭", modifier = Modifier.align(Alignment.CenterStart).padding(start = 4.dp), onClick = onBack)
                BarButton(RunnelIcons.More, "阅读设置", modifier = Modifier.align(Alignment.CenterEnd).padding(end = 4.dp)) { stylePanel = true }
            }
            ReaderToolbar(article, state, current < session.ids.size - 1 || nextSource != null, { if (current < session.ids.size - 1) goTo(current + 1) else advance() }, Modifier.align(Alignment.BottomCenter).graphicsLayer { translationY = barsHidden.value * size.height })
            AnimatedVisibility(state.message != null, Modifier.align(Alignment.BottomCenter).padding(bottom = navBottom + ToolbarHeight + 16.dp), fadeIn(), fadeOut()) {
                Text(state.message.orEmpty(), style = Runnel.type.footnote, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xE6303030)).padding(horizontal = 14.dp, vertical = 9.dp))
            }
            ReaderStylePanel(visible = stylePanel, onDismiss = { stylePanel = false })
        }
}

@Composable
private fun PullHint(icon: ImageVector, label: String, title: String?, progress: () -> Float, modifier: Modifier = Modifier) {
    val colors = Runnel.colors
    val currentProgress by rememberUpdatedState(progress)
    val armed by remember { derivedStateOf { currentProgress() >= 1f } }
    Column(modifier.padding(horizontal = 40.dp).graphicsLayer { alpha = (progress() * 1.4f - 0.2f).coerceIn(0f, 1f) }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Icon(icon, null, tint = if (armed) colors.secondaryLabel else colors.tertiaryLabel, modifier = Modifier.size(48.dp).graphicsLayer { val p = progress(); scaleX = 0.7f + 0.3f * p; scaleY = scaleX; rotationZ = if (p >= 1f) 180f else 0f })
        Text(label, style = Runnel.type.footnote, color = colors.secondaryLabel)
        if (title != null) Text(title, style = Runnel.type.subhead, color = colors.label, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

@Composable
private fun ArticlePage(id: Long, isCurrent: Boolean, prefetchDelayMs: Long, state: ReaderState, settings: Settings, topPad: Int, bottomPad: Int) {
    val colors = Runnel.colors; val entry = LocalNavEntry.current
    var canLoad by remember { mutableStateOf(isCurrent) }
    LaunchedEffect(isCurrent) { if (isCurrent) canLoad = true else if (!canLoad) { snapshotFlow { state.canPrefetch }.first { it }; delay(prefetchDelayMs); canLoad = true } }
    var article by remember(id) { mutableStateOf(if (isCurrent) state.peek(id) else null) }
    LaunchedEffect(id, canLoad) { if (canLoad && article == null) article = state.load(id) }
    val body = (if (state.showFull[id] == true) state.fullText[id] else null) ?: article?.html.orEmpty()
    val html = remember(article, body, settings, colors) { article?.let { ReaderHtml.build(it, body, settings, colors, topPad, bottomPad) } }
    LaunchedEffect(topPad, bottomPad) { state.webViews[id]?.evaluateJavascript(ReaderHtml.paddingScript(topPad, bottomPad), null) }
    val bg = colors.background.toArgb(); val context = LocalContext.current; val memKey = "${state.accountId}:$id"
    val parked = remember(id) { if (isCurrent) WebViewPool.takeParked(memKey, context) else null }
    val restore = remember(id) { ScrollRestore(if (parked != null) 0 else ReaderScrollMemory[memKey]).also { it.parked = parked != null } }
    var documentPainted by remember(id) { mutableStateOf(parked != null && parked.tag != null) }
    val current by rememberUpdatedState(isCurrent)
    if (isCurrent && parked != null) SideEffect { entry.markContentReady() }
    LaunchedEffect(id, html) { if (html != null && !documentPainted) { delay(800); documentPainted = true } }
    LaunchedEffect(html) {
        if (html == null || restore.target <= 0) return@LaunchedEffect
        val target = restore.target; restore.target = 0
        try {
            var lastSet = -1
            for (attempt in 0 until 40) {
                delay(50)
                val web = state.webViews[id] ?: break
                if (web.tag != html) continue
                val y = web.scrollY
                if (y >= target - 2 || (lastSet >= 0 && y != lastSet && y != 0)) break
                web.scrollTo(0, target); lastSet = web.scrollY
                if (lastSet >= target - 2) { delay(32); break }
                if (attempt == 15) restore.revealed = true
            }
        } finally { restore.settled = true; restore.revealed = true }
    }
    val scope = rememberCoroutineScope(); var pressedImage by remember { mutableStateOf<String?>(null) }
    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                (parked ?: WebViewPool.obtain(ctx)).also {
                    WebViewPool.setArticleBackground(it, bg); state.webViews[id] = it
                    it.setOnScrollChangeListener { _, _, y, _, oldY -> state.onWebScroll(id, y, oldY) }
                    it.setOnLongClickListener { v ->
                        val hit = (v as WebView).hitTestResult; val src = hit.extra
                        if ((hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) && !src.isNullOrBlank()) {
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); pressedImage = src; true
                        } else false
                    }
                }
            },
            modifier = Modifier.fillMaxSize(), onReset = null,
            onRelease = {
                if (restore.settled && it.tag != null) ReaderScrollMemory[memKey] = it.scrollY
                if (state.webViews[id] === it) state.webViews.remove(id)
                if (current && restore.settled && it.tag != null) WebViewPool.park(memKey, it) else WebViewPool.recycle(it)
            },
            update = { view ->
                WebViewPool.setArticleBackground(view, bg)
                if (html != null && view.tag != html && restore.parked && view.tag != null) {
                    documentPainted = false
                    if (view.scrollY > 0) { restore.target = view.scrollY; restore.settled = false; restore.revealed = false }
                }
                if (html != null) {
                    WebViewPool.loadArticle(view, html, article?.url?.takeIf { it.isNotBlank() } ?: "https://runnel.invalid/",
                        onCommitted = { if (current) entry.markContentReady() },
                        onPainted = { documentPainted = true; if (current) { entry.markContentReady(); state.onCurrentPagePainted() } })
                    restore.parked = false
                }
            },
        )
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (!documentPainted || !restore.revealed) 1f else 0f }.background(colors.background))
    }

    pressedImage?.let { src ->
        val referer = article?.url
        fun act(done: String, failed: String, block: suspend (ImageActions.Picture) -> Boolean) = scope.launch {
            val picture = ImageActions.load(src, referer)
            if (picture == null) state.toast("图片下载失败") else if (block(picture)) done.takeIf(String::isNotEmpty)?.let(state::toast) else state.toast(failed)
        }
        ActionSheet(null, listOf(
            SheetAction("保存到相册") { act("已保存到相册（Pictures/Runnel）", "保存失败") { ImageActions.save(context, it) } },
            SheetAction("分享图片") { act("", "分享失败") { ImageActions.share(context, it) } },
        )) { pressedImage = null }
    }
}

@Composable
private fun ReaderToolbar(article: ReaderArticle?, state: ReaderState, canNext: Boolean, onNext: () -> Unit, modifier: Modifier = Modifier) {
    val account = LocalAccount.current; val repo = account.repo; val colors = Runnel.colors; val context = LocalContext.current; val scope = rememberCoroutineScope()
    val id = article?.id
    val dbFlags by remember(id) { if (id != null) repo.observeFlags(id) else flowOf(null) }.collectAsState(null)
    val read = id?.let { repo.flags.read[it] } ?: if (account.prefs.settings.value.markReadOnOpen) true else (dbFlags?.isRead ?: true)
    val starred = id?.let { repo.flags.starred[it] } ?: dbFlags?.isStarred ?: false

    BottomToolbar(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            BarButton(if (read) RunnelIcons.CircleOutline else RunnelIcons.Circle, if (read) "标为未读" else "标为已读", enabled = id != null) { if (id != null) scope.launch { repo.setRead(listOf(id), !read) } }
            BarButton(if (starred) RunnelIcons.Star else RunnelIcons.StarOutline, if (starred) "取消星标" else "加星标", enabled = id != null) { if (id != null) scope.launch { repo.setStarred(id, !starred) } }
            BarButton(RunnelIcons.ChevronDown, "下一篇", enabled = canNext, onClick = onNext)
            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                if (id != null && state.loadingFull[id] == true) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = colors.icon)
                else BarButton(RunnelIcons.FullText, "全文", tint = if (id != null && state.showFull[id] == true) colors.accent else colors.icon, enabled = article?.url != null) { article?.let(state::toggleFullText) }
            }
            BarButton(RunnelIcons.Share, "分享", enabled = article?.url != null) { article?.let { ArticleActions.share(context, it.title, it.url) } }
        }
    }
}

@Composable
fun ReaderStylePanel(visible: Boolean, onDismiss: () -> Unit) {
    BackHandler(enabled = visible, onBack = onDismiss)
    BlockSwipeBack(visible)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.2f)).clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
        }
        AnimatedVisibility(visible, enter = slideInVertically(Motion.ios(0.4f)) { it }, exit = slideOutVertically(Motion.ios(0.3f)) { it }, modifier = Modifier.align(Alignment.BottomCenter)) {
            Column(
                Modifier.fillMaxWidth().fillMaxHeight(0.62f).clip(RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp))
                    .background(Runnel.colors.background).clickable(remember { MutableInteractionSource() }, indication = null) {}
                    .verticalScroll(rememberScrollState()).testTag("reader_style_panel"),
            ) {
                ReaderStyleSections(compact = true); ReaderStyleReset()
                Spacer(Modifier.height(16.dp)); Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
            }
        }
    }
}

private fun Modifier.pullToSwitch(
    pagerState: PagerState, state: ReaderState, session: ReaderSession, view: View, threshold: Float,
    scope: CoroutineScope, goTo: (Int) -> Unit, canAdvance: () -> Boolean, advance: () -> Unit,
): Modifier = pointerInput(pagerState) {
    val slop = viewConfiguration.touchSlop
    var settle: Job? = null
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var dx = 0f; var dy = 0f; var pulling = false; var rawPull = 0f; var armed = false; var finished = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val delta = change.positionChange()
                if (!pulling) {
                    dx += delta.x; dy += delta.y
                    if (abs(dx) > slop && abs(dx) > abs(dy)) return@awaitEachGesture
                    if (abs(dy) <= slop) continue
                    val web = session.ids.getOrNull(pagerState.currentPage)?.let { state.webViews[it] }
                    val atEdge = if (dy < 0) web?.canScrollVertically(1) != true else web?.canScrollVertically(-1) != true
                    if (!atEdge || pagerState.isScrollInProgress) return@awaitEachGesture
                    settle?.cancel(); rawPull = state.pullProgress.floatValue * threshold; pulling = true
                }
                event.changes.forEach { it.consume() }
                rawPull += delta.y
                val d = size.height.toFloat(); val x = abs(rawPull) * 0.5f
                state.pull.floatValue = sign(rawPull) * (1f - 1f / (x * 0.55f / d + 1f)) * d
                state.pullProgress.floatValue = rawPull / threshold
                val nowArmed = abs(rawPull) >= threshold
                if (nowArmed != armed) {
                    armed = nowArmed
                    view.performHapticFeedback(if (Build.VERSION.SDK_INT >= 34) (if (nowArmed) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE) else HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            if (!pulling) return@awaitEachGesture
            finished = true
            val shown = state.pull.floatValue; val progress = state.pullProgress.floatValue; val current = pagerState.currentPage
            when {
                progress <= -1f && current < session.ids.size - 1 -> goTo(current + 1)
                progress <= -1f && current == session.ids.size - 1 && canAdvance() -> advance()
                progress >= 1f && current > 0 -> goTo(current - 1)
            }
            settle = scope.launch { animate(1f, 0f, animationSpec = Motion.ios(0.35f, 1f, 0.5f)) { v, _ -> state.pull.floatValue = shown * v; state.pullProgress.floatValue = progress * v } }
        } finally { if (pulling && !finished) { state.pull.floatValue = 0f; state.pullProgress.floatValue = 0f } }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private object NoBringIntoView : BringIntoViewSpec { override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = 0f }

internal class ArticleContentLoader(private val onBeforeLoad: (WebView) -> Unit = {}) {
    private data class Document(val html: String, val baseUrl: String)
    private val pending = WeakHashMap<WebView, Document>()
    private val attach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = schedule(view as WebView)
        override fun onViewDetachedFromWindow(view: View) = Unit
    }
    private val layout = View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> schedule(view as WebView) }

    fun load(view: WebView, html: String, baseUrl: String) {
        if (view.tag == html) { cancel(view); return }
        val doc = Document(html, baseUrl)
        if (pending[view] == doc) return
        if (pending.put(view, doc) == null) { view.addOnAttachStateChangeListener(attach); view.addOnLayoutChangeListener(layout) }
        schedule(view)
    }

    fun cancel(view: WebView) { pending.remove(view); view.removeOnAttachStateChangeListener(attach); view.removeOnLayoutChangeListener(layout) }

    private fun schedule(view: WebView) {
        if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return
        view.post {
            if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return@post
            val doc = pending[view] ?: return@post
            cancel(view); onBeforeLoad(view)
            view.loadDataWithBaseURL(doc.baseUrl, doc.html, "text/html", "utf-8", null)
            view.tag = doc.html
        }
    }
}

object WebViewPool {
    private const val MAX_POOLED = 4
    private const val MAX_PARKED = 2
    const val FULLSCREEN_TAG = "reader_fullscreen_video"
    private const val BLANK_HTML = "<!doctype html><html><head><style>html,body{margin:0;background:transparent}</style></head><body></body></html>"
    private const val PAUSE_MEDIA = "document.querySelectorAll('video,audio').forEach(function(m){m.pause()})"

    private val pool = kotlin.collections.ArrayDeque<WebView>()
    private val parked = LinkedHashMap<String, WebView>()
    private val active = LinkedHashSet<WebView>()
    private var idleQueued = false
    private var everPrewarmed = false
    private var backgrounded = false
    private var timersPaused = false
    private val contentLoader = ArticleContentLoader { view -> (view as? ReaderWebView)?.let { it.paintedHtml = null; it.committedHtml = null } }

    private fun anyWebView(): WebView? = active.firstOrNull() ?: parked.values.firstOrNull() ?: pool.firstOrNull()

    private data class ReadyRequest(val html: String, val onCommitted: (() -> Unit)?, val onPainted: (() -> Unit)?)
    private class ReaderWebView(context: Context) : WebView(context) {
        var paintedHtml: String? = null; var committedHtml: String? = null; var readyRequest: ReadyRequest? = null; var articleBackground: Int? = null
    }

    internal fun isCommitted(view: WebView): Boolean = (view as? ReaderWebView)?.let { it.committedHtml != null && it.committedHtml == view.tag } == true
    internal fun isPainted(view: WebView): Boolean = (view as? ReaderWebView)?.let { it.paintedHtml != null && it.paintedHtml == view.tag } == true
    internal fun isBackgroundedForTest(): Boolean = backgrounded
    internal fun isTimersPausedForTest(): Boolean = timersPaused
    internal fun pooledCountForTest(): Int = pool.size
    internal fun parkedCountForTest(): Int = parked.size

    fun setArticleBackground(view: WebView, color: Int) {
        val r = view as? ReaderWebView; if (r != null && r.articleBackground == color) return
        view.setBackgroundColor(color); r?.articleBackground = color
    }

    fun loadArticle(view: WebView, html: String, baseUrl: String, onCommitted: (() -> Unit)? = null, onPainted: (() -> Unit)? = null) {
        (view as? ReaderWebView)?.let { r ->
            if (view.tag == html && r.paintedHtml == html) { r.readyRequest = null; onCommitted?.invoke(); onPainted?.invoke() }
            else { r.readyRequest = if (onCommitted != null || onPainted != null) ReadyRequest(html, onCommitted, onPainted) else null; if (view.tag == html && r.committedHtml == html) onCommitted?.invoke() }
        }
        contentLoader.load(view, html, baseUrl)
    }

    fun prewarm(context: Context, count: Int = MAX_POOLED) {
        everPrewarmed = true
        if (backgrounded || idleQueued || pool.size >= count) return
        val app = context.applicationContext
        idleQueued = true
        Looper.myQueue().addIdleHandler {
            if (backgrounded) { idleQueued = false; return@addIdleHandler false }
            if (pool.size < count) pool.addLast(create(app).apply { loadDataWithBaseURL("about:blank", BLANK_HTML, "text/html", "utf-8", null) })
            (pool.size < count).also { if (!it) idleQueued = false }
        }
    }

    fun onAppBackground() {
        if (backgrounded) return
        backgrounded = true
        active.forEach { it.evaluateJavascript(PAUSE_MEDIA, null); it.onPause() }
        parked.values.forEach { it.onPause() }
        pool.forEach { it.onPause() }
        anyWebView()?.let { it.pauseTimers(); timersPaused = true }
    }

    fun onAppForeground(context: Context) {
        if (!backgrounded) return
        backgrounded = false
        if (timersPaused) anyWebView()?.let { it.resumeTimers(); timersPaused = false }
        active.forEach { it.onResume() }
        if (everPrewarmed && pool.size < MAX_POOLED) prewarm(context, MAX_POOLED)
    }

    fun trimMemory() {
        while (pool.isNotEmpty()) destroyView(pool.removeFirst())
        if (parked.isNotEmpty()) {
            val toDestroy = parked.values.toList()
            parked.clear()
            toDestroy.forEach(::destroyView)
        }
    }

    private fun destroyView(view: WebView) {
        contentLoader.cancel(view)
        (view as? ReaderWebView)?.let { it.paintedHtml = null; it.committedHtml = null; it.readyRequest = null }
        (view.webChromeClient as? FullscreenChrome)?.exit()
        (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading()
        view.setOnScrollChangeListener(null)
        view.setOnLongClickListener(null)
        view.destroy()
    }

    fun obtain(context: Context): WebView = (pool.removeFirstOrNull() ?: create(context.applicationContext)).also {
        (it.context as MutableContextWrapper).baseContext = context
        active += it
        if (!backgrounded) {
            if (timersPaused) { it.resumeTimers(); timersPaused = false }
            it.onResume()
            if (pool.size < 3) prewarm(context, 3)
        } else it.onPause()
    }

    fun takeParked(id: String, context: Context): WebView? = parked.remove(id)?.also {
        (it.context as MutableContextWrapper).baseContext = context
        active += it
        if (!backgrounded) {
            if (timersPaused) { it.resumeTimers(); timersPaused = false }
            it.onResume()
        } else it.onPause()
    }

    fun park(id: String, view: WebView) {
        active.remove(view)
        contentLoader.cancel(view); (view as? ReaderWebView)?.readyRequest = null
        (view.webChromeClient as? FullscreenChrome)?.exit(); (view.parent as? ViewGroup)?.removeView(view)
        view.setOnScrollChangeListener(null); view.setOnLongClickListener(null); view.evaluateJavascript(PAUSE_MEDIA, null); view.onPause()
        (view.context as MutableContextWrapper).baseContext = view.context.applicationContext
        parked.remove(id)?.takeIf { it !== view }?.let(::recycle); parked[id] = view
        while (parked.size > MAX_PARKED) recycle(parked.remove(parked.keys.first())!!)
    }

    fun recycle(view: WebView) {
        active.remove(view)
        contentLoader.cancel(view)
        (view as? ReaderWebView)?.let { it.paintedHtml = null; it.committedHtml = null; it.readyRequest = null }
        view.onResume(); (view.webChromeClient as? FullscreenChrome)?.exit(); (view.parent as? ViewGroup)?.removeView(view)
        view.stopLoading(); view.setOnScrollChangeListener(null); view.setOnLongClickListener(null)
        val hadDocument = view.tag != null; view.tag = null; view.scrollTo(0, 0)
        (view.context as MutableContextWrapper).baseContext = view.context.applicationContext
        if (pool.size < MAX_POOLED) {
            if (hadDocument) { view.loadDataWithBaseURL("about:blank", BLANK_HTML, "text/html", "utf-8", null); view.clearHistory() }
            if (backgrounded) view.onPause()
            pool.addLast(view)
        } else view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(app: Context): WebView = ReaderWebView(MutableContextWrapper(app)).apply {
        setBackgroundColor(AndroidColor.TRANSPARENT)
        isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
        settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; allowFileAccess = false; allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true; mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportZoom(false); builtInZoomControls = false; displayZoomControls = false
            loadsImagesAutomatically = true; offscreenPreRaster = true
        }
        webViewClient = ReaderClient; webChromeClient = FullscreenChrome(this)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    }

    private class FullscreenChrome(private val web: WebView) : WebChromeClient() {
        private var overlay: View? = null; private var callback: CustomViewCallback? = null
        private var back: OnBackPressedCallback? = null; private var savedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            val activity = web.context.findActivity() as? ComponentActivity
            if (activity == null || overlay != null) { callback.onCustomViewHidden(); return }
            this.callback = callback
            val decor = activity.window.decorView as ViewGroup
            overlay = FrameLayout(activity).apply {
                setBackgroundColor(AndroidColor.BLACK); isClickable = true; tag = FULLSCREEN_TAG
                addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            }.also { decor.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
            WindowCompat.getInsetsController(activity.window, decor).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
            savedOrientation = activity.requestedOrientation
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            back = object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = exit() }.also { activity.onBackPressedDispatcher.addCallback(it) }
        }

        override fun onHideCustomView() {
            val view = overlay ?: return
            overlay = null; callback = null; back?.remove(); back = null
            (view.parent as? ViewGroup)?.removeView(view)
            val activity = view.context.findActivity() ?: return
            WindowCompat.getInsetsController(activity.window, activity.window.decorView).show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = savedOrientation
        }

        fun exit() { callback?.onCustomViewHidden() ?: return; onHideCustomView() }
    }

    private object ReaderClient : WebViewClient() {
        override fun onPageCommitVisible(view: WebView, url: String) {
            val doc = view.tag as? String ?: return
            if (url == "about:blank") return
            val reader = view as? ReaderWebView
            reader?.committedHtml = doc
            reader?.readyRequest?.takeIf { it.html == doc }?.onCommitted?.invoke()
            if (view.isAttachedToWindow) view.postInvalidateOnAnimation()
            view.postVisualStateCallback(0L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (view.tag != doc) return
                    reader?.paintedHtml = doc
                    if (view.isAttachedToWindow) {
                        view.postInvalidateOnAnimation()
                        reader?.readyRequest?.takeIf { it.html == doc }?.let { reader.readyRequest = null; it.onPainted?.invoke() }
                    }
                }
            })
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.isForMainFrame && handleLink(view.context, request.url)
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (request.isForMainFrame || !ReaderImageCache.isImageRequest(request.method, request.url.scheme, request.url.path, request.requestHeaders)) null
            else Graph.get().readerImages.fetch(request.url.toString(), request.requestHeaders)
    }

    fun handleLink(context: Context, url: Uri): Boolean {
        if (url.scheme == "about" || url.scheme == "data") return false
        openInBrowser(context, if (url.scheme == ReaderHtml.ORIGINAL_SCHEME) url.getQueryParameter("u")?.let(Uri::parse) ?: return true else url)
        return true
    }

    fun openInBrowser(context: Context, uri: Uri) {
        runCatching {
            if (Graph.get().prefs.settings.value.openLinks == OpenLinks.IN_APP) CustomTabsIntent.Builder().setShowTitle(true).build().apply { if (context.findActivity() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }.launchUrl(context, uri)
            else context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

private tailrec fun Context.findActivity(): android.app.Activity? = when (this) { is android.app.Activity -> this; is ContextWrapper -> baseContext.findActivity(); else -> null }

object ReaderHtml {
    const val ORIGINAL_SCHEME = "runnel"
    private const val EMOJI_SELECTOR = "article img[src*=\"/emoji/\"],article img[src*=\"twemoji\"],article img[alt^=\":\"][alt\$=\":\"]"
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE HH:mm", Locale.CHINA)
    private val SRCSET = Regex("""\ssrcset="[^"]*"""")
    private val EMBED_LINK = Regex("""<a href="([^"]+)">${Regex.escape(ArticleProcessor.EMBED_LINK_TEXT)}</a>""")

    fun openOriginalLink(url: String): String = "$ORIGINAL_SCHEME://open?u=" + URLEncoder.encode(url, "UTF-8")
    fun paddingScript(topPaddingDp: Int, bottomPaddingDp: Int): String =
        "document.documentElement.style.setProperty('--pad-top','${topPaddingDp}px');document.documentElement.style.setProperty('--pad-bottom','${bottomPaddingDp}px')"

    fun restoreEmbeds(body: String, articleUrl: String?): String =
        if (!body.contains(ArticleProcessor.EMBED_LINK_TEXT)) body
        else EMBED_LINK.replace(body) { m -> val src = m.groupValues[1]; if (ArticleProcessor.embeddable(src.replace("&amp;", "&"), articleUrl)) "<iframe src=\"$src\" allowfullscreen></iframe>" else m.value }

    fun build(article: ReaderArticle, body: String, settings: Settings, colors: RunnelColors, topPaddingDp: Int, bottomPaddingDp: Int): String {
        val font = when (settings.readerFont) {
            ReaderFont.SERIF -> "\"Noto Serif CJK SC\", \"Source Han Serif SC\", \"Noto Serif\", serif"
            ReaderFont.MONO -> "ui-monospace, \"JetBrains Mono\", \"Noto Sans Mono CJK SC\", monospace"
            ReaderFont.DEFAULT -> "system-ui, -apple-system, \"Noto Sans CJK SC\", sans-serif"
        }
        val titleFont = if (settings.titleSystemFont) "system-ui,sans-serif" else "inherit"
        val fontSize = if (settings.useDefaultFontSize) 20 else settings.readerFontSize
        val bold = if (settings.highContrast) (if (colors.isDark) "#fff" else "#000") else css(colors.label)
        val fg = if (settings.highContrast) css(colors.label) else css(colors.icon)
        val sec = if (settings.highContrast) css(colors.icon) else css(colors.secondaryLabel)
        val rule = css(if (settings.highContrast) colors.label else colors.icon, alpha = 0.25f)
        val linkColor = if (settings.coloredLinks) css(colors.accent) else "var(--bold)"
        val align = if (settings.titleCenter) "center" else "left"
        val date = Instant.ofEpochMilli(article.publishedAt).atZone(ZoneId.systemDefault()).format(dateFormat)
        val title = "<h1 class=\"title\">${escape(article.title)}</h1>"
        val titleHtml = article.url?.let { "<a class=\"original\" href=\"${escape(openOriginalLink(it))}\">$title</a>" } ?: title
        val byline = "<span class=\"src\">${escape(article.feedTitle)}</span>" + (article.author?.takeIf { it.isNotBlank() }?.let { " · " + escape(it) } ?: "")
        val restored = restoreEmbeds(body, article.url)
        val cleaned = if (restored.contains("srcset=")) restored.replace(SRCSET, "") else restored
        val ls = "%.2f".format(Locale.US, settings.readerLineSpacing)
        val hLs = "%.2f".format(Locale.US, minOf(1.2f, settings.readerLineSpacing))
        val figLs = "%.2f".format(Locale.US, minOf(1.5f, settings.readerLineSpacing))
        return """<!DOCTYPE html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, viewport-fit=cover"><style>
:root{--bg:${css(colors.background)};--fg:$fg;--bold:$bold;--sec:$sec;--ter:${css(colors.tertiaryLabel)};--rule:$rule;--accent:${css(colors.accent)};--code:${css(colors.highlight)};--pad-top:${topPaddingDp}px;--pad-bottom:${bottomPaddingDp}px;color-scheme:${if (colors.isDark) "dark" else "light"}}
html{-webkit-text-size-adjust:100%;background:var(--bg)}
body{margin:0;padding:var(--pad-top) 20px var(--pad-bottom);background:var(--bg);color:var(--fg);font-family:$font;font-size:${fontSize}px;line-height:$ls;overflow-wrap:anywhere;-webkit-tap-highlight-color:transparent}
header{margin:6px 0 46px;text-align:$align}.date{color:var(--ter);font-size:15px;letter-spacing:.02em;font-family:system-ui,sans-serif;margin-bottom:6px}
h1.title{font-size:${"%.2f".format(Locale.US, settings.titleScale)}em;line-height:1.2;margin:0 0 6px;color:var(--bold);font-weight:${if (settings.titleBold) 700 else 500};letter-spacing:-.01em;font-family:$titleFont${if (settings.titleUppercase) ";text-transform:uppercase" else ""}}
.feed{color:var(--ter);font-size:16px;font-family:system-ui,sans-serif}.feed .src{color:var(--accent)}
article{max-width:720px;margin:0 auto}article p{margin:0 0 1em}article>*:first-child{margin-top:0}
article strong,article b,article h1,article h2,article h3,article h4,article h5,article h6{color:var(--bold);font-weight:600}
article h1,article h2,article h3,article h4,article h5,article h6{line-height:$hLs;margin:1.4em 0 .6em}
article img,article video{max-width:100%;height:auto;display:block;margin:1.2em auto 0}
${EMOJI_SELECTOR}{display:inline;width:auto;height:1.3em;margin:-.25em 0 -.05em;vertical-align:middle;border-radius:0}
article figure{margin:1.4em 0;color:var(--sec);font-size:.8em;line-height:$figLs}article figure *{font-size:1em}article figcaption{margin-top:.4em}
a{color:$linkColor;text-decoration:none;font-weight:600;word-break:break-word}a.original{display:block;color:inherit;font-weight:inherit;text-decoration:none}
a.imglink{display:block;text-decoration:none;text-align:center;margin:1.2em 0;font-weight:normal}a.imglink img{margin-top:0}
blockquote{margin:1.2em 0 1.2em .5em;padding:0 0 0 .9em;border-left:.1em solid var(--rule)}
pre,code{font-family:ui-monospace,Menlo,"JetBrains Mono","Noto Sans Mono CJK SC",monospace;font-size:.9em}
pre{background:var(--code);padding:10px;border-radius:5px;white-space:pre-wrap;word-break:break-all;line-height:1.5}
code{background:var(--code);padding:0 3px 2px;border-radius:3px}pre code{background:none;padding:0;font-size:.9em}
table{width:100%;table-layout:fixed;border-collapse:collapse;font-size:.85em;margin:1em 0}th,td{border:1px solid var(--rule);padding:6px 8px;overflow-wrap:anywhere;vertical-align:top}
iframe{width:100%;aspect-ratio:16/9;height:auto;border:0;border-radius:6px;margin:1em 0;background:var(--code)}
hr{border:0;height:2px;border-radius:2px;background:var(--rule);margin:1.6em 0}sup,sub{line-height:1;vertical-align:baseline;position:relative}sup{bottom:.5ex}sub{top:.5ex}ul,ol{padding-left:1.4em}li{margin:.3em 0}
</style></head><body><header><div class="date">$date</div>$titleHtml<div class="feed">$byline</div></header><article>$cleaned</article><script>
document.querySelectorAll('article a').forEach(function(a){var img=a.querySelector('img');if(!img||img.matches('$EMOJI_SELECTOR'))return;a.classList.add('imglink');});
document.querySelectorAll('article iframe').forEach(function(f){var w=f.getAttribute('width'),h=f.getAttribute('height');if(/^\d+$/.test(w)&&/^\d+$/.test(h)&&+w>0&&+h>0)f.style.aspectRatio=w+'/'+h;});
</script></body></html>"""
    }

    private fun css(c: Color, alpha: Float? = null): String {
        val argb = c.toArgb(); val a = alpha ?: (((argb ushr 24) and 0xFF) / 255f)
        return "rgba(${(argb shr 16) and 0xFF},${(argb shr 8) and 0xFF},${argb and 0xFF},${"%.3f".format(Locale.US, a)})"
    }

    private fun escape(s: String): String =
        if ('&' !in s && '<' !in s && '>' !in s && '"' !in s) s
        else s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

object ImageActions {
    class Picture(val bytes: ByteArray, val mime: String, val name: String)
    private const val SHARE_DIR = "shared-images"
    private val FILE_CLEAN = Regex("[^\\w-]")

    suspend fun load(url: String, referer: String?): Picture? = withContext(Dispatchers.IO) {
        val (bytes, declared) = if (url.startsWith("data:")) {
            val comma = url.indexOf(',').takeIf { it >= 0 } ?: return@withContext null
            val head = url.substring(5, comma)
            val b = runCatching { if (head.endsWith(";base64")) Base64.decode(url.substring(comma + 1), Base64.DEFAULT) else Uri.decode(url.substring(comma + 1)).toByteArray() }.getOrNull() ?: return@withContext null
            b to head.substringBefore(';').ifBlank { null }
        } else Graph.get().readerImages.download(url, referer)?.let { it.bytes to it.mime } ?: return@withContext null
        if (bytes.isEmpty()) return@withContext null
        val mime = declared?.takeIf { it.startsWith("image/") } ?: sniff(bytes) ?: "image/jpeg"
        val last = if (url.startsWith("data:")) "" else Uri.parse(url).lastPathSegment.orEmpty()
        val base = last.substringBeforeLast('.').replace(FILE_CLEAN, "_").take(60).ifBlank { "image_${System.currentTimeMillis()}" }
        Picture(bytes, mime, "$base.${extension(mime)}")
    }

    suspend fun save(context: Context, picture: Picture): Boolean = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, picture.name); put(MediaStore.Images.Media.MIME_TYPE, picture.mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Runnel"); put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
            try {
                resolver.openOutputStream(uri)!!.use { it.write(picture.bytes) }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
        }.isSuccess
    }

    suspend fun share(context: Context, picture: Picture): Boolean {
        val uri = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, SHARE_DIR).apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(dir, picture.name).apply { writeBytes(picture.bytes) })
            }.getOrNull()
        } ?: return false
        val send = Intent(Intent.ACTION_SEND).setType(picture.mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri(null, uri) }
        return runCatching { context.startActivity(Intent.createChooser(send, null)) }.isSuccess
    }

    private fun extension(mime: String) = when (mime.lowercase()) {
        "image/png" -> "png"; "image/gif" -> "gif"; "image/webp" -> "webp"; "image/avif" -> "avif"; "image/svg+xml" -> "svg"; "image/bmp" -> "bmp"; else -> "jpg"
    }

    private fun sniff(b: ByteArray): String? = when {
        b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
        b.size >= 4 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() -> "image/gif"
        b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        else -> null
    }
}
