package io.github.xccxcxxc.runnel.ui.settings

import android.content.*
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.xccxcxxc.runnel.*
import io.github.xccxcxxc.runnel.R
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.FeedEntity
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.sync.Opml
import io.github.xccxcxxc.runnel.ui.components.*
import io.github.xccxcxxc.runnel.ui.home.TextPrompt
import io.github.xccxcxxc.runnel.ui.syncedAgo
import io.github.xccxcxxc.runnel.ui.theme.*
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.*

private sealed class SettingsPage(val title: String) {
    data object Root : SettingsPage("设置")
    data class AccountPage(val id: String) : SettingsPage("账号")
    data class ReaderViewPage(val id: String) : SettingsPage("Reader View")
    data class OfflineImagesPage(val id: String) : SettingsPage("离线图片")
    data object General : SettingsPage("通用"); data object Appearance : SettingsPage("外观")
    data object Reading : SettingsPage("阅读"); data object Animations : SettingsPage("动画")
    data object Gestures : SettingsPage("手势"); data object Performance : SettingsPage("手感与性能")
    data object Licenses : SettingsPage("开源许可")
}

@Composable
private fun DividedSection(title: String? = null, footer: String? = null, vararg rows: @Composable () -> Unit) {
    GroupedSection(title, footer) { rows.forEachIndexed { i, row -> if (i > 0) RowDivider(); row() } }
}

@Composable
fun SettingsSheet(onDone: () -> Unit, onAddAccount: () -> Unit, onRemoveAccount: (String) -> Unit) {
    val scope = rememberCoroutineScope(); val pages = remember { SheetPages<SettingsPage>(SettingsPage.Root, scope) }
    SheetPageHost(pages) { page ->
        SheetPage(
            title = page.title, subtitle = (page as? SettingsPage.AccountPage)?.let { Graph.get().prefs.account(it.id) }?.takeIf { it.isRemote }?.username,
            leading = { if (page != SettingsPage.Root) BarButton(RunnelIcons.Back, "返回", onClick = pages::pop) },
            trailing = { BarTextButton("完成", color = Runnel.colors.accent, style = Runnel.type.headline, onClick = onDone) },
        ) {
            when (page) {
                SettingsPage.Root -> rootPage(pages::push, onAddAccount)
                is SettingsPage.AccountPage -> item("account") { AccountPage(page.id, onRemoveAccount, pages::push) }
                is SettingsPage.ReaderViewPage -> item("readerView") { ReaderViewPage(page.id) }
                is SettingsPage.OfflineImagesPage -> item("offlineImages") { OfflineImagesPage(page.id) }
                SettingsPage.General -> item("general") { GeneralPage() }; SettingsPage.Appearance -> item("appearance") { AppearancePage() }
                SettingsPage.Reading -> item("reading") { ReadingPage() }; SettingsPage.Animations -> item("animations") { AnimationsPage() }
                SettingsPage.Gestures -> item("gestures") { GesturesPage() }; SettingsPage.Performance -> item("performance") { PerformancePage() }
                SettingsPage.Licenses -> item("licenses") { LicensesPage() }
            }
        }
    }
}

