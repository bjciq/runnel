package io.github.xccxcxxc.runnel.ui.home

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.xccxcxxc.runnel.*
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.*
import io.github.xccxcxxc.runnel.sync.*
import io.github.xccxcxxc.runnel.ui.*
import io.github.xccxcxxc.runnel.ui.components.*
import io.github.xccxcxxc.runnel.ui.nav.LocalNavEntry
import io.github.xccxcxxc.runnel.ui.theme.Runnel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Immutable data class FeedRow(val id: String, val title: String, val iconUrl: String?, val site: String?, val count: Int)
@Immutable data class FolderRow(val id: String, val title: String, val count: Int, val feeds: List<FeedRow>)

@Immutable
data class HomeModel(
    val filter: FilterMode, val sortSubs: SortSubs, val total: Int,
    val folders: List<FolderRow>, val looseFeeds: List<FeedRow>, val loaded: Boolean,
    val feedsFirst: Boolean = false, val orderedFeedIds: List<String> = emptyList(), val orderedFolderIds: List<String> = emptyList(),
)

class HomeState(session: AccountSession, scope: CoroutineScope) {
    val filter = MutableStateFlow(FilterMode.UNREAD)
    val collapsed = mutableStateMapOf<String, Boolean>()
    var foldersHidden by mutableStateOf(false)

    val model: StateFlow<HomeModel> = combine(
        session.repo.folders, session.repo.feeds, session.repo.counts(filter), filter, session.prefs.settings,
    ) { folders, feeds, counts, mode, settings ->
        val ordered = FeedOrdering.order(folders, feeds, counts, settings.sortSubs, hideEmpty = mode != FilterMode.ALL)
        fun toRow(f: FeedEntity) = FeedRow(f.id, f.title, f.iconUrl ?: f.localIcon?.takeIf(String::isNotEmpty), f.siteUrl, counts[f.id] ?: 0)
        HomeModel(
            filter = mode, sortSubs = settings.sortSubs, total = counts.values.sum(),
            folders = ordered.folders.map { FolderRow(it.folder.id, it.folder.title, it.count, it.feeds.map(::toRow)) },
            looseFeeds = ordered.loose.map(::toRow), loaded = true, feedsFirst = ordered.feedsFirst,
            orderedFeedIds = ordered.orderedFeeds.map { it.id }, orderedFolderIds = ordered.orderedFolders.map { it.id },
        )
    }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, HomeModel(FilterMode.UNREAD, SortSubs.FOLDERS_FIRST, 0, emptyList(), emptyList(), loaded = false))
}

