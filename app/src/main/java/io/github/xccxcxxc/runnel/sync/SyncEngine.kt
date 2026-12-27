package io.github.xccxcxxc.runnel.sync

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.work.*
import io.github.xccxcxxc.runnel.Graph
import io.github.xccxcxxc.runnel.data.AccountPrefs
import io.github.xccxcxxc.runnel.data.AccountType
import io.github.xccxcxxc.runnel.data.SyncMode
import io.github.xccxcxxc.runnel.data.db.*
import io.github.xccxcxxc.runnel.data.normalizeSyncIntervalMinutes
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.*
import okhttp3.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@Immutable
data class SyncProgress(val message: String, val current: Int = 0, val total: Int = 0) {
    val fraction: Float? get() = if (total > 0) (current.toFloat() / total).coerceIn(0f, 1f) else null
    fun format(displayCurrent: Int = current): String = if (total > 0) "$message ${displayCurrent.coerceIn(0, total)}/$total" else message
    val label: String get() = format()
}

sealed interface SyncState {
    data object Idle : SyncState
    data class Running(val progress: SyncProgress) : SyncState {
        val message: String get() = progress.label
        constructor(message: String, current: Int = 0, total: Int = 0) : this(SyncProgress(message, current, total))
    }
    data class Failed(val message: String) : SyncState
}

interface AccountBackend {
    val queuesActions: Boolean get() = false
    val canManageFeeds: Boolean get() = true
    val findsIcons: Boolean get() = true
    suspend fun sync(progress: (SyncProgress) -> Unit): Int
    suspend fun pushPending(progress: ((SyncProgress) -> Unit)?) {}
    suspend fun addFeed(input: String, folder: FolderRef?)
    suspend fun editFeed(feed: FeedEntity, title: String, folder: FolderRef?)
    suspend fun unsubscribe(feed: FeedEntity)
}

data class FolderRef(val id: String, val title: String) {
    companion object {
        const val LABEL_PREFIX = "user/-/label/"
        fun named(title: String) = FolderRef(LABEL_PREFIX + title.trim(), title.trim())
    }
}

class FeedException(message: String) : Exception(message)

fun normalizeUrl(input: String): String = input.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }

suspend fun RunnelDatabase.ensureFolder(folder: FolderRef) {
    val dao = feedDao()
    if (dao.allFolders().none { it.id == folder.id }) dao.upsertFolders(listOf(FolderEntity(folder.id, folder.title, dao.nextFolderIndex())))
}