private fun LazyListScope.rootPage(open: (SettingsPage) -> Unit, onAddAccount: () -> Unit) {
    item("account") {
        val accounts by Graph.get().prefs.accounts.collectAsStateWithLifecycle()
        GroupedSection("账号") {
            for (a in accounts) { NavRow(a.displayName, value = a.username.takeIf { a.isRemote }) { open(SettingsPage.AccountPage(a.id)) }; RowDivider() }
            GroupedRow("添加账号…", titleColor = Runnel.colors.accent, onClick = onAddAccount)
        }
    }
    item("sections") {
        DividedSection(null, null, { NavRow("通用") { open(SettingsPage.General) } }, { NavRow("外观") { open(SettingsPage.Appearance) } }, { NavRow("阅读") { open(SettingsPage.Reading) } }, { NavRow("动画") { open(SettingsPage.Animations) } }, { NavRow("手势") { open(SettingsPage.Gestures) } }, { NavRow("手感与性能") { open(SettingsPage.Performance) } })
    }
    item("about") {
        DividedSection(null, null, { GroupedRow("版本", value = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})") }, { NavRow("开源许可") { open(SettingsPage.Licenses) } })
        Text("Runnel — 跟手、流畅的 RSS 阅读器", style = Runnel.type.caption, color = Runnel.colors.tertiaryLabel, modifier = Modifier.padding(start = 32.dp, top = 16.dp))
    }
}

@Composable
private fun AccountPage(id: String, onRemove: (String) -> Unit, open: (SettingsPage) -> Unit) {
    val graph = Graph.get(); val session = graph.session(id) ?: return; val prefs = session.prefs
    val a by session.account.collectAsStateWithLifecycle()
    val settings by prefs.settings.collectAsStateWithLifecycle()
    val lastSync by session.sync.lastSyncAt.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope(); val context = LocalContext.current; val colors = Runnel.colors
    var editName by remember { mutableStateOf<String?>(null) }; var confirmRemove by remember { mutableStateOf(false) }
    val local = a.type == AccountType.LOCAL; val demo = a.type == AccountType.DEMO
    fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { val xml = Opml.build(a.displayName, session.db.rawFeedDao().allFolders(), session.db.rawFeedDao().allFeeds()); context.contentResolver.openOutputStream(uri)?.use { it.write(xml.toByteArray()) } ?: error("无法写入文件") }.isSuccess }
            toast(if (ok) "已导出订阅" else "导出失败")
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                val entries = withContext(Dispatchers.IO) { Opml.parse(context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("无法读取文件")) }
                if (entries.isEmpty()) error("文件里没有订阅源")
                entries.size to session.importOpml(entries)
            }.onSuccess { (total, added) -> toast(if (added == 0) "这 $total 个订阅源都已经订阅了" else "已导入 $added 个订阅源，正在更新") }
                .onFailure { toast("导入失败：${it.message ?: it.javaClass.simpleName}") }
        }
    }

    GroupedSection("常规") {
        GroupedRow("名称", value = a.displayName, onClick = { editName = a.description }); RowDivider()
        GroupedRow("类型", value = a.type.label)
        if (a.isRemote) { RowDivider(); GroupedRow("服务器", value = a.apiBase, valueColor = colors.tertiaryLabel) }
    }
    if (!demo) {
        GroupedSection("同步", footer = (if (local) "订阅源由这台设备自己抓取。" else "抓取订阅由服务器完成。") + "“打开时”：启动 App 或从后台切回前台且距上次同步满 1 小时时自动同步，绝不在后台定时刷新；“后台刷新”：打开时按需同步，并按所选间隔（1–6 小时）在后台定时同步（部分系统会限制后台）。") {
            PickerRow("同步", listOf(SyncMode.MANUAL to "手动", SyncMode.ON_START to "打开时", SyncMode.BACKGROUND to "后台刷新"), settings.syncMode) { m -> prefs.update { it.copy(syncMode = m) }; graph.scheduleBackgroundSync(id) }
            if (settings.syncMode == SyncMode.BACKGROUND) {
                RowDivider()
                PickerRow("后台同步间隔", SYNC_INTERVAL_OPTIONS.map { it to "${it / 60} 小时" }, normalizeSyncIntervalMinutes(settings.syncIntervalMinutes)) { m -> prefs.update { it.copy(syncIntervalMinutes = m) }; graph.scheduleBackgroundSync(id) }
            }
            RowDivider()
            PickerRow("保留已读文章", listOf(-1 to "一直保留", 0 to "不保留", 1 to "1 天", 2 to "2 天", 3 to "3 天", 7 to "1 周", 14 to "2 周", 30 to "1 个月"), settings.keepDays) { d -> prefs.update { it.copy(keepDays = d) } }
        }
    }
    DividedSection(
        "阅读", "开启“滚动时标为已读”后，向下滚动时滑出屏幕的文章会自动标为已读；向上滚动不会。",
        { NavRow("Reader View（全文）") { open(SettingsPage.ReaderViewPage(id)) } },
        { NavRow("离线图片") { open(SettingsPage.OfflineImagesPage(id)) } },
        { PickerRow("订阅源排序", listOf(SortSubs.ALPHA to "按名称", SortSubs.FEEDS_FIRST to "订阅源优先", SortSubs.FOLDERS_FIRST to "文件夹优先", SortSubs.UNREAD to "按未读数"), settings.sortSubs) { v -> prefs.update { it.copy(sortSubs = v) } } },
        { PickerRow("标记文章为已读", listOf(true to "打开时", false to "手动"), settings.markReadOnOpen) { v -> prefs.update { it.copy(markReadOnOpen = v) } } },
        { SwitchRow("滚动时标为已读", settings.markReadOnScroll) { v -> prefs.update { it.copy(markReadOnScroll = v) } } },
    )
    GroupedSection("订阅", footer = if (local) "导入别的阅读器导出的 OPML 文件：已经订阅的跳过，文件夹照原样建好。" else null) {
        if (session.canImportOpml) { GroupedRow("从 OPML 导入…", centered = true, onClick = { importLauncher.launch(arrayOf("*/*")) }); RowDivider() }
        GroupedRow("导出为 OPML…", centered = true, onClick = { exportLauncher.launch("Runnel.opml") })
    }
    GroupedSection("账号") {
        if (!demo) { GroupedRow("立即同步", value = syncedAgo(lastSync), titleColor = colors.accent, onClick = { session.sync.requestSync() }); RowDivider() }
        GroupedRow("移除账号…", centered = true, titleColor = colors.destructive, onClick = { confirmRemove = true })
    }

    editName?.let { text -> TextPrompt("账号名称", text, { editName = it }, { graph.prefs.setAccountDescription(id, text); editName = null }, { editName = null }) }
    if (confirmRemove) {
        val msg = when {
            a.isRemote -> "会移除这个账号，并清掉这台手机上缓存的订阅和文章。服务器上的数据不受影响。"
            local -> "这个账号的订阅源、文章和星标都只存在这台设备上，移除后无法恢复。可以先导出 OPML 备份订阅源。"
            else -> "会移除演示数据。"
        }
        ConfirmDialog("移除账号「${a.displayName}」？", msg, "移除", destructive = true, onConfirm = { confirmRemove = false; onRemove(id) }, onDismiss = { confirmRemove = false })
    }
}

