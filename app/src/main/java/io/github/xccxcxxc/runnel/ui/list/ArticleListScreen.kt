package io.github.xccxcxxc.runnel.ui.list

import androidx.collection.MutableLongIntMap
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import io.github.xccxcxxc.runnel.*
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.ArticleListItem
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.sync.SyncState
import io.github.xccxcxxc.runnel.ui.*
import io.github.xccxcxxc.runnel.ui.components.*
import io.github.xccxcxxc.runnel.ui.nav.*
import io.github.xccxcxxc.runnel.ui.reader.WebViewPool
import io.github.xccxcxxc.runnel.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

val ThumbSize = 72.dp

fun ImagePreview.thumbSize(): Dp? = when (this) {
    ImagePreview.NONE -> null; ImagePreview.SMALL -> 52.dp; ImagePreview.MEDIUM -> ThumbSize; ImagePreview.LARGE -> 96.dp
}

@Immutable
sealed interface ListRow {
    val key: String
    data class Header(val label: String) : ListRow { override val key get() = "h:$label" }
    data class Article(val item: ArticleListItem) : ListRow { override val key get() = "a:${item.id}" }
}

class LongIndex(capacity: Int) {
    private val map = MutableLongIntMap(capacity)
    internal operator fun set(id: Long, index: Int) { map[id] = index }
    operator fun get(id: Long): Int? = map.getOrDefault(id, -1).takeIf { it >= 0 }
}

class BuiltList(val items: List<ArticleListItem>, val rows: List<ListRow>) {
    val ids = ArrayList<Long>(items.size)
    val itemIndex = LongIndex(items.size)
    val rowIndex = LongIndex(items.size)
    init {
        for (i in items.indices) { val id = items[i].id; ids.add(id); itemIndex[id] = i }
        for (i in rows.indices) (rows[i] as? ListRow.Article)?.let { rowIndex[it.item.id] = i }
    }
}

@Immutable data class ListSortConfig(val sort: ArticleSort, val groupBy: GroupBy)
private class MenuTarget(val item: ArticleListItem, val top: Int)