class SyncEngine(
    private val db: RunnelDatabase, private val prefs: AccountPrefs, private val backend: AccountBackend,
    private val http: OkHttpClient, private val scope: CoroutineScope, private val afterSync: () -> Unit = {},
) {
    private val mutex = Mutex(); private val syncLock = Any()
    private var activeSync: CompletableDeferred<Result<Int>>? = null
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle); val state: StateFlow<SyncState> = _state.asStateFlow()
    private val _lastSyncAt = MutableStateFlow(prefs.lastSyncAt); val lastSyncAt: StateFlow<Long> = _lastSyncAt.asStateFlow()
    private val _dataVersion = MutableStateFlow(0L); val dataVersion: StateFlow<Long> = _dataVersion.asStateFlow()
    private var flushJob: Job? = null
    private var iconJob: Job? = null
    val queuesActions: Boolean get() = backend.queuesActions
    val canManageFeeds: Boolean get() = backend.canManageFeeds

    fun requestSync() { scope.launch { sync() } }
    fun requestSyncAfterCurrent() { scope.launch { synchronized(syncLock) { activeSync }?.runCatching { await() }; sync() } }
    fun syncIfStale(maxAgeMs: Long = FOREGROUND_SYNC_COOLDOWN_MS) { if (System.currentTimeMillis() - prefs.lastSyncAt >= maxAgeMs) requestSync() }
    fun cancelIconFill() { iconJob?.cancel(); iconJob = null }

    private fun launchIconFill() {
        iconJob?.cancel()
        iconJob = scope.launch(Dispatchers.IO) { runCatching { IconFinder(http).fillMissing(db) } }
    }

    fun scheduleFlush() {
        if (!backend.queuesActions) return
        flushJob?.cancel()
        flushJob = scope.launch {
            delay(3_000)
            runCatching { mutex.withLock { withContext(Dispatchers.IO) { backend.pushPending(null) } } }.onFailure { Log.w(TAG, "flush pending failed", it) }
        }
    }

    suspend fun sync(): Result<Int> {
        val (deferred, isLeader) = synchronized(syncLock) { activeSync?.let { it to false } ?: (CompletableDeferred<Result<Int>>().also { activeSync = it } to true) }
        if (!isLeader) return deferred.await()
        return try {
            val result = mutex.withLock {
                try {
                    _state.value = SyncState.Running(SyncProgress("正在同步"))
                    val added = withContext(Dispatchers.IO) {
                        backend.sync { next -> _state.update { prev -> SyncState.Running(mergeProgress((prev as? SyncState.Running)?.progress, next)) } }.also { cleanup() }
                    }
                    val now = System.currentTimeMillis()
                    prefs.lastSyncAt = now; _lastSyncAt.value = now
                    if (added > 0) _dataVersion.value++
                    _state.value = SyncState.Idle
                    if (backend.findsIcons) launchIconFill()
                    afterSync()
                    Result.success(added)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "sync failed", e)
                    _state.value = SyncState.Failed(e.message ?: e.javaClass.simpleName)
                    Result.failure(e)
                }
            }
            deferred.complete(result); result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t); throw t
        } finally {
            synchronized(syncLock) { if (activeSync === deferred) activeSync = null }
        }
    }

    suspend fun addFeed(input: String, folder: FolderRef?) {
        withContext(Dispatchers.IO) { backend.addFeed(input, folder) }
        if (backend.queuesActions) requestSync() else if (backend.findsIcons) launchIconFill()
    }

    suspend fun editFeed(feed: FeedEntity, title: String, folder: FolderRef?) = withContext(Dispatchers.IO) { backend.editFeed(feed, title, folder) }
    suspend fun unsubscribe(feed: FeedEntity) = withContext(Dispatchers.IO) { backend.unsubscribe(feed) }

    private suspend fun cleanup() {
        val dao = db.rawArticleDao()
        val keepDays = prefs.settings.value.keepDays
        val removed = if (keepDays >= 0) dao.deleteOldRead(System.currentTimeMillis() - keepDays * 24L * 3600_000L) else 0
        val orphans = dao.deleteOrphanContent()
        if (removed > 0 || orphans > 0) db.notifyMutated()
    }

    companion object {
        private const val TAG = "RunnelSync"
        const val SQL_CHUNK = 500
        const val FOREGROUND_SYNC_COOLDOWN_MS = 60 * 60_000L
        internal fun mergeProgress(prev: SyncProgress?, next: SyncProgress): SyncProgress =
            if (prev != null && prev.message == next.message && prev.total == next.total && next.total > 0 && next.current < prev.current) prev else next
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ACCOUNT) ?: return Result.success()
        val graph = Graph.get()
        if (!shouldRunBackgroundSync(graph, id)) {
            cancel(applicationContext, id)
            return Result.success()
        }
        val session = graph.session(id) ?: return Result.success().also { cancel(applicationContext, id) }
        if (session.sync.sync().isFailure) return Result.retry()
        session.offlineImages.requestPrefetch().join(); return Result.success()
    }

    companion object {
        internal const val KEY_ACCOUNT = "account"; private const val LEGACY_NAME = "runnel-sync"
        internal fun name(accountId: String) = "runnel-sync-$accountId"
        private fun manager(context: Context): WorkManager? =
            if (WorkManager.isInitialized()) WorkManager.getInstance(context) else runCatching { WorkManager.getInstance(context) }.getOrNull()

        internal fun shouldRunBackgroundSync(graph: io.github.xccxcxxc.runnel.AppGraph, accountId: String): Boolean {
            val account = graph.prefs.account(accountId) ?: return false
            if (account.type == AccountType.DEMO) return false
            return graph.prefs.accountPrefs(accountId).settings.value.syncMode == SyncMode.BACKGROUND
        }

        fun cancel(context: Context, accountId: String) { manager(context)?.cancelUniqueWork(name(accountId)) }
        fun cancelLegacy(context: Context) { manager(context)?.cancelUniqueWork(LEGACY_NAME) }

        fun schedule(context: Context, accountId: String, intervalMinutes: Int) {
            val wm = manager(context) ?: return
            if (intervalMinutes <= 0) { wm.cancelUniqueWork(name(accountId)); return }
            val minutes = normalizeSyncIntervalMinutes(intervalMinutes).toLong()
            val req = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                .setInitialDelay(minutes, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(KEY_ACCOUNT to accountId)).build()
            wm.enqueueUniquePeriodicWork(name(accountId), ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }
}

data class OpmlEntry(val title: String, val xmlUrl: String, val htmlUrl: String?, val folder: String?)

object Opml {
    fun parse(bytes: ByteArray): List<OpmlEntry> {
        val doc = Jsoup.parse(ByteArrayInputStream(bytes), null, "", Parser.xmlParser())
        val out = LinkedHashMap<String, OpmlEntry>()
        fun walk(el: Element, folder: String?) {
            for (child in el.children()) {
                if (!child.tagName().equals("outline", ignoreCase = true)) { walk(child, folder); continue }
                val name = child.attr("title").ifBlank { child.attr("text") }.trim()
                val xmlUrl = child.attr("xmlUrl").ifBlank { child.attr("xmlurl") }.trim()
                if (xmlUrl.startsWith("http://") || xmlUrl.startsWith("https://")) {
                    out.getOrPut(xmlUrl) { OpmlEntry(name, xmlUrl, child.attr("htmlUrl").ifBlank { child.attr("htmlurl") }.trim().ifBlank { null }, folder) }
                } else walk(child, name.ifBlank { folder })
            }
        }
        walk(doc, null)
        return out.values.toList()
    }

    fun build(title: String, folders: List<FolderEntity>, feeds: List<FeedEntity>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<opml version=\"2.0\">\n  <head><title>").append(esc(title)).append("</title></head>\n  <body>\n")
        val folderIds = folders.mapTo(HashSet()) { it.id }
        for (f in folders.sortedBy { it.sortIndex }) {
            val inside = feeds.filter { it.folderId == f.id }.ifEmpty { continue }
            append("    <outline text=\"").append(esc(f.title)).append("\" title=\"").append(esc(f.title)).append("\">\n")
            inside.forEach { append("      ").append(outline(it)).append('\n') }
            append("    </outline>\n")
        }
        feeds.filter { it.folderId == null || it.folderId !in folderIds }.forEach { append("    ").append(outline(it)).append('\n') }
        append("  </body>\n</opml>\n")
    }

    private fun outline(f: FeedEntity): String = buildString {
        append("<outline type=\"rss\" text=\"").append(esc(f.title)).append("\" title=\"").append(esc(f.title)).append('"')
        f.feedUrl?.let { append(" xmlUrl=\"").append(esc(it)).append('"') }
        f.siteUrl?.let { append(" htmlUrl=\"").append(esc(it)).append('"') }
        append("/>")
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

class IconFinder(private val http: OkHttpClient) {
    suspend fun fillMissing(db: RunnelDatabase) = withContext(Dispatchers.IO) {
        val dao = db.rawFeedDao()
        val todo = dao.allFeeds().filter { it.iconUrl.isNullOrBlank() && it.localIcon == null }.ifEmpty { return@withContext }
        val gate = Semaphore(4)
        var changed = false
        coroutineScope {
            todo.map { feed ->
                async {
                    gate.withPermit {
                        val site = feed.siteUrl ?: feed.feedUrl ?: return@withPermit
                        dao.setLocalIcon(feed.id, runCatching { find(site) }.getOrNull() ?: "")
                        changed = true
                    }
                }
            }.awaitAll()
        }
        if (changed) db.notifyMutated()
    }

    fun find(site: String): String? {
        val origin = URI(site).let { "${it.scheme}://${it.host}${if (it.port > 0) ":${it.port}" else ""}" }
        val html = http.newCall(Request.Builder().url(origin).header("Accept", "text/html").build()).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body.source().let { src -> src.request(512 * 1024); src.buffer.clone().readUtf8() }
        }
        if (html != null) {
            Jsoup.parse(html, origin).select("link[rel][href]").mapNotNull { el ->
                val rel = el.attr("rel").lowercase()
                val href = el.absUrl("href")
                if (href.isBlank() || href.endsWith(".svg", true) || href.startsWith("data:")) return@mapNotNull null
                val size = el.attr("sizes").substringBefore('x').toIntOrNull() ?: 0
                when {
                    rel.contains("apple-touch-icon") -> href to 1000 + maxOf(size, 180)
                    rel.split(' ').contains("icon") -> href to size.coerceAtLeast(16)
                    else -> null
                }
            }.maxByOrNull { it.second }?.let { return it.first }
        }
        return "$origin/favicon.ico"
    }
}

private val LOCAL_SUFFIXES = arrayOf(".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain", ".ts.net")

fun isPublicCleartext(server: String): Boolean {
    val s = server.trim()
    if (!s.startsWith("http://", ignoreCase = true)) return false
    val host = runCatching { URI(s).host }.getOrNull()?.lowercase()?.removeSurrounding("[", "]") ?: return false
    return !isLocalHost(host)
}

internal fun isLocalHost(host: String): Boolean {
    if (host == "localhost" || (!host.contains('.') && !host.contains(':')) || LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val n = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 } ?: return false }
        val (a, b) = n[0] to n[1]
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254) || (a == 100 && b in 64..127)
    }
    return host.contains(':') && (host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80"))
}