@Composable
private fun FeedChecklist(
    id: String, bulkFooter: String? = null, topExtra: (@Composable () -> Unit)? = null,
    isChecked: (AccountSettings, String) -> Boolean,
    onChange: (AccountSession, List<FeedEntity>, (Set<String>) -> Set<String>) -> Unit,
) {
    val session = Graph.get().session(id) ?: return
    val settings by session.prefs.settings.collectAsStateWithLifecycle()
    val feeds by produceState(emptyList<FeedEntity>()) { value = withContext(Dispatchers.IO) { session.db.rawFeedDao().allFeeds() }.sortedBy { it.title.lowercase() } }
    topExtra?.invoke()
    DividedSection(
        null, bulkFooter,
        { GroupedRow("全选", centered = true, onClick = { onChange(session, feeds) { feeds.mapTo(HashSet()) { it.id } } }) },
        { GroupedRow("全不选", centered = true, onClick = { onChange(session, feeds) { emptySet() } }) },
    )
    if (feeds.isNotEmpty()) {
        GroupedSection("订阅源") {
            feeds.forEachIndexed { i, f -> if (i > 0) RowDivider(); CheckRow(f.title, isChecked(settings, f.id)) { onChange(session, feeds) { if (f.id in it) it - f.id else it + f.id } } }
        }
    }
}

@Composable
private fun ReaderViewPage(id: String) = FeedChecklist(
    id = id,
    topExtra = { GroupedSection(footer = "选择默认用 Reader View 打开的订阅源：打开这些订阅源的文章时会自动抓取原网页全文。") { PickerRow("默认提取器", listOf(Unit to "Readability"), Unit) {} } },
    isChecked = { s, fid -> s.autoReaderView(fid) },
    onChange = { session, feeds, selected ->
        if (feeds.isNotEmpty()) session.prefs.update { s ->
            val current = if (s.readerView == ReaderView.READABILITY) feeds.mapTo(HashSet()) { it.id } else s.readerViewFeeds
            s.copy(readerView = ReaderView.DEFAULT, readerViewFeeds = selected(current))
        }
    },
)

@Composable
private fun OfflineImagesPage(id: String) {
    val graph = Graph.get()
    val lifecycleOwner = LocalLifecycleOwner.current
    val used by produceState(0L, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { value = withContext(Dispatchers.IO) { graph.readerImages.usedBytes() }; delay(2_000) }
        }
    }
    val mb = { b: Long -> "%.0f MB".format(Locale.US, b / 1024.0 / 1024.0) }
    FeedChecklist(
        id = id,
        bulkFooter = "勾选的订阅源，每次同步后会把未读和加了星标的文章里的图片下载好，没网时打开也能看到。不限 Wi-Fi。图片缓存已用 ${mb(used)}，上限 ${mb(graph.readerImages.maxBytes)}，满了会先清掉最久没用的。",
        isChecked = { s, fid -> fid in s.offlineImageFeeds },
        onChange = { session, _, selected -> session.prefs.update { it.copy(offlineImageFeeds = selected(it.offlineImageFeeds)) }; session.offlineImages.requestPrefetch() },
    )
}