class ArticleListState(
    private val graph: AppGraph, private val account: AccountSession, private val scope: CoroutineScope,
    val source: ArticleSource, initialFilter: FilterMode, val sequence: SourceSequence? = null,
) {
    var filter by mutableStateOf(initialFilter); private set
    var sortConfig by mutableStateOf(resolveSortConfig(initialFilter)); private set
    var built by mutableStateOf<BuiltList?>(null); private set
    var newCount by mutableIntStateOf(0); private set
    var session: ReaderSession? by mutableStateOf(null)
    var query by mutableStateOf(""); private set
    var filterOpen by mutableStateOf(false); private set
    var focusPending by mutableStateOf(false); private set

    private var raw: List<ArticleListItem>? = null
    private var pendingRaw: List<ArticleListItem>? = null
    private var rebuild: Job? = null

    private fun resolveSortConfig(mode: FilterMode = filter): ListSortConfig {
        val g = graph.prefs.settings.value; val a = account.prefs.settings.value
        return ListSortConfig(a.effectiveSort(source, mode, g), a.effectiveGroupBy(source, g))
    }

    init {
        val warm = account.repo.peekList(source, initialFilter)
        if (warm != null && warm.size <= 500) { raw = warm; built = buildOrdered(warm, sortConfig.sort, sortConfig.groupBy) } else reload()
        scope.launch {
            account.sync.dataVersion.drop(1).collect {
                val fresh = account.repo.loadList(source, filter)
                val current = raw.orEmpty().mapTo(HashSet()) { it.id }
                val added = fresh.count { it.id !in current }
                if (added > 0) { pendingRaw = fresh; newCount = added }
            }
        }
        scope.launch {
            combine(graph.prefs.settings, account.prefs.settings, snapshotFlow { filter }) { g, a, m ->
                ListSortConfig(a.effectiveSort(source, m, g), a.effectiveGroupBy(source, g))
            }.distinctUntilChanged().collect { cfg ->
                val changed = cfg != sortConfig
                sortConfig = cfg
                if (changed) raw?.let { list -> rebuild?.cancel(); rebuild = scope.launch { built = build(list, query, cfg) } }
            }
        }
    }

    private fun reload() {
        scope.launch {
            val list = account.repo.loadList(source, filter)
            raw = list
            val cfg = resolveSortConfig(filter)
            sortConfig = cfg; built = build(list, query, cfg)
        }
    }

    fun switchFilter(mode: FilterMode) {
        if (mode == filter) return
        filter = mode; sortConfig = resolveSortConfig(mode)
        built = null; raw = null; pendingRaw = null; newCount = 0; reload()
    }

    fun applyNew() {
        val fresh = pendingRaw ?: return
        pendingRaw = null; newCount = 0; raw = fresh
        rebuild?.cancel(); rebuild = scope.launch { built = build(fresh, query, resolveSortConfig()) }
    }

    fun openFilter() { filterOpen = true; focusPending = true }
    fun onFilterFocused() { focusPending = false }

    fun updateQuery(text: String) {
        query = text
        rebuild?.cancel()
        rebuild = scope.launch {
            if (text.isNotBlank()) delay(120)
            val list = raw ?: return@launch
            built = build(list, text, resolveSortConfig())
        }
    }

    fun closeFilter() { filterOpen = false; focusPending = false; if (query.isNotEmpty()) updateQuery("") }

    fun open(articleId: Long): ReaderSession? {
        val snapshot = built ?: return null
        val index = snapshot.itemIndex[articleId] ?: return null
        account.repo.prewarmReader(articleId)
        return ReaderSession(snapshot.ids, index, source, filter, sequence).also { session = it }
    }

    private suspend fun build(all: List<ArticleListItem>, q: String, cfg: ListSortConfig): BuiltList =
        withContext(Dispatchers.Default) { buildOrdered(filterItems(all, q), cfg.sort, cfg.groupBy) }

    companion object {
        fun buildOrdered(list: List<ArticleListItem>, sort: ArticleSort, groupBy: GroupBy): BuiltList {
            val sorted = if (sort == ArticleSort.OLDEST_FIRST) list.asReversed() else list
            val rows = ArrayList<ListRow>(sorted.size + 32)
            val ordered: List<ArticleListItem>
            when (groupBy) {
                GroupBy.DATE -> {
                    ordered = sorted
                    val zone = fastZone()
                    val nowMin = System.currentTimeMillis() / 60_000L
                    val todayEpoch = java.time.LocalDate.now(zone).toEpochDay()
                    var curStart = Long.MIN_VALUE; var curEnd = Long.MIN_VALUE; var last: String? = null
                    for (i in ordered.indices) {
                        val a = ordered[i]; val ts = a.publishedAt
                        if (ts < curStart || ts >= curEnd) {
                            val slot = resolveDaySlot(ts, nowMin, zone, todayEpoch)
                            curStart = slot.startMs; curEnd = slot.endMs
                            if (slot.label != last) { rows.add(ListRow.Header(slot.label)); last = slot.label }
                        }
                        rows.add(ListRow.Article(a))
                    }
                }
                GroupBy.FEED -> {
                    val groups = LinkedHashMap<String, ArrayList<ArticleListItem>>()
                    for (i in sorted.indices) sorted[i].let { groups.getOrPut(it.feedId) { ArrayList() }.add(it) }
                    val flat = ArrayList<ArticleListItem>(sorted.size)
                    for (items in groups.values) {
                        rows.add(ListRow.Header(items[0].feedTitle))
                        for (i in items.indices) items[i].let { flat.add(it); rows.add(ListRow.Article(it)) }
                    }
                    ordered = flat
                }
                GroupBy.NONE -> { ordered = sorted; for (i in ordered.indices) rows.add(ListRow.Article(ordered[i])) }
            }
            return BuiltList(ordered, rows)
        }

        private class WordMatcher(raw: String) {
            val lower = raw.lowercase()
            val caseless = lower.all { it.uppercaseChar() == it.lowercaseChar() }
            val c0Lo = lower[0]; val c0Hi = raw[0].uppercaseChar()

            fun matches(s: String): Boolean {
                if (caseless) return s.indexOf(lower) >= 0
                val n = lower.length; val limit = s.length - n; var i = 0
                while (i <= limit) {
                    val c = s[i]
                    if ((c == c0Lo || c == c0Hi || (c.code > 127 && c.equals(c0Lo, ignoreCase = true))) &&
                        (n == 1 || s.regionMatches(i + 1, lower, 1, n - 1, ignoreCase = true))
                    ) return true
                    i++
                }
                return false
            }
        }

        fun filterItems(list: List<ArticleListItem>, query: String): List<ArticleListItem> {
            if (query.isBlank()) return list
            val matchers = query.split(' ', '\u3000').filter { it.isNotEmpty() }.map(::WordMatcher).ifEmpty { return list }
            val out = ArrayList<ArticleListItem>(list.size)
            outer@ for (i in list.indices) {
                val a = list[i]
                for (m in matchers) if (!m.matches(a.title) && !m.matches(a.summary) && !m.matches(a.feedTitle)) continue@outer
                out.add(a)
            }
            return out
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ArticleListScreen(
    source: ArticleSource, filter: FilterMode, sequence: SourceSequence? = null,
    onBack: () -> Unit, onOpenArticle: (ReaderSession) -> Unit, onReplace: (ArticleSource, FilterMode, SourceSequence?) -> Unit,
) {
    val graph = Graph.get(); val entry = LocalNavEntry.current; val navigator = LocalNavigator.current; val account = LocalAccount.current
    val state = entry.retain("list") { ArticleListState(graph, account, entry.scope, source, filter, sequence) }
    val repo = account.repo; val flags = repo.flags; val scope = rememberCoroutineScope(); val colors = Runnel.colors
    val sync by account.sync.state.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    val accountSettings by account.prefs.settings.collectAsStateWithLifecycle()
    val listPrefetch = remember { graph.prefs.settings.value.listPrefetch }
    val listState = if (listPrefetch) rememberLazyListState(cacheWindow = LazyLayoutCacheWindow(ahead = 720.dp, behind = 240.dp)) else rememberLazyListState()
    val focusManager = LocalFocusManager.current; val context = LocalContext.current
    var confirmMarkAll by remember { mutableStateOf(false) }; var sortMenuOpen by remember { mutableStateOf(false) }
    val built = state.built
    if (built != null) SideEffect { entry.markContentReady() }

    FollowReader(state, listState)
    val thumbSize = settings.imagePreview.thumbSize()
    if (built != null && thumbSize != null) PrefetchThumbnails(listState, built.rows, thumbSize)
    if (accountSettings.markReadOnScroll && built != null) MarkReadOnScroll(listState, built.rows)
    LaunchedEffect(state.filter, state.query, state.sortConfig) { listState.scrollToItem(0) }

    val unreadInList by remember(built) { derivedStateOf { built?.let { flags.countUnread(it.items) } ?: 0 } }
    val subtitle = when {
        built == null -> " "
        state.filter == FilterMode.UNREAD -> "$unreadInList 篇未读"
        state.filter == FilterMode.STARRED -> "${built.items.size} 篇星标"
        else -> "${built.items.size} 篇文章"
    }

    fun liveItems() = state.built?.items.orEmpty()
    fun liveUnread() = flags.countUnread(liveItems())

    fun leave(openNext: Boolean, markRead: Boolean) {
        val before = liveItems().maxOfOrNull { it.publishedAt } ?: System.currentTimeMillis()
        val filtered = if (markRead && state.query.isNotBlank()) flags.unreadIds(liveItems()) else null
        val current = state.filter
        graph.scope.launch {
            val next = if (openNext) repo.nextSource(source, current, sequence) else null
            if (next != null) onReplace(next, current, sequence) else onBack()
            if (filtered != null) repo.setRead(filtered, true) else if (markRead) repo.markAllRead(source, before)
        }
    }
    fun markAllRead() {
        if (state.query.isNotBlank()) { graph.scope.launch { repo.setRead(flags.unreadIds(liveItems()), true) }; return }
        leave(openNext = graph.prefs.settings.value.markAllOpenNext, markRead = true)
    }
    fun requestMarkAll() {
        if (liveUnread() <= 0) return
        if (graph.prefs.settings.value.markAllAsk) confirmMarkAll = true else markAllRead()
    }
    val searchButton: @Composable () -> Unit = { BarButton(RunnelIcons.Search, "筛选", onClick = state::openFilter) }
    val markAllButton: @Composable () -> Unit = { BarButton(RunnelIcons.CheckAll, "全部标为已读", enabled = unreadInList > 0, onClick = ::requestMarkAll) }

    fun onPullRelease() {
        val s = graph.prefs.settings.value
        when (s.pullBottom) {
            PullBottom.NONE -> Unit
            PullBottom.NEXT_FEED -> leave(openNext = true, markRead = liveUnread() > 0)
            PullBottom.MARK_ALL_READ -> if (liveUnread() > 0 || state.query.isNotBlank()) requestMarkAll() else leave(openNext = s.markAllOpenNext, markRead = false)
        }
    }
    val pullHint = when {
        settings.pullBottom != PullBottom.NEXT_FEED -> "松手：全部标为已读"
        unreadInList > 0 -> "松手：标为已读，进入下一个订阅源"
        else -> "松手：进入下一个订阅源"
    }
    val pull = rememberPullFromBottom(listState, enabled = settings.pullBottom != PullBottom.NONE, onRelease = ::onPullRelease)
    var sheetFor by remember { mutableStateOf<ArticleListItem?>(null) }
    var menuFor by remember { mutableStateOf<MenuTarget?>(null) }
    fun openMenu(item: ArticleListItem, key: String) {
        val layout = listState.layoutInfo
        val info = layout.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        focusManager.clearFocus()
        menuFor = MenuTarget(item, info.offset - layout.viewportStartOffset)
    }
    val listAlpha = animateFloatAsState(if (!settings.animListLoad || built != null) 1f else 0f, tween(260), label = "listLoad")

    LargeTitleList(
        modifier = Modifier.nestedScroll(pull.connection), title = source.title, subtitle = subtitle, titleStyle = Runnel.type.listTitle,
        contentStart = if (settings.showFavicons) 45.dp else 20.dp, listState = listState, overscrollEffect = pull.overscroll,
        listModifier = Modifier.testTag("article_list").graphicsLayer { alpha = listAlpha.value },
        titleExtra = {
            AnimatedVisibility(visible = state.filterOpen, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                FilterField(
                    value = state.query, onValueChange = state::updateQuery,
                    onClear = { if (state.query.isNotEmpty()) state.updateQuery("") else { focusManager.clearFocus(); state.closeFilter() } },
                    onSubmit = { focusManager.clearFocus() }, focusPending = state.focusPending, onFocused = state::onFilterFocused,
                    modifier = Modifier.padding(start = 18.dp, end = 16.dp, bottom = 8.dp),
                )
            }
        },
        navigation = { BarButton(RunnelIcons.Back, "返回", onClick = onBack) },
        actions = {
            BarButton(RunnelIcons.Sort, "排序与分组", tint = if (accountSettings.hasListOverride(source)) colors.accent else colors.icon, modifier = Modifier.testTag("list_sort_button")) {
                focusManager.clearFocus(); sortMenuOpen = true
            }
        },
        refreshing = sync is SyncState.Running, syncProgress = (sync as? SyncState.Running)?.progress,
        onRefresh = { account.sync.requestSync() },
        bottomBar = { FilterBottomBar(state.filter, state::switchFilter, leading = if (settings.markAllButtonLeft) markAllButton else searchButton, trailing = if (settings.markAllButtonLeft) searchButton else markAllButton) },
        overlay = {
            val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + BarHeight + 8.dp
            val pullBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + ToolbarHeight + 20.dp
            val pullTint by animateColorAsState(if (pull.armed) colors.secondaryLabel else colors.tertiaryLabel, tween(120), label = "pullTint")
            Icon(
                if (settings.pullBottom == PullBottom.NEXT_FEED) RunnelIcons.PullChevron else RunnelIcons.Check, null, tint = pullTint,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = pullBottom + 40.dp).size(48.dp).graphicsLayer {
                    val p = pull.progress; alpha = p; scaleX = 0.7f + 0.3f * p; scaleY = scaleX; translationY = (1f - p) * 24.dp.toPx()
                },
            )
            AnimatedVisibility(pull.armed, enter = fadeIn() + scaleIn(initialScale = 0.9f), exit = fadeOut(), modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = pullBottom)) {
                Text(pullHint, style = Runnel.type.footnote, color = colors.label, modifier = Modifier.clip(RoundedCornerShape(50)).background(colors.highlight).padding(horizontal = 14.dp, vertical = 7.dp))
            }
            AnimatedVisibility(state.newCount > 0 && sync !is SyncState.Running, enter = fadeIn() + scaleIn(initialScale = 0.8f), exit = fadeOut() + scaleOut(targetScale = 0.8f), modifier = Modifier.align(Alignment.TopCenter).padding(top = top)) {
                Text(
                    "${state.newCount} 篇新文章", style = Runnel.type.footnote, color = Color.White,
                    modifier = Modifier.clip(RoundedCornerShape(50)).background(colors.icon).pressHighlight { state.applyNew(); scope.launch { listState.animateScrollToItem(0) } }.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
            menuFor?.let { target ->
                val item = target.item; val read = flags.read[item.id] ?: item.isRead; val starred = flags.starred[item.id] ?: item.isStarred
                val items = state.built?.items.orEmpty(); val index = state.built?.itemIndex?.get(item.id) ?: -1
                fun markSlice(part: List<ArticleListItem>) { val ids = flags.unreadIds(part); if (ids.isNotEmpty()) scope.launch { repo.setRead(ids, true) } }
                ContextMenuOverlay(
                    anchorTop = target.top,
                    groups = listOf(
                        listOf(
                            ContextMenuItem(if (read) "标为未读" else "标为已读", if (read) RunnelIcons.Circle else RunnelIcons.CircleOutline) { scope.launch { repo.setRead(listOf(item.id), !read) } },
                            ContextMenuItem(if (starred) "取消星标" else "加星标", if (starred) RunnelIcons.StarOutline else RunnelIcons.Star) { scope.launch { repo.setStarred(item.id, !starred) } },
                        ),
                        listOfNotNull(
                            if (index > 0) ContextMenuItem("将以上标为已读", RunnelIcons.ArrowUp) { markSlice(items.subList(0, index)) } else null,
                            if (index in 0 until items.lastIndex) ContextMenuItem("将以下标为已读", RunnelIcons.ArrowDown) { markSlice(items.subList(index + 1, items.size)) } else null,
                        ),
                        listOf(ContextMenuItem("分享…", RunnelIcons.Share) { scope.launch { repo.reader(item.id)?.let { ArticleActions.share(context, it.title, it.url) } } }),
                    ).filter { it.isNotEmpty() },
                    onClosed = { menuFor = null },
                ) { ArticleRow(item, read, starred, showFavicon = settings.showFavicons, showPreview = settings.textPreview, thumbSize = thumbSize) { menuFor = null; state.open(item.id)?.let(onOpenArticle) } }
            }
            val effectiveSort = accountSettings.effectiveSort(source, state.filter, settings)
            val effectiveGroup = accountSettings.effectiveGroupBy(source, settings)
            val hasOverride = accountSettings.hasListOverride(source)
            val scopeLabel = when (source) { ArticleSource.All -> "仅当前列表"; is ArticleSource.Folder -> "仅此文件夹"; is ArticleSource.Feed -> "仅此订阅源" }
            TopMenuOverlay(
                visible = sortMenuOpen,
                sections = buildList {
                    add(TopMenuSection(if (hasOverride) "排序 · $scopeLabel" else "排序 · 跟随全局", listOf(ArticleSort.NEWEST_FIRST to "最新优先", ArticleSort.OLDEST_FIRST to "最旧优先").map { (o, l) -> TopMenuItem(l, checked = effectiveSort == o) { account.prefs.update { it.withSourceSort(source, o) } } }))
                    add(TopMenuSection("分组", listOf(GroupBy.DATE to "按日期", GroupBy.FEED to "按订阅源", GroupBy.NONE to "不分组").map { (o, l) -> TopMenuItem(l, checked = effectiveGroup == o) { account.prefs.update { it.withSourceGroupBy(source, o) } } }))
                    if (hasOverride) add(TopMenuSection(items = listOf(
                        TopMenuItem("设为全局默认", accent = true) {
                            val liveMode = state.filter; val liveGlobal = graph.prefs.settings.value; val liveAcct = account.prefs.settings.value
                            val oldest = liveAcct.effectiveSort(source, liveMode, liveGlobal) == ArticleSort.OLDEST_FIRST
                            val curGroup = liveAcct.effectiveGroupBy(source, liveGlobal)
                            graph.prefs.updateSettings { if (liveMode == FilterMode.UNREAD) it.copy(oldestFirstUnread = oldest, groupBy = curGroup) else it.copy(oldestFirstAll = oldest, groupBy = curGroup) }
                            account.prefs.update { it.clearListOverride(source) }
                        },
                        TopMenuItem("恢复全局默认") { account.prefs.update { it.clearListOverride(source) } },
                    )))
                },
                onDismiss = { sortMenuOpen = false },
            )
        },
    ) {
        if (built != null && built.items.isEmpty()) {
            item(key = "empty", contentType = "empty") { Text(if (state.query.isNotBlank()) "没有找到“${state.query.trim()}”" else "这里没有文章", style = Runnel.type.subhead, color = colors.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp)) }
        }
        if (built != null) {
            items(built.rows, key = { it.key }, contentType = { r -> if (r is ListRow.Header) "header" else if ((r as ListRow.Article).item.thumbUrl != null && thumbSize != null) "row_thumb" else "row" }) { row ->
                when (row) {
                    is ListRow.Header -> Text(row.label, style = Runnel.type.groupHeader, color = colors.secondaryLabel, modifier = Modifier.fillMaxWidth().padding(start = if (settings.showFavicons) 45.dp else 20.dp, end = 20.dp, top = 22.dp, bottom = 4.dp))
                    is ListRow.Article -> {
                        val item = row.item; val read = flags.read[item.id] ?: item.isRead; val starred = flags.starred[item.id] ?: item.isStarred
                        fun swipe(kind: SwipeKind): SwipeAction? = when (kind) {
                            SwipeKind.TOGGLE_READ -> SwipeAction(if (read) RunnelIcons.Circle else RunnelIcons.CircleOutline, colors.readAction) { scope.launch { repo.setRead(listOf(item.id), !read) } }
                            SwipeKind.TOGGLE_STAR -> SwipeAction(if (starred) RunnelIcons.StarOutline else RunnelIcons.Star, colors.star) { scope.launch { repo.setStarred(item.id, !starred) } }
                            SwipeKind.OPEN_BROWSER -> SwipeAction(RunnelIcons.Compass, colors.readAction) { scope.launch { repo.reader(item.id)?.url?.let { ArticleActions.openInDefaultBrowser(context, it) } } }
                            SwipeKind.SHARE -> SwipeAction(RunnelIcons.Share, colors.accent) { scope.launch { repo.reader(item.id)?.let { ArticleActions.share(context, it.title, it.url) } } }
                            SwipeKind.ACTION_SHEET -> SwipeAction(RunnelIcons.More, colors.icon) { sheetFor = item }
                            SwipeKind.NONE -> null
                        }
                        SwipeRow(swipe(settings.swipeRight), swipe(settings.swipeLeft), if (menuFor?.item?.id == item.id) Modifier.alpha(0f) else Modifier, item.id) {
                            ArticleRow(item, read, starred, showFavicon = settings.showFavicons, showPreview = settings.textPreview, thumbSize = thumbSize, onLongClick = { openMenu(item, row.key) }, onPressStart = { if (!listState.isScrollInProgress) repo.prewarmReader(item.id) }) {
                                val visible = listState.layoutInfo.visibleItemsInfo
                                val rowIdx = state.built?.rowIndex?.get(item.id)?.plus(1) ?: -1
                                val vis = if (visible.isEmpty()) "vis=[]" else "vis=[${visible.first().index}(${visible.first().key})..${visible.last().index}(${visible.last().key})]"
                                val blocked = when {
                                    navigator?.transitioning == true -> "BLOCK_TRANSITION"
                                    listState.isScrollInProgress -> "BLOCK_SCROLLING"
                                    visible.isNotEmpty() && visible.none { it.key == row.key } -> "BLOCK_OFFSCREEN"
                                    else -> null
                                }
                                PerfMonitor.recordListClick(blocked ?: "OPEN", item.id, rowIdx, item.title, vis, listState.isScrollInProgress, listPrefetch)
                                if (blocked == null) { focusManager.clearFocus(); state.open(item.id)?.let(onOpenArticle) }
                            }
                        }
                    }
                }
            }
        }
    }

    sheetFor?.let { item ->
        val read = flags.read[item.id] ?: item.isRead; val starred = flags.starred[item.id] ?: item.isStarred
        fun withUrl(block: (String) -> Unit) = scope.launch { repo.reader(item.id)?.url?.let(block) }
        ActionSheet(item.title, listOf(
            SheetAction(if (read) "标为未读" else "标为已读") { scope.launch { repo.setRead(listOf(item.id), !read) } },
            SheetAction(if (starred) "取消星标" else "加星标") { scope.launch { repo.setStarred(item.id, !starred) } },
            SheetAction("在浏览器中打开") { withUrl { WebViewPool.openInBrowser(context, it.toUri()) } },
            SheetAction("分享") { scope.launch { repo.reader(item.id)?.let { ArticleActions.share(context, it.title, it.url) } } },
            SheetAction("复制链接") { withUrl { ArticleActions.copyLink(context, it) } },
        )) { sheetFor = null }
    }

    if (confirmMarkAll) {
        ConfirmDialog("全部标为已读？", (if (state.query.isNotBlank()) "筛选结果" else "「${source.title}」") + "中的 $unreadInList 篇未读文章将被标为已读。", "标为已读", onConfirm = { confirmMarkAll = false; markAllRead() }, onDismiss = { confirmMarkAll = false })
    }
}

@Composable
fun ArticleRow(
    item: ArticleListItem, read: Boolean, starred: Boolean, showFeed: Boolean = true, clock: Boolean = true,
    showFavicon: Boolean = true, showPreview: Boolean = true, thumbSize: Dp? = ThumbSize,
    onLongClick: (() -> Unit)? = null, onPressStart: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val colors = Runnel.colors
    Row(Modifier.fillMaxWidth().pressHighlight(onLongClick, item.id, onPressStart, onClick).padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 14.dp)) {
        if (showFavicon) { FeedIcon(item.feedTitle, item.feedIcon, size = 18.dp, site = item.feedSite, modifier = Modifier.padding(top = 2.dp)); Spacer(Modifier.width(8.dp)) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (showFeed) item.feedTitle else "", style = Runnel.type.footnote, color = colors.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (starred) { Spacer(Modifier.width(5.dp)); Icon(RunnelIcons.Star, "星标", tint = colors.star, modifier = Modifier.size(12.dp)) }
            }
            Spacer(Modifier.height(2.dp))
            Text(item.title, style = Runnel.type.articleTitle, color = if (read) colors.secondaryLabel else colors.label, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
            if (showPreview && item.summary.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                val s = item.summary
                Text(if (s.length <= 140) s else s.substring(0, if (s[139].isHighSurrogate()) 139 else 140), style = Runnel.type.subhead, color = if (read) colors.tertiaryLabel else colors.secondaryLabel, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth())
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(if (clock) clockTime(item.publishedAt) else relativeTime(item.publishedAt), style = Runnel.type.footnote, color = colors.secondaryLabel, maxLines = 1)
            if (item.thumbUrl != null && thumbSize != null) { Spacer(Modifier.height(8.dp)); Thumbnail(item.thumbUrl, size = thumbSize) }
        }
    }
}

@Composable
fun PrefetchThumbnails(listState: LazyListState, rows: List<ListRow>, size: Dp, ahead: Int = 14) {
    val context = LocalPlatformContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    LaunchedEffect(listState, rows, px) {
        val loader = SingletonImageLoader.get(context)
        val requested = HashSet<String>()
        var prevFirst = -1
        snapshotFlow {
            val v = listState.layoutInfo.visibleItemsInfo
            Triple(v.firstOrNull()?.index ?: 0, v.lastOrNull()?.index ?: 0, listState.isScrollInProgress)
        }.distinctUntilChanged().collectLatest { (first, last, scrolling) ->
            val jump = if (prevFirst < 0) 0 else kotlin.math.abs(first - prevFirst)
            prevFirst = first
            if (scrolling && jump > 2) delay(120)
            for (i in (first - ahead / 2)..(last + ahead)) {
                val url = (rows.getOrNull(i - 1) as? ListRow.Article)?.item?.thumbUrl ?: continue
                if (requested.add(url)) loader.enqueue(ImageRequest.Builder(context).data(url).size(px).build())
            }
        }
    }
}

@Composable
private fun FollowReader(state: ArticleListState, listState: LazyListState) {
    val session = state.session
    LaunchedEffect(session) {
        if (session == null) return@LaunchedEffect
        snapshotFlow { session.currentIndex }.drop(1).collect { index ->
            val built = state.built ?: return@collect
            val id = session.ids.getOrNull(index) ?: return@collect
            val target = (built.rowIndex[id] ?: return@collect) + 1
            val visible = listState.layoutInfo.visibleItemsInfo
            if (target <= (visible.firstOrNull()?.index ?: 0) || target >= (visible.lastOrNull()?.index ?: 0)) listState.scrollToItem(target, scrollOffset = -200)
        }
    }
}

@Composable
private fun MarkReadOnScroll(listState: LazyListState, rows: List<ListRow>) {
    val repo = LocalAccount.current.repo
    LaunchedEffect(listState, rows) {
        var marked = (listState.firstVisibleItemIndex - 1).coerceIn(0, rows.size)
        snapshotFlow { listState.firstVisibleItemIndex }.collect { first ->
            val passed = (first - 1).coerceIn(0, rows.size)
            if (passed < marked) { marked = passed; return@collect }
            if (passed - marked < 3) return@collect
            val ids = repo.flags.unreadIds(rows.subList(marked, passed).mapNotNull { (it as? ListRow.Article)?.item })
            marked = passed
            if (ids.isNotEmpty()) repo.setRead(ids, true)
        }
    }
}

@OptIn(FlowPreview::class)
class SearchState(account: AccountSession, scope: CoroutineScope) {
    val query = MutableStateFlow("")
    var results by mutableStateOf<List<ArticleListItem>?>(null); private set
    init { scope.launch { query.debounce(200).distinctUntilChanged().collect { q -> results = if (q.isBlank()) null else account.repo.search(q) } } }
}

@Composable
fun SearchScreen(onBack: () -> Unit, onOpenArticle: (ReaderSession) -> Unit) {
    val account = LocalAccount.current; val entry = LocalNavEntry.current
    val state = entry.retain("search") { SearchState(account, entry.scope) }
    val colors = Runnel.colors; val flags = account.repo.flags; val results = state.results
    var text by remember { mutableStateOf(state.query.value) }
    val focus = remember { FocusRequester() }; val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { if (text.isEmpty()) focus.requestFocus() }

    Box(Modifier.fillMaxSize().background(colors.background)) {
        val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + BarHeight + 8.dp
        LazyColumn(Modifier.fillMaxSize(), rememberLazyListState(), PaddingValues(top = top, bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp), flingBehavior = listFling()) {
            if (results != null && results.isEmpty()) item(key = "empty") { Text("没有找到“${state.query.value}”", style = Runnel.type.subhead, color = colors.secondaryLabel, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp)) }
            if (results != null) items(results, key = { it.id }, contentType = { if (it.thumbUrl != null) "row_thumb" else "row" }) { item ->
                ArticleRow(item, read = flags.read[item.id] ?: item.isRead, starred = flags.starred[item.id] ?: item.isStarred, showFeed = true, clock = false, onPressStart = { account.repo.prewarmReader(item.id) }) {
                    account.repo.prewarmReader(item.id); keyboard?.hide(); onOpenArticle(ReaderSession(results.map { it.id }, results.indexOf(item)))
                }
            }
        }
        Row(Modifier.fillMaxWidth().drawBehind { drawRect(colors.bar); drawLine(colors.separator, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f) }.windowInsetsPadding(WindowInsets.statusBars).height(BarHeight + 8.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(10.dp)).background(colors.highlight).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(RunnelIcons.Search, null, tint = colors.secondaryLabel, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                Box(Modifier.weight(1f)) {
                    if (text.isEmpty()) Text("搜索标题和摘要", style = Runnel.type.body, color = colors.tertiaryLabel)
                    BasicTextField(text, { text = it; state.query.value = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, textStyle = Runnel.type.body.copy(color = colors.label), cursorBrush = SolidColor(colors.icon), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }))
                }
            }
            BarTextButton("取消") { keyboard?.hide(); onBack() }
        }
    }
}