@Composable
fun HomeScreen(
    onBack: () -> Unit, onOpen: (ArticleSource, FilterMode, SourceSequence?) -> Unit,
    onSearch: () -> Unit, onAdd: () -> Unit, onEditFeed: (String) -> Unit,
) {
    val graph = Graph.get(); val session = LocalAccount.current; val entry = LocalNavEntry.current
    val state = entry.retain("home") { HomeState(session, entry.scope) }
    val model by state.model.collectAsStateWithLifecycle()
    val sync by session.sync.state.collectAsStateWithLifecycle()
    val lastSync by session.sync.lastSyncAt.collectAsStateWithLifecycle()
    val account by session.account.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    val canManage = session.sync.canManageFeeds; val view = LocalView.current; val colors = Runnel.colors
    val editFeed = { id: String -> view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onEditFeed(id) }
    LaunchedEffect(session.id) { graph.prefs.lastAccountId = session.id }
    val showCounts = when (model.filter) { FilterMode.STARRED -> settings.countStarred; FilterMode.UNREAD -> settings.countUnread; FilterMode.ALL -> settings.countAll }
    val showFavicons = settings.showFavicons
    var sortMenuOpen by remember { mutableStateOf(false) }

    LargeTitleList(
        title = account.displayName,
        subtitle = (sync as? SyncState.Failed)?.let { "同步失败：${it.message}" } ?: syncedAgo(lastSync),
        subtitleColor = if (sync is SyncState.Failed) colors.destructive else null,
        listState = rememberLazyListState(), listModifier = Modifier.testTag("home_list"),
        navigation = { BarButton(RunnelIcons.Back, "账号", onClick = onBack) },
        actions = {
            BarButton(RunnelIcons.Sort, "订阅源排序", modifier = Modifier.testTag("home_sort_button")) { sortMenuOpen = true }
            BarButton(RunnelIcons.Search, "搜索", onClick = onSearch)
            if (canManage) BarButton(RunnelIcons.Plus, "添加订阅", onClick = onAdd)
        },
        refreshing = sync is SyncState.Running, syncProgress = (sync as? SyncState.Running)?.progress,
        onRefresh = { session.sync.requestSync() },
        bottomBar = { FilterBottomBar(model.filter, onChange = { state.filter.value = it }) },
        overlay = {
            val currentSort = session.prefs.settings.collectAsStateWithLifecycle().value.sortSubs
            TopMenuOverlay(
                visible = sortMenuOpen,
                sections = listOf(TopMenuSection(
                    title = "订阅源排序",
                    items = listOf(SortSubs.FOLDERS_FIRST to "文件夹优先", SortSubs.FEEDS_FIRST to "订阅源优先", SortSubs.ALPHA to "按名称", SortSubs.UNREAD to "按未读数")
                        .map { (o, l) -> TopMenuItem(l, checked = currentSort == o) { session.prefs.update { it.copy(sortSubs = o) } } },
                )),
                onDismiss = { sortMenuOpen = false },
            )
        },
    ) {
        item(key = "all", contentType = "source") {
            Row(Modifier.testTag("row_all").fillMaxWidth().pressHighlight(null, "all", { session.repo.prewarmList(ArticleSource.All, state.model.value.filter) }) { onOpen(ArticleSource.All, model.filter, null) }.height(52.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = when (model.filter) { FilterMode.UNREAD -> "未读"; FilterMode.STARRED -> "星标"; FilterMode.ALL -> "全部文章" }
                Text(label, style = Runnel.type.title, color = colors.label, modifier = Modifier.weight(1f))
                CountLabel(if (showCounts) model.total else 0)
            }
        }
        if (model.loaded && model.folders.isEmpty() && model.looseFeeds.isEmpty()) {
            item(key = "empty", contentType = "empty") {
                val empty = when (model.filter) {
                    FilterMode.UNREAD -> "没有未读文章"
                    FilterMode.STARRED -> "还没有星标文章"
                    FilterMode.ALL -> if (canManage) "还没有订阅，点右上角 + 添加" else "还没有订阅"
                }
                Text(empty, style = Runnel.type.subhead, color = colors.secondaryLabel, modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp), textAlign = TextAlign.Center)
            }
        }
        fun LazyListScope.feedItem(key: String, feed: FeedRow, indent: Boolean) = item(key = key, contentType = "feed") {
            val src = remember(feed.id, feed.title, feed.iconUrl) { ArticleSource.Feed(feed.id, feed.title, feed.iconUrl) }
            FeedRowView(feed, indent = indent, showCount = showCounts, showFavicon = showFavicons, onLongClick = if (canManage) ({ editFeed(feed.id) }) else null, onPressStart = { session.repo.prewarmList(src, state.model.value.filter) }) {
                val m = state.model.value; onOpen(src, m.filter, SourceSequence(m.filter, m.sortSubs, m.orderedFeedIds))
            }
        }
        val foldersBlock: LazyListScope.() -> Unit = {
            if (model.folders.isNotEmpty()) item(key = "folders_header", contentType = "header") { SectionHeader("文件夹", collapsed = state.foldersHidden) { state.foldersHidden = !state.foldersHidden } }
            if (!state.foldersHidden) for (folder in model.folders) {
                val open = state.collapsed[folder.id] != true
                item(key = "folder:${folder.id}", contentType = "folder") {
                    val src = remember(folder.id, folder.title) { ArticleSource.Folder(folder.id, folder.title) }
                    Row(Modifier.fillMaxWidth().pressHighlight(null, folder.id, { session.repo.prewarmList(src, state.model.value.filter) }) { val m = state.model.value; onOpen(src, m.filter, SourceSequence(m.filter, m.sortSubs, m.orderedFolderIds)) }.height(48.dp).padding(start = 8.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(44.dp).clickable(remember { MutableInteractionSource() }, indication = null) { state.collapsed[folder.id] = open }, contentAlignment = Alignment.Center) {
                            Icon(RunnelIcons.ChevronDown, if (open) "收起" else "展开", tint = colors.icon, modifier = Modifier.size(16.dp).graphicsLayer { rotationZ = if (open) 0f else -90f })
                        }
                        Text(folder.title, style = Runnel.type.body, color = colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (showCounts) CountLabel(folder.count)
                    }
                }
                if (open) for (feed in folder.feeds) feedItem("feed:${folder.id}:${feed.id}", feed, indent = true)
            }
        }
        val looseBlock: LazyListScope.() -> Unit = {
            if (model.looseFeeds.isNotEmpty()) {
                item(key = "feeds_header", contentType = "header") { SectionHeader("订阅源", collapsed = null) {} }
                for (feed in model.looseFeeds) feedItem("feed:${feed.id}", feed, indent = false)
            }
        }
        if (model.feedsFirst) { looseBlock(); foldersBlock() } else { foldersBlock(); looseBlock() }
    }
}

@Composable
private fun SectionHeader(text: String, collapsed: Boolean?, onToggle: () -> Unit) {
    val colors = Runnel.colors
    Row(
        Modifier.fillMaxWidth().then(if (collapsed != null) Modifier.clickable(remember { MutableInteractionSource() }, indication = null, onClick = onToggle) else Modifier)
            .padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Runnel.type.title, color = colors.label, modifier = Modifier.weight(1f))
        if (collapsed != null) Icon(RunnelIcons.ChevronDown, null, tint = colors.icon, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = if (collapsed) -90f else 0f })
    }
}