@Composable
private fun GeneralPage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle()
    GroupedSection("浏览器") { PickerRow("打开链接", listOf(OpenLinks.DEFAULT_BROWSER to "默认浏览器", OpenLinks.IN_APP to "应用内浏览器"), settings.openLinks) { v -> prefs.updateSettings { it.copy(openLinks = v) } } }
    DividedSection(
        "文章列表", "排序和分组会立即生效；在文章列表右上角也可以针对单个订阅源或文件夹单独覆盖。",
        { PickerRow("未读文章排序", listOf(true to "最旧优先", false to "最新优先"), settings.oldestFirstUnread) { v -> prefs.updateSettings { it.copy(oldestFirstUnread = v) } } },
        { PickerRow("全部与星标排序", listOf(false to "最新优先", true to "最旧优先"), settings.oldestFirstAll) { v -> prefs.updateSettings { it.copy(oldestFirstAll = v) } } },
        { PickerRow("分组方式", listOf(GroupBy.DATE to "日期", GroupBy.FEED to "订阅源", GroupBy.NONE to "不分组"), settings.groupBy) { v -> prefs.updateSettings { it.copy(groupBy = v) } } },
    )
    DividedSection(
        "全部标为已读", "“打开下一个订阅源”：全部标为已读后，直接打开下一个有内容的订阅源（或文件夹）；没有下一个就退回上一级。关闭时直接退回上一级。",
        { SwitchRow("操作前先询问", settings.markAllAsk) { v -> prefs.updateSettings { it.copy(markAllAsk = v) } } },
        { SwitchRow("全部已读后打开下一个订阅源", settings.markAllOpenNext) { v -> prefs.updateSettings { it.copy(markAllOpenNext = v) } } },
        { PickerRow("按钮位置", listOf(false to "右边", true to "左边"), settings.markAllButtonLeft) { left -> prefs.updateSettings { it.copy(markAllButtonLeft = left) } } },
    )
}

@Composable
private fun AppearancePage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle()
    DividedSection(
        "常规", null,
        { PickerRow("主题", listOf(ThemeMode.SYSTEM to "跟随系统", ThemeMode.LIGHT to "浅色", ThemeMode.DARK to "深色"), settings.theme) { v -> prefs.updateSettings { it.copy(theme = v) } } },
        { SwitchRow("订阅源图标灰度显示", settings.grayFavicons) { v -> prefs.updateSettings { it.copy(grayFavicons = v) } } },
    )
    AppIconSection()
    DividedSection(
        "文字", null,
        { PickerRow("App 字体", listOf(AppFont.SANS to "无衬线", AppFont.SERIF to "衬线"), settings.appFont) { v -> prefs.updateSettings { it.copy(appFont = v) } } },
        { SwitchRow("使用系统字号", settings.useSystemFontSize) { v -> prefs.updateSettings { it.copy(useSystemFontSize = v) } } },
        { SliderRow("大小", settings.appFontStep.toFloat(), 0f..4f, steps = 3, display = FontStepLabels[settings.appFontStep.coerceIn(0, 4)], enabled = !settings.useSystemFontSize) { v -> prefs.updateSettings { it.copy(appFontStep = v.toInt()) } } },
    )
    DividedSection(
        "显示数量", null,
        { SwitchRow("星标列表", settings.countStarred) { v -> prefs.updateSettings { it.copy(countStarred = v) } } },
        { SwitchRow("未读列表", settings.countUnread) { v -> prefs.updateSettings { it.copy(countUnread = v) } } },
        { SwitchRow("全部文章列表", settings.countAll) { v -> prefs.updateSettings { it.copy(countAll = v) } } },
    )
    DividedSection(
        "文章列表", null,
        { PickerRow("图片预览", listOf(ImagePreview.NONE to "关闭", ImagePreview.SMALL to "小", ImagePreview.MEDIUM to "中", ImagePreview.LARGE to "大"), settings.imagePreview) { v -> prefs.updateSettings { it.copy(imagePreview = v) } } },
        { SwitchRow("显示订阅源图标", settings.showFavicons) { v -> prefs.updateSettings { it.copy(showFavicons = v) } } },
        { SwitchRow("文字预览", settings.textPreview) { v -> prefs.updateSettings { it.copy(textPreview = v) } } },
    )
}