object DemoData {
    private val folders = listOf("科技" to 0, "设计" to 1, "博客" to 2)
    private val feeds = listOf(
        Triple("极客周刊", "科技", "https://geekweekly.example.com"), Triple("Circuit Daily", "科技", "https://circuitdaily.example.com"),
        Triple("Silicon Notes", "科技", "https://siliconnotes.example.com"), Triple("Byte Digest", "科技", "https://bytedigest.example.com"),
        Triple("Quiet Mornings", "博客", "https://quietmornings.example.com"), Triple("码农手记", "博客", "https://codernotes.example.com"),
        Triple("Margin Notes", "博客", "https://marginnotes.example.com"), Triple("Pixel Press", "设计", "https://pixelpress.example.com"),
        Triple("Design Digest", "设计", "https://designdigest.example.com"), Triple("Layout Lab", "设计", "https://layoutlab.example.com"),
        Triple("Pixel Garden", null, "https://pixelgarden.example.com"), Triple("Maple Notes", null, "https://maplenotes.example.com"),
    )
    private val zhWords = "星辰,发布,新版,系统,体验,设计,细节,动画,流畅,阅读,订阅,效率,工具,开源,隐私,性能,手机,屏幕,相机,续航,开发者,大会,人工智能,模型,推理,浏览器,排版,字体,颜色,交互,手势,列表,滚动,缓存,同步,服务器,评测".split(',')
    private val enWords = "Nova,announces,new,design,system,review,the,future,of,reading,web,fast,smooth,app,interface,privacy,open,source,developer,tools,model,typography,motion,gesture,list,performance,battery,camera,display,update".split(',')