@Composable
private fun FeedRowView(feed: FeedRow, indent: Boolean, showCount: Boolean, showFavicon: Boolean, onLongClick: (() -> Unit)?, onPressStart: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().pressHighlight(onLongClick, feed.id, onPressStart, onClick).height(46.dp).padding(start = if (indent) 52.dp else 20.dp, end = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showFavicon) { FeedIcon(feed.title, feed.iconUrl, size = 22.dp, site = feed.site); Spacer(Modifier.width(12.dp)) }
        Text(feed.title, style = Runnel.type.body, color = Runnel.colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (showCount) CountLabel(feed.count)
    }
}

@Composable private fun CountLabel(count: Int) { if (count > 0) Text(count.toString(), style = Runnel.type.body, color = Runnel.colors.secondaryLabel) }

@Immutable data class AccountRow(val account: Account, val unread: Int, val syncProgress: SyncProgress?) { val syncing: Boolean get() = syncProgress != null }

class AccountsState(graph: AppGraph, scope: CoroutineScope) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val rows: StateFlow<List<AccountRow>> = graph.accounts.flatMapLatest { list ->
        if (list.isEmpty()) return@flatMapLatest flowOf(emptyList())
        val perAccount = list.mapNotNull { a ->
            val s = graph.session(a.id) ?: return@mapNotNull null
            combine(s.db.rawArticleDao().observeUnreadTotal(), s.sync.state, s.account) { unread, sync, account -> AccountRow(account, unread, (sync as? SyncState.Running)?.progress) }
        }
        combine(perAccount) { it.toList() }
    }.stateIn(scope, SharingStarted.Eagerly, graph.accounts.value.map { AccountRow(it, 0, null) })
}