@Composable
private fun ReadingPage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle()
    GroupedSection(footer = "Reader View 抓取原网页并提取全文用的方式（目前只有 Readability）。哪些订阅源默认用 Reader View 打开，在 设置 → 账号 → Reader View 里选；阅读页底栏的“全文”按钮随时可以手动切换。") {
        PickerRow("Reader View", listOf(Unit to "Readability"), Unit) {}
    }
    ReaderStyleSections(compact = false)
    GroupedSection("行为", footer = "“读完后进入下一个订阅源”：在阅读页读到该来源的最后一篇后继续上拉，会把当前订阅源（或文件夹）的文章全部标为已读，并打开下一个有内容的来源。") {
        SwitchRow("读完后进入下一个订阅源", settings.autoNextFeed) { v -> prefs.updateSettings { it.copy(autoNextFeed = v) } }
    }
    ReaderStyleReset()
}

@Composable
private fun GesturesPage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle()
    val kinds = listOf(SwipeKind.NONE to "无", SwipeKind.TOGGLE_READ to "切换已读", SwipeKind.TOGGLE_STAR to "切换星标", SwipeKind.OPEN_BROWSER to "在默认浏览器打开", SwipeKind.SHARE to "分享", SwipeKind.ACTION_SHEET to "操作菜单")
    DividedSection("文章列表", null, { PickerRow("右滑", kinds, settings.swipeRight) { v -> prefs.updateSettings { it.copy(swipeRight = v) } } }, { PickerRow("左滑", kinds, settings.swipeLeft) { v -> prefs.updateSettings { it.copy(swipeLeft = v) } } })
    GroupedSection(footer = "列表已经到底时继续往上拉，出现提示并震动后松手就会执行，然后离开这个列表。“进入下一个订阅源”会先把这个列表的未读全部标为已读（不询问）。“全部标为已读”遵守 通用 → 全部标为已读 的设置（先询问、打开下一个订阅源）；没有未读时直接离开。") {
        PickerRow("从底部上拉", listOf(PullBottom.NONE to "无", PullBottom.NEXT_FEED to "进入下一个订阅源", PullBottom.MARK_ALL_READ to "全部标为已读"), settings.pullBottom) { v -> prefs.updateSettings { it.copy(pullBottom = v) } }
    }
    GroupedSection("阅读页") { SwitchRow("拉动切换上一篇/下一篇", settings.pullToSwitch) { v -> prefs.updateSettings { it.copy(pullToSwitch = v) } } }
}

@Composable
private fun AnimationsPage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle()
    GroupedSection("常规", footer = "速度会影响页面转场、底部表单、翻页等所有弹簧动画。") {
        PickerRow("速度", listOf(AnimSpeed.SLOW to "慢", AnimSpeed.DEFAULT to "默认", AnimSpeed.FAST to "快", AnimSpeed.FASTER to "更快"), settings.animSpeed) { v -> prefs.updateSettings { it.copy(animSpeed = v) } }
    }
    GroupedSection("文章") { SwitchRow("上一篇/下一篇", settings.animArticleSwitch) { v -> prefs.updateSettings { it.copy(animArticleSwitch = v) } } }
    GroupedSection("列表") { SwitchRow("列表加载", settings.animListLoad) { v -> prefs.updateSettings { it.copy(animListLoad = v) } } }
}