    suspend fun populate(db: RunnelDatabase, count: Int = 200) {
        val rnd = Random(42)
        val feedEntities = feeds.mapIndexed { i, (t, f, site) -> FeedEntity("feed/demo-$i", t, f?.let { "user/-/label/$it" }, site, "$site/feed", null, i) }
        val now = System.currentTimeMillis()
        val pairs = (0 until count).map { n -> article(rnd, n + 1L, feedEntities, now - n * 7L * 60_000L - rnd.nextLong(0, 300_000), now) }
        db.inTransaction {
            db.feedDao().upsertFolders(folders.map { (t, i) -> FolderEntity("user/-/label/$t", t, i) })
            db.feedDao().upsertFeeds(feedEntities)
            pairs.map { it.first }.chunked(500).forEach { db.articleDao().insertArticles(it) }
            pairs.map { it.second }.chunked(200).forEach { db.articleDao().insertContents(it) }
        }
    }

    suspend fun addFresh(db: RunnelDatabase, n: Int): Int {
        val rnd = Random(System.nanoTime())
        val feedEntities = db.rawFeedDao().allFeeds().ifEmpty { return 0 }
        val now = System.currentTimeMillis()
        val pairs = (0 until n).map { article(rnd, now * 10 + it, feedEntities, now - it * 1000L, now) }
        db.inTransaction { db.articleDao().insertArticles(pairs.map { it.first }); db.articleDao().insertContents(pairs.map { it.second }) }
        return n
    }