@Composable
fun AccountsScreen(onOpen: (String) -> Unit, onSettings: () -> Unit, onAdd: () -> Unit) {
    val graph = Graph.get()
    val entry = LocalNavEntry.current
    val state = entry.retain("accounts") { AccountsState(graph, entry.scope) }
    val rows by state.rows.collectAsStateWithLifecycle()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    val activeProgress = rows.firstNotNullOfOrNull { it.syncProgress }
    LargeTitleList(
        title = "账号", listState = rememberLazyListState(), listModifier = Modifier.testTag("accounts_list"),
        navigation = { BarButton(RunnelIcons.Settings, "设置", onClick = onSettings) },
        actions = { BarButton(RunnelIcons.Plus, "添加账号", onClick = onAdd) },
        refreshing = activeProgress != null, syncProgress = activeProgress,
        onRefresh = { graph.prefs.accounts.value.forEach { a -> graph.session(a.id)?.sync?.requestSync() } },
    ) {
        item(key = "top", contentType = "spacer") { Spacer(Modifier.height(8.dp)) }
        items(rows, key = { it.account.id }, contentType = { "account" }) { row ->
            val colors = Runnel.colors; val a = row.account; val liveProgress = row.syncProgress
            val subtitleText = if (liveProgress != null) liveProgress.format(rememberDisplayedCount(liveProgress)) else accountSubtitle(a)
            Row(Modifier.fillMaxWidth().pressHighlight { onOpen(a.id) }.height(64.dp).padding(horizontal = 20.dp).testTag("account_${a.id}"), verticalAlignment = Alignment.CenterVertically) {
                Icon(accountIcon(a.type), null, tint = colors.accent, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(a.displayName, style = Runnel.type.headline, color = colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitleText, style = if (liveProgress != null) Runnel.type.footnote.copy(fontFeatureSettings = "tnum") else Runnel.type.footnote, color = if (liveProgress != null) colors.accent else colors.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (settings.countUnread && row.unread > 0) Text(row.unread.toString(), style = Runnel.type.body, color = colors.secondaryLabel, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
}

fun accountIcon(type: AccountType) = when (type) { AccountType.LOCAL -> RunnelIcons.Device; AccountType.DEMO -> RunnelIcons.Sparkle; else -> RunnelIcons.Server }

fun accountSubtitle(a: Account): String = when {
    a.isRemote -> listOfNotNull(a.type.label, a.username.takeIf(String::isNotBlank)).joinToString(" · ")
    a.type == AccountType.LOCAL -> "订阅源由这台设备抓取"
    else -> "随机生成的文章，用来试用"
}

@Composable
fun AddFeedSheet(onDone: () -> Unit) {
    val session = LocalAccount.current; val colors = Runnel.colors; val scope = rememberCoroutineScope(); val focusManager = LocalFocusManager.current
    val folders by session.repo.folders.collectAsStateWithLifecycle(emptyList())
    var url by rememberSaveable { mutableStateOf("") }; var folder by remember { mutableStateOf<FolderRef?>(null) }
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }
    val remote = session.sync.canManageFeeds; val focus = remember { FocusRequester() }

    LaunchedEffect(remote) { if (remote) { delay(450); runCatching { focus.requestFocus() } } }
    fun close() { focusManager.clearFocus(); onDone() }
    fun add() {
        if (busy || !remote || url.isBlank()) return
        busy = true; error = null
        scope.launch { runCatching { session.sync.addFeed(url, folder) }.onSuccess { close() }.onFailure { error = it.message ?: it.javaClass.simpleName }; busy = false }
    }

    SheetPage(
        title = "添加订阅", leading = { BarTextButton("取消", color = colors.accent, onClick = ::close) },
        trailing = {
            if (busy) CircularProgressIndicator(Modifier.padding(horizontal = 18.dp).size(20.dp), color = colors.accent, strokeWidth = 2.dp)
            else BarTextButton("添加", color = colors.accent, style = Runnel.type.headline, enabled = remote && url.isNotBlank(), onClick = ::add)
        },
    ) {
        item(key = "url") {
            GroupedSection(footer = when {
                !remote -> "演示数据不能添加订阅。请在账号列表右上角添加本机账号，或连接自己的 FreshRSS、Miniflux。"
                session.type == AccountType.LOCAL -> "填订阅源地址，也可以直接填网站首页地址，会从网页里找到订阅源。"
                else -> "填订阅源地址，也可以直接填网站首页地址，服务器会从网页里找到订阅源。"
            }) { InputRow(url, { url = it; error = null }, placeholder = "https://example.com/feed", keyboard = KeyboardType.Uri, enabled = remote && !busy, focusRequester = focus, tag = "add_feed_url", onDone = ::add) }
            error?.let { Text(it, style = Runnel.type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = 32.dp, vertical = 10.dp)) }
        }
        if (remote) item(key = "folders") { FolderPicker(folders, folder) { folder = it } }
    }
}

@Composable
fun EditFeedSheet(feedId: String, onDone: () -> Unit) {
    val session = LocalAccount.current; val colors = Runnel.colors; val scope = rememberCoroutineScope(); val focusManager = LocalFocusManager.current
    val folders by session.repo.folders.collectAsStateWithLifecycle(emptyList())
    val loaded by produceState<Pair<FeedEntity, LocalFeedState?>?>(null, feedId) { value = withContext(Dispatchers.IO) { session.db.rawFeedDao().feed(feedId)?.let { it to session.db.localDao().state(feedId) } } }
    var title by remember { mutableStateOf("") }; var folder by remember { mutableStateOf<FolderRef?>(null) }
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }; var confirmUnsubscribe by remember { mutableStateOf(false) }
    val feed = loaded?.first

    LaunchedEffect(feed) { if (feed != null) { title = feed.title; folder = feed.folderId?.let { id -> FolderRef(id, folders.firstOrNull { it.id == id }?.title ?: id.substringAfterLast('/')) } } }
    fun close() { focusManager.clearFocus(); onDone() }
    fun run(block: suspend (FeedEntity) -> Unit) {
        val f = feed ?: return; if (busy) return; busy = true; error = null
        scope.launch { runCatching { block(f) }.onSuccess { close() }.onFailure { error = it.message ?: it.javaClass.simpleName }; busy = false }
    }

    SheetPage(
        title = "编辑订阅源",
        leading = { BarTextButton("取消", color = colors.accent, onClick = ::close) },
        trailing = {
            if (busy) CircularProgressIndicator(Modifier.padding(horizontal = 18.dp).size(20.dp), color = colors.accent, strokeWidth = 2.dp)
            else BarTextButton("完成", color = colors.accent, style = Runnel.type.headline, enabled = feed != null && title.isNotBlank()) { run { session.sync.editFeed(it, title.trim(), folder) } }
        },
    ) {
        if (feed == null) return@SheetPage
        item(key = "info") {
            val status = loaded?.second?.let { s ->
                when { s.error != null -> "上次更新失败（${relativeTime(s.checkedAt)}）：${s.error}"; s.checkedAt > 0 -> "上次更新：${relativeTime(s.checkedAt)}"; else -> "还没有更新过" }
            }
            GroupedSection(footer = status) {
                InputRow(title, { title = it }, enabled = !busy, tag = "edit_feed_title")
                feed.feedUrl?.let { RowDivider(); GroupedRow("地址", value = it, valueColor = colors.tertiaryLabel) }
            }
            error?.let { Text(it, style = Runnel.type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = 32.dp, vertical = 10.dp)) }
        }
        item(key = "folders") { FolderPicker(folders, folder) { folder = it } }
        item(key = "unsubscribe") { GroupedSection { GroupedRow("取消订阅…", centered = true, titleColor = colors.destructive, onClick = { confirmUnsubscribe = true }) } }
    }

    if (confirmUnsubscribe) {
        ConfirmDialog(
            title = "取消订阅「${feed?.title.orEmpty()}」？", text = "这个订阅源的文章（包括星标）会从这个账号里删除。",
            confirmLabel = "取消订阅", destructive = true, dismissLabel = "不取消",
            onConfirm = { confirmUnsubscribe = false; run { session.sync.unsubscribe(it) } }, onDismiss = { confirmUnsubscribe = false },
        )
    }
}

@Composable
fun FolderPicker(folders: List<FolderEntity>, selected: FolderRef?, onSelect: (FolderRef?) -> Unit) {
    val colors = Runnel.colors
    var naming by remember { mutableStateOf<String?>(null) }
    val extra = selected?.takeIf { s -> folders.none { it.id == s.id } }
    GroupedSection("文件夹") {
        CheckRow("无", selected == null) { onSelect(null) }
        for (f in folders) { RowDivider(); CheckRow(f.title, selected?.id == f.id) { onSelect(FolderRef(f.id, f.title)) } }
        if (extra != null) { RowDivider(); CheckRow(extra.title, true) {} }
        RowDivider()
        GroupedRow("新建文件夹…", titleColor = colors.accent, onClick = { naming = "" })
    }
    naming?.let { text ->
        TextPrompt("新建文件夹", text, { naming = it }, {
            naming = null
            val name = text.trim()
            if (name.isNotEmpty()) onSelect(folders.firstOrNull { it.title == name }?.let { FolderRef(it.id, it.title) } ?: FolderRef.named(name))
        }, { naming = null })
    }
}

@Composable
fun TextPrompt(title: String, value: String, onChange: (String) -> Unit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = Runnel.colors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) },
        text = {
            BasicTextField(
                value = value, onValueChange = onChange, singleLine = true,
                textStyle = Runnel.type.body.copy(color = colors.label), cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onConfirm() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("prompt_field"),
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("好", color = colors.accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = colors.icon) } },
        containerColor = colors.cell,
    )
}