@Composable
private fun PerformancePage() {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle(); val context = LocalContext.current
    DividedSection(
        null, "柔和惯性：快速滑动后滑行更远、减速更柔和。最高刷新率：请求屏幕支持的最高刷新率（如 120Hz）。列表提前预加载：空闲时提前排版屏幕外约一屏的文章行，高速滑动更顺滑；如遇快速滑动点击错位可关闭对比（重新进入列表生效）。",
        { SwitchRow("柔和惯性滚动", settings.iosFling) { v -> prefs.updateSettings { it.copy(iosFling = v) } } },
        { SwitchRow("使用最高刷新率", settings.maxRefreshRate) { v -> prefs.updateSettings { it.copy(maxRefreshRate = v) } } },
        { SwitchRow("列表提前预加载", settings.listPrefetch) { v -> prefs.updateSettings { it.copy(listPrefetch = v) } } },
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) { delay(1000); tick++ }
        }
    }
    val stats = remember(tick) { PerfMonitor.snapshot() }
    GroupedSection("帧统计", footer = "统计本次启动以来的帧（JankStats）。反馈卡顿时，先点“重新统计”，操作一段时间后把这里的数字截图发给开发者。") {
        GroupedRow("总帧数", value = stats.total.toString()); RowDivider()
        GroupedRow("卡顿帧", value = "${stats.janky}（${"%.2f".format(stats.jankPercent)}%）"); RowDivider()
        GroupedRow("最慢一帧", value = "${"%.1f".format(stats.worstMs)} ms"); RowDivider()
        GroupedRow("刷新率", value = "${"%.0f".format(stats.refreshRate)} Hz")
        for ((name, st, worst) in remember(tick) { PerfMonitor.perScreenSnapshot() }) { RowDivider(); GroupedRow("· ${screenLabel(name)}", value = "${st.janky}/${st.total} 帧卡顿，最慢 ${"%.0f".format(worst)} ms") }
        RowDivider()
        GroupedRow("重新统计", titleColor = Runnel.colors.accent, onClick = { PerfMonitor.reset() })
    }
    val byAction = remember(tick) { PerfMonitor.perActionSnapshot() }
    if (byAction.isNotEmpty()) GroupedSection("按操作") { byAction.forEachIndexed { i, (name, st, worst) -> if (i > 0) RowDivider(); GroupedRow(name, value = "${st.janky}/${st.total} 帧卡顿，最慢 ${"%.0f".format(worst)} ms") } }
    val recent = remember(tick) { PerfMonitor.recentJanks() }
    if (recent.isNotEmpty()) {
        val clock = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
        GroupedSection("最近卡顿", footer = "最多记 12 次，新的在前：时间、页面、当时在做什么、这一帧的时长。") {
            recent.forEachIndexed { i, e -> if (i > 0) RowDivider(); GroupedRow("${clock.format(Date(e.timeMillis))}  ${screenLabel(e.screen)} · ${e.action}", value = "${"%.0f".format(e.ms)} ms") }
        }
    }
    val clicks = remember(tick) { PerfMonitor.recentListClicks() }
    val blocked = clicks.count { it.outcome.startsWith("BLOCK") }
    GroupedSection("点击诊断日志", footer = "记录最近 40 次文章列表点击（含可见区间、滚动态和异常拦截）。如复现点击错位，点“复制点击日志”直接粘贴发给开发者即可。") {
        GroupedRow("已记录点击", value = if (blocked > 0) "${clicks.size} 次（拦截 $blocked 次）" else "${clicks.size} 次"); RowDivider()
        GroupedRow("复制点击日志", titleColor = Runnel.colors.accent, onClick = {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("RunnelClick", PerfMonitor.formatClickLog(settings.listPrefetch, settings.iosFling)))
            Toast.makeText(context, "已复制点击日志", Toast.LENGTH_SHORT).show()
        })
        if (clicks.isNotEmpty()) { RowDivider(); GroupedRow("清空点击日志", titleColor = Runnel.colors.secondaryLabel, onClick = { PerfMonitor.clearClickLog(); tick++ }) }
    }
}

private fun screenLabel(name: String) = when (name) {
    "Home" -> "首页"; "Articles" -> "文章列表"; "Reader" -> "阅读页"; "Settings" -> "设置"; "AddFeed" -> "添加订阅"; "Search" -> "搜索"; "Login" -> "登录"; "Accounts" -> "账号列表"; else -> name
}