    private fun article(rnd: Random, id: Long, feeds: List<FeedEntity>, publishedAt: Long, now: Long): Pair<ArticleEntity, ArticleContentEntity> {
        val feed = feeds[rnd.nextInt(feeds.size)]
        val zh = rnd.nextBoolean()
        val title = if (zh) sentence(rnd, zhWords, 6, 14, "") else sentence(rnd, enWords, 5, 12, " ").replaceFirstChar { it.uppercase() }
        val hasImage = rnd.nextInt(3) != 0
        val text = StringBuilder()
        val html = buildString {
            if (hasImage) append("<figure><img src=\"https://picsum.photos/seed/$id/1200/800\" width=\"1200\" height=\"800\"><figcaption>图片说明 $id</figcaption></figure>")
            repeat(rnd.nextInt(4, 12)) { p ->
                val para = if (zh) sentence(rnd, zhWords, 40, 120, "") + "。" else sentence(rnd, enWords, 30, 90, " ") + "."
                append("<p>").append(para).append("</p>"); text.append(para).append(' ')
                if (p == 2) append("<blockquote><p>${sentence(rnd, zhWords, 12, 24, "")}。</p></blockquote>")
            }
        }
        val read = publishedAt < now - 3 * 24 * 3600_000L && rnd.nextInt(5) != 0
        return ArticleEntity(
            id = id, feedId = feed.id, title = title, author = if (rnd.nextBoolean()) "作者 ${rnd.nextInt(1, 30)}" else null,
            url = "${feed.siteUrl}/p/$id", publishedAt = publishedAt, summary = text.take(200).trim().toString(),
            thumbUrl = if (hasImage) "https://picsum.photos/seed/$id/240/240" else null, readingMinutes = (text.length / 500).coerceAtLeast(1),
            isRead = read, isStarred = rnd.nextInt(25) == 0, fetchedAt = now,
        ) to ArticleContentEntity(id, html, null)
    }

    private fun sentence(rnd: Random, words: List<String>, min: Int, max: Int, sep: String): String =
        (0 until rnd.nextInt(min, max)).joinToString(sep) { words[rnd.nextInt(words.size)] }
}

class DemoBackend(private val db: RunnelDatabase) : AccountBackend {
    override val canManageFeeds get() = false
    override val findsIcons get() = false
    override suspend fun sync(progress: (SyncProgress) -> Unit): Int = DemoData.addFresh(db, 3)
    override suspend fun addFeed(input: String, folder: FolderRef?) = throw FeedException("演示数据不能添加订阅")
    override suspend fun editFeed(feed: FeedEntity, title: String, folder: FolderRef?) = throw FeedException("演示数据不能修改订阅")
    override suspend fun unsubscribe(feed: FeedEntity) = throw FeedException("演示数据不能取消订阅")
}