@Composable
fun ReaderStyleSections(compact: Boolean) {
    val prefs = Graph.get().prefs; val settings by prefs.settings.collectAsStateWithLifecycle(); val colors = Runnel.colors
    fun title(t: String) = if (compact) null else t
    if (compact) {
        GroupedSection { PickerRow("主题", listOf(ThemeMode.SYSTEM to "跟随系统", ThemeMode.LIGHT to "浅色", ThemeMode.DARK to "深色"), settings.theme) { v -> prefs.updateSettings { it.copy(theme = v) } } }
        DividedSection(null, null, { SwitchRow("自动隐藏/显示栏", settings.autoHideBars) { v -> prefs.updateSettings { it.copy(autoHideBars = v) } } }, { SwitchRow("彩色链接", settings.coloredLinks) { v -> prefs.updateSettings { it.copy(coloredLinks = v) } } }, { SwitchRow("增加对比度", settings.highContrast) { v -> prefs.updateSettings { it.copy(highContrast = v) } } })
    } else {
        GroupedSection("工具栏") { SwitchRow("自动隐藏/显示栏", settings.autoHideBars) { v -> prefs.updateSettings { it.copy(autoHideBars = v) } } }
        DividedSection("颜色", null, { SwitchRow("彩色链接", settings.coloredLinks) { v -> prefs.updateSettings { it.copy(coloredLinks = v) } } }, { SwitchRow("增加对比度", settings.highContrast) { v -> prefs.updateSettings { it.copy(highContrast = v) } } })
    }
    DividedSection(
        title("文字"), null,
        { PickerRow("字体", listOf(ReaderFont.DEFAULT to "默认", ReaderFont.SERIF to "衬线", ReaderFont.MONO to "等宽"), settings.readerFont) { v -> prefs.updateSettings { it.copy(readerFont = v) } } },
        { SwitchRow("使用默认字号", settings.useDefaultFontSize) { v -> prefs.updateSettings { it.copy(useDefaultFontSize = v) } } },
        { SliderRow(if (compact) "字号" else "大小", settings.readerFontSize.toFloat(), 14f..32f, steps = 17, display = settings.readerFontSize.toString(), enabled = !settings.useDefaultFontSize) { v -> prefs.updateSettings { it.copy(readerFontSize = v.toInt()) } } },
        { SliderRow("行距", settings.readerLineSpacing, 1.2f..2.4f, steps = 11, display = "%.1f".format(settings.readerLineSpacing)) { v -> prefs.updateSettings { it.copy(readerLineSpacing = Math.round(v * 10) / 10f) } } },
    )
    DividedSection(
        title("标题"), null,
        { SwitchRow("标题使用系统字体", settings.titleSystemFont) { v -> prefs.updateSettings { it.copy(titleSystemFont = v) } } },
        { SliderRow(if (compact) "标题大小" else "大小", settings.titleScale, 1.0f..2.2f, steps = 11, display = "%.1f".format(settings.titleScale)) { v -> prefs.updateSettings { it.copy(titleScale = Math.round(v * 10) / 10f) } } },
        {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
                SquareToggleGroup(listOf(true), settings.titleBold, { prefs.updateSettings { it.copy(titleBold = !it.titleBold) } }) { _, on -> Text("B", style = Runnel.type.headline.copy(fontWeight = FontWeight.Black), color = if (on) Color.White else colors.secondaryLabel) }
                SquareToggleGroup(listOf(false, true), settings.titleUppercase, { v -> prefs.updateSettings { it.copy(titleUppercase = v) } }) { upper, on -> Text(if (upper) "ABC" else "Abc", style = Runnel.type.callout, color = if (on) Color.White else colors.secondaryLabel) }
                SquareToggleGroup(listOf(false, true), settings.titleCenter, { v -> prefs.updateSettings { it.copy(titleCenter = v) } }) { center, on -> Icon(if (center) RunnelIcons.AlignCenter else RunnelIcons.AlignLeft, if (center) "居中" else "左对齐", tint = if (on) Color.White else colors.secondaryLabel, modifier = Modifier.padding(2.dp)) }
            }
        },
    )
}

@Composable
fun ReaderStyleReset() {
    val prefs = Graph.get().prefs; var confirm by remember { mutableStateOf(false) }
    GroupedSection { GroupedRow("恢复默认设置…", titleColor = Runnel.colors.destructive, onClick = { confirm = true }) }
    if (confirm) {
        ConfirmDialog("恢复阅读设置的默认值？", "只会重置阅读样式（栏、颜色、字体、字号、行距、标题样式），不影响其他设置。", "恢复默认", destructive = true, onConfirm = {
            confirm = false; val d = Settings()
            prefs.updateSettings { it.copy(autoHideBars = d.autoHideBars, coloredLinks = d.coloredLinks, highContrast = d.highContrast, readerFont = d.readerFont, useDefaultFontSize = d.useDefaultFontSize, readerFontSize = d.readerFontSize, readerLineSpacing = d.readerLineSpacing, titleSystemFont = d.titleSystemFont, titleScale = d.titleScale, titleBold = d.titleBold, titleUppercase = d.titleUppercase, titleCenter = d.titleCenter) }
        }, onDismiss = { confirm = false })
    }
}

enum class AppIcon(val alias: String, val label: String, val enabledByDefault: Boolean, @param:DrawableRes val background: Int, @param:DrawableRes val foreground: Int) {
    RIPPLE("LauncherRipple", "涟漪", true, R.drawable.ic_launcher_background, R.drawable.ic_launcher_foreground),
    PAGE("LauncherPage", "页中溪", false, R.drawable.ic_launcher_page_background, R.drawable.ic_launcher_page_foreground);

    private fun component(context: Context) = ComponentName(context.packageName, "io.github.xccxcxxc.runnel.$alias")
    private fun isEnabled(context: Context): Boolean = when (context.packageManager.getComponentEnabledSetting(component(context))) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true; PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> enabledByDefault; else -> false
    }

    companion object {
        fun current(context: Context): AppIcon = entries.firstOrNull { it.isEnabled(context) } ?: RIPPLE
        fun set(context: Context, icon: AppIcon) {
            val pm = context.packageManager
            pm.setComponentEnabledSetting(icon.component(context), if (icon.enabledByDefault) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            entries.filter { it != icon }.forEach { pm.setComponentEnabledSetting(it.component(context), if (it.enabledByDefault) PackageManager.COMPONENT_ENABLED_STATE_DISABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP) }
        }
    }
}

@Composable
internal fun AppIconSection() {
    val context = LocalContext.current; var current by remember { mutableStateOf(AppIcon.current(context)) }
    GroupedSection("App 图标", footer = "换图标后桌面可能要过几秒才更新；有的桌面会把已放在主屏上的图标移走，需要从应用列表重新拖出来。") {
        AppIcon.entries.forEachIndexed { i, icon ->
            if (i > 0) RowDivider()
            Row(Modifier.fillMaxWidth().testTag("app_icon_${icon.name}").pressHighlight { if (icon != current) { AppIcon.set(context, icon); current = icon } }.heightIn(min = 46.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) { Image(painterResource(icon.background), null, Modifier.requiredSize(60.dp)); Image(painterResource(icon.foreground), null, Modifier.requiredSize(60.dp)) }
                Box(Modifier.width(12.dp)); Text(icon.label, style = Runnel.type.body, color = Runnel.colors.label, modifier = Modifier.weight(1f))
                if (icon == current) Icon(RunnelIcons.Check, "已选", tint = Runnel.colors.accent, modifier = Modifier.size(20.dp))
            }
        }
    }
}

private val dependencies = listOf(
    Triple("Miuix", "Apache-2.0", "https://github.com/compose-miuix-ui/miuix"), Triple("Readability4J", "Apache-2.0", "https://github.com/dankito/Readability4J"),
    Triple("OkHttp", "Apache-2.0", "https://github.com/square/okhttp"), Triple("Coil", "Apache-2.0", "https://github.com/coil-kt/coil"),
    Triple("jsoup", "MIT", "https://jsoup.org/"), Triple("AndroidX（Core、Lifecycle、Activity、WorkManager、Room 等）", "Apache-2.0", "https://developer.android.com/jetpack/androidx"),
    Triple("Jetpack Compose", "Apache-2.0", "https://developer.android.com/jetpack/compose"), Triple("Kotlin 与 kotlinx（协程、序列化）", "Apache-2.0", "https://github.com/Kotlin/kotlinx.coroutines"),
)

@Composable
internal fun LicensesPage() {
    val context = LocalContext.current
    fun openUrl(url: String) = runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    Column {
        GroupedSection(footer = "Runnel 是自由软件，按 GNU 通用公共许可证第 3 版（GPL-3.0）发布。你可以自由使用、修改和分发，分发修改版时需要同样以 GPL-3.0 公开源代码。本程序不提供任何担保。") {
            GroupedRow("Runnel", value = "GPL-3.0") { openUrl("https://github.com/xccxcxxc/runnel") }
        }
        GroupedSection("使用的开源项目") { dependencies.forEachIndexed { i, (name, lic, url) -> if (i > 0) RowDivider(); GroupedRow(name, value = lic) { openUrl(url) } } }
        for ((title, res) in listOf("Apache License 2.0" to R.raw.license_apache_2_0, "MIT License（jsoup）" to R.raw.license_mit_jsoup, "GNU General Public License v3.0（Runnel）" to R.raw.license_gpl_3_0)) {
            val text = remember(res) { context.resources.openRawResource(res).bufferedReader().use { it.readText() } }
            GroupedSection(title) { Text(text, style = Runnel.type.caption, color = Runnel.colors.secondaryLabel, modifier = Modifier.fillMaxWidth().padding(16.dp)) }
        }
    }
}
