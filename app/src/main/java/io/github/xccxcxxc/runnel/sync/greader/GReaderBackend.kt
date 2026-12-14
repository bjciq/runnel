package io.github.xccxcxxc.runnel.sync.greader

import io.github.xccxcxxc.runnel.content.ArticleProcessor
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.*
import io.github.xccxcxxc.runnel.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

internal val GReaderJson = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false }

@Serializable data class SubscriptionList(val subscriptions: List<Subscription> = emptyList())
@Serializable data class Subscription(val id: String, val title: String = "", val categories: List<Category> = emptyList(), val url: String? = null, val htmlUrl: String? = null, val iconUrl: String? = null)
@Serializable data class Category(val id: String, val label: String? = null)
@Serializable data class ItemRefs(val itemRefs: List<ItemRef> = emptyList(), val continuation: String? = null)
@Serializable data class ItemRef(val id: String)
@Serializable data class StreamContents(val items: List<Item> = emptyList(), val continuation: String? = null)
@Serializable data class Link(val href: String? = null, val type: String? = null)
@Serializable data class Content(val content: String? = null)
@Serializable data class Origin(val streamId: String? = null, val title: String? = null, val htmlUrl: String? = null)
@Serializable data class Enclosure(val href: String? = null, val type: String? = null)

@Serializable
data class Item(
    val id: String, val title: String? = null, val published: Long = 0, val updated: Long = 0, val crawlTimeMsec: String? = null,
    val author: String? = null, val canonical: List<Link> = emptyList(), val alternate: List<Link> = emptyList(),
    val summary: Content? = null, val content: Content? = null, val origin: Origin? = null,
    val categories: List<String> = emptyList(), val enclosure: List<Enclosure> = emptyList(),
)

object Streams {
    const val READING_LIST = "user/-/state/com.google/reading-list"
    const val READ = "user/-/state/com.google/read"
    const val STARRED = "user/-/state/com.google/starred"
    const val LABEL_PREFIX = "user/-/label/"
}

object ItemIds {
    private const val LONG_PREFIX = "tag:google.com,2005:reader/item/"
    private const val HEX = "0123456789abcdef"

    fun parse(raw: String): Long = if (raw.startsWith(LONG_PREFIX)) java.lang.Long.parseUnsignedLong(raw.substring(LONG_PREFIX.length), 16) else raw.toLong()

    fun toLongForm(id: Long): String {
        val buf = CharArray(LONG_PREFIX.length + 16)
        LONG_PREFIX.toCharArray(buf, 0)
        for (i in 15 downTo 0) buf[LONG_PREFIX.length + (15 - i)] = HEX[((id ushr (i * 4)) and 0xFL).toInt()]
        return String(buf)
    }
}

class GReaderException(message: String, val code: Int = 0, val detail: String = "") : IOException(message)

class GReaderApi(private val http: OkHttpClient, apiBase: String, @Volatile var authToken: String = "") {
    private val base: HttpUrl = apiBase.trimEnd('/').toHttpUrl()
    @Volatile private var writeToken: String? = null

    suspend fun login(username: String, password: String): String {
        val body = FormBody.Builder().add("Email", username).add("Passwd", password).build()
        val text = call(Request.Builder().url(url("accounts/ClientLogin")).post(body).build(), auth = false)
        val token = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("Auth=") }?.removePrefix("Auth=")
            ?: throw GReaderException("登录失败：服务器没有返回 Auth")
        authToken = token; writeToken = null
        return token
    }

    suspend fun subscriptions(): List<Subscription> = GReaderJson.decodeFromString<SubscriptionList>(call(get("reader/api/0/subscription/list") { addQueryParameter("output", "json") })).subscriptions

    suspend fun itemIds(stream: String, exclude: String? = null, limit: Int = 10_000, newerThanSec: Long? = null, onPage: ((Int) -> Unit)? = null): List<Long> {
        val out = ArrayList<Long>(); var continuation: String? = null
        do {
            val refs = GReaderJson.decodeFromString<ItemRefs>(call(get("reader/api/0/stream/items/ids") {
                addQueryParameter("output", "json"); addQueryParameter("s", stream); addQueryParameter("n", minOf(1000, limit - out.size).toString())
                if (exclude != null) addQueryParameter("xt", exclude)
                if (newerThanSec != null && newerThanSec > 0) addQueryParameter("ot", newerThanSec.toString())
                if (continuation != null) addQueryParameter("c", continuation)
            }))
            refs.itemRefs.mapTo(out) { ItemIds.parse(it.id) }
            continuation = refs.continuation?.takeIf { it.isNotBlank() && refs.itemRefs.isNotEmpty() }
            if (continuation != null && out.size < limit) onPage?.invoke(out.size)
        } while (continuation != null && out.size < limit)
        return out
    }

    suspend fun contents(ids: List<Long>): List<Item> = if (ids.isEmpty()) emptyList() else GReaderJson.decodeFromString<StreamContents>(postWithToken("reader/api/0/stream/items/contents?output=json") { ids.forEach { add("i", ItemIds.toLongForm(it)) } }).items
    suspend fun editTag(ids: List<Long>, add: String? = null, remove: String? = null) { if (ids.isNotEmpty()) postWithToken("reader/api/0/edit-tag") { ids.forEach { add("i", ItemIds.toLongForm(it)) }; if (add != null) add("a", add); if (remove != null) add("r", remove) } }

    suspend fun quickAdd(feedUrl: String): String? {
        val text = try { postWithToken("reader/api/0/subscription/quickadd") { add("quickadd", feedUrl) } } catch (e: GReaderException) {
            if (e.code == 400 || e.code == 500) throw GReaderException("没有找到订阅源：${e.detail}", e.code, e.detail) else throw e
        }
        return STREAM_ID.find(text)?.groupValues?.get(1)?.takeIf(String::isNotBlank)
    }

    suspend fun editSubscription(streamId: String, title: String? = null, addLabel: String? = null, removeLabel: String? = null) {
        if (title == null && addLabel == null && removeLabel == null) return
        postWithToken("reader/api/0/subscription/edit") {
            add("ac", "edit"); add("s", streamId)
            if (title != null) add("t", title); if (addLabel != null) add("a", addLabel); if (removeLabel != null) add("r", removeLabel)
        }
    }

    suspend fun unsubscribe(streamId: String) { postWithToken("reader/api/0/subscription/edit") { add("ac", "unsubscribe"); add("s", streamId) } }

    private suspend fun postWithToken(path: String, fill: FormBody.Builder.() -> Unit): String {
        repeat(2) { attempt ->
            val token = writeToken ?: call(get("reader/api/0/token") {}).trim().also { writeToken = it }
            val body = FormBody.Builder().apply(fill).add("T", token).build()
            try { return call(Request.Builder().url(url(path)).post(body).build()) } catch (e: GReaderException) {
                if (e.code == 401 && attempt == 0) writeToken = null else throw e
            }
        }
        throw GReaderException("写操作失败")
    }

    private fun url(path: String): HttpUrl = base.newBuilder().addPathSegments(path.substringBefore('?'))
        .apply { path.substringAfter('?', "").takeIf(String::isNotEmpty)?.let(::encodedQuery) }.build()

    private fun get(path: String, params: HttpUrl.Builder.() -> Unit): Request = Request.Builder().url(url(path).newBuilder().apply(params).build()).get().build()

    private suspend fun call(request: Request, auth: Boolean = true): String = withContext(Dispatchers.IO) {
        val req = if (auth) request.newBuilder().header("Authorization", "GoogleLogin auth=$authToken").build() else request
        http.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) {
                val hint = when (resp.code) { 401, 403 -> "认证失败（检查用户名和 API 密码）"; 404 -> "找不到接口（检查服务器地址）"; else -> "HTTP ${resp.code}" }
                val detail = ERROR_MESSAGE.find(text)?.groupValues?.get(1)?.replace("\\\"", "\"") ?: text.take(200)
                throw GReaderException("$hint: $detail", resp.code, detail)
            }
            text
        }
    }

    companion object {
        private val STREAM_ID = Regex("\"streamId\"\\s*:\\s*\"([^\"]+)\"")
        private val ERROR_MESSAGE = Regex("\"error_message\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

        fun normalizeBase(type: AccountType, input: String): String {
            var s = input.trim().trimEnd('/')
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
            return if (type == AccountType.FRESHRSS) {
                when { s.contains("greader.php") -> s.substringBefore("greader.php") + "greader.php"; s.endsWith("/api") -> "$s/greader.php"; else -> "$s/api/greader.php" }
            } else s.removeSuffix("/reader/api/0")
        }
    }
}

class GReaderBackend(
    private val account: Account, private val db: RunnelDatabase, private val prefs: AccountPrefs,
    private val http: OkHttpClient, private val flags: FlagStore, private val token: () -> String,
) : AccountBackend {
    override val queuesActions get() = true
    private fun api() = GReaderApi(http, account.apiBase, token())

    override suspend fun sync(progress: (SyncProgress) -> Unit): Int {
        val api = api()
        pushPending(api, progress)
        progress(SyncProgress("同步订阅与状态"))
        val syncStartSec = System.currentTimeMillis() / 1000
        val since = prefs.lastSyncServerSec.takeIf { it > 0 }?.minus(3600)
        val (unread, starred, recent) = coroutineScope {
            val subsJob = async { syncSubscriptions(api) }
            val unreadJob = async { api.itemIds(Streams.READING_LIST, exclude = Streams.READ, limit = MAX_UNREAD_IDS) { progress(SyncProgress("获取未读列表（$it）")) } }
            val starredJob = async { api.itemIds(Streams.STARRED, limit = MAX_STARRED_IDS) }
            val recentJob = async { api.itemIds(Streams.READING_LIST, limit = if (since == null) FIRST_SYNC_RECENT else 5_000, newerThanSec = since) }
            subsJob.await()
            Triple(unreadJob.await(), starredJob.await(), recentJob.await())
        }
        val local = db.rawArticleDao().allIds().toHashSet()
        val wanted = LinkedHashSet<Long>(unread.size.coerceAtMost(MAX_UNREAD_FETCH) + starred.size + recent.size).apply {
            addAll(unread.take(MAX_UNREAD_FETCH)); addAll(starred); addAll(recent)
        }
        val added = downloadArticles(api, wanted.filter { it !in local }, progress)
        progress(SyncProgress("整理"))
        reconcileFlags(unread, starred, unreadComplete = unread.size < MAX_UNREAD_IDS)
        prefs.lastSyncServerSec = syncStartSec
        return added
    }

    override suspend fun pushPending(progress: ((SyncProgress) -> Unit)?) = pushPending(api(), progress)

    override suspend fun addFeed(input: String, folder: FolderRef?) {
        val api = api()
        val streamId = api.quickAdd(normalizeUrl(input)) ?: throw GReaderException("这个地址没有找到订阅源")
        if (folder != null) api.editSubscription(streamId, addLabel = folder.id)
    }

    override suspend fun editFeed(feed: FeedEntity, title: String, folder: FolderRef?) {
        val old = feed.folderId
        api().editSubscription(feed.id, title = title.takeIf { it != feed.title }, addLabel = folder?.id?.takeIf { it != old }, removeLabel = old?.takeIf { it != folder?.id })
        db.inTransaction { if (folder != null) db.ensureFolder(folder); db.feedDao().editFeed(feed.id, title, folder?.id) }
    }

    override suspend fun unsubscribe(feed: FeedEntity) {
        api().unsubscribe(feed.id)
        db.inTransaction { db.feedDao().deleteFeed(feed.id); db.articleDao().deleteOrphans() }
    }

    private suspend fun syncSubscriptions(api: GReaderApi) {
        val subs = api.subscriptions()
        val dao = db.rawFeedDao()
        val existingFolders = dao.allFolders()
        val existingFeeds = dao.allFeeds()
        val knownIcons = existingFeeds.associate { it.id to it.localIcon }
        val folders = LinkedHashMap<String, FolderEntity>()
        val feeds = subs.mapIndexed { index, s ->
            val cat = s.categories.firstOrNull { it.id.contains("/label/") }
            if (cat != null) folders.getOrPut(cat.id) { FolderEntity(cat.id, cat.label?.takeIf(String::isNotBlank) ?: cat.id.substringAfterLast('/'), folders.size) }
            FeedEntity(
                id = s.id, title = ArticleProcessor.cleanTitle(s.title).ifBlank { s.url ?: s.id }, folderId = cat?.id,
                siteUrl = s.htmlUrl?.takeIf(String::isNotBlank), feedUrl = s.url?.takeIf(String::isNotBlank),
                iconUrl = rebaseIcon(s.iconUrl, account.apiBase), sortIndex = index, localIcon = knownIcons[s.id],
            )
        }
        val foldersList = folders.values.toList()
        if (existingFolders.size == foldersList.size && existingFeeds.size == feeds.size &&
            existingFolders.toSet() == foldersList.toSet() && existingFeeds.toSet() == feeds.toSet()
        ) return
        db.inTransaction {
            dao.upsertFolders(foldersList); dao.upsertFeeds(feeds)
            dao.deleteFoldersExcept(folders.keys.toList()); dao.deleteFeedsExcept(feeds.map { it.id })
            db.rawArticleDao().deleteOrphans()
        }
    }

    internal suspend fun downloadArticles(api: GReaderApi, ids: List<Long>, progress: (SyncProgress) -> Unit): Int {
        if (ids.isEmpty()) return 0
        val articleDao = db.rawArticleDao()
        val total = ids.size
        val done = AtomicInteger(0); val added = AtomicInteger(0)
        val netGate = Semaphore(PARALLEL); val inFlightGate = Semaphore(PARALLEL * 2); val dbMutex = Mutex()
        val now = System.currentTimeMillis()
        progress(SyncProgress("下载文章", 0, total))
        coroutineScope {
            ids.chunked(chunkSizeFor(total)).map { chunk ->
                async {
                    inFlightGate.withPermit {
                        val items = netGate.withPermit { api.contents(chunk) }
                        var reported = 0
                        val converted = withContext(Dispatchers.Default) {
                            ArrayList<Pair<ArticleEntity, ArticleContentEntity>>(items.size).also { out ->
                                for (item in items) {
                                    toEntities(item, now)?.let { out += it }
                                    if (reported < chunk.size) { reported++; progress(SyncProgress("下载文章", done.incrementAndGet(), total)) }
                                }
                            }
                        }
                        if (chunk.size > reported) progress(SyncProgress("下载文章", done.addAndGet(chunk.size - reported), total))
                        if (converted.isNotEmpty()) {
                            dbMutex.withLock { db.inTransaction { articleDao.insertArticles(converted.map { it.first }); articleDao.insertContents(converted.map { it.second }) } }
                            added.addAndGet(converted.size)
                        }
                    }
                }
            }.awaitAll()
        }
        return added.get()
    }

    private suspend fun reconcileFlags(unread: List<Long>, starred: List<Long>, unreadComplete: Boolean) {
        val dao = db.rawArticleDao()
        val unreadSet = unread.toHashSet(); val starredSet = starred.toHashSet()
        val prePending = db.pendingDao().pendingArticleIds().toHashSet()
        val preFlags = dao.allFlags()
        val needsWrite = preFlags.any { f ->
            f.id !in prePending && ((unreadComplete && (f.id !in unreadSet) != f.isRead) || (f.id in starredSet) != f.isStarred)
        }
        if (!needsWrite) return
        val toRead = ArrayList<Long>(); val toUnread = ArrayList<Long>(); val toStar = ArrayList<Long>(); val toUnstar = ArrayList<Long>()
        db.inTransaction {
            val pending = db.pendingDao().pendingArticleIds().toHashSet()
            for (f in dao.allFlags()) {
                if (f.id in pending) continue
                if (unreadComplete && (f.id !in unreadSet) != f.isRead) (if (f.id !in unreadSet) toRead else toUnread) += f.id
                if ((f.id in starredSet) != f.isStarred) (if (f.id in starredSet) toStar else toUnstar) += f.id
            }
            toRead.chunked(SyncEngine.SQL_CHUNK).forEach { dao.setRead(it, true) }
            toUnread.chunked(SyncEngine.SQL_CHUNK).forEach { dao.setRead(it, false) }
            toStar.chunked(SyncEngine.SQL_CHUNK).forEach { dao.setStarred(it, true) }
            toUnstar.chunked(SyncEngine.SQL_CHUNK).forEach { dao.setStarred(it, false) }
        }
        if (toRead.isNotEmpty() || toUnread.isNotEmpty() || toStar.isNotEmpty() || toUnstar.isNotEmpty()) {
            withContext(Dispatchers.Main) { flags.setRead(toRead, true); flags.setRead(toUnread, false); flags.setStarred(toStar, true); flags.setStarred(toUnstar, false) }
        }
    }

    private suspend fun pushPending(api: GReaderApi, progress: ((SyncProgress) -> Unit)?) {
        val pendingDao = db.pendingDao()
        val actions = pendingDao.all().ifEmpty { return }
        progress?.invoke(SyncProgress("提交本地操作"))
        val read = LinkedHashMap<Long, Boolean>(); val star = LinkedHashMap<Long, Boolean>()
        for (a in actions) when (a.action) {
            PendingActionEntity.READ -> read[a.articleId] = true; PendingActionEntity.UNREAD -> read[a.articleId] = false
            PendingActionEntity.STAR -> star[a.articleId] = true; PendingActionEntity.UNSTAR -> star[a.articleId] = false
        }
        read.filterValues { it }.keys.chunked(EDIT_CHUNK).forEach { api.editTag(it, add = Streams.READ) }
        read.filterValues { !it }.keys.chunked(EDIT_CHUNK).forEach { api.editTag(it, remove = Streams.READ) }
        star.filterValues { it }.keys.chunked(EDIT_CHUNK).forEach { api.editTag(it, add = Streams.STARRED) }
        star.filterValues { !it }.keys.chunked(EDIT_CHUNK).forEach { api.editTag(it, remove = Streams.STARRED) }
        pendingDao.deleteUpTo(actions.last().id)
    }

    companion object {
        private const val MAX_UNREAD_IDS = 20_000; private const val MAX_UNREAD_FETCH = 5_000; private const val MAX_STARRED_IDS = 10_000
        private const val FIRST_SYNC_RECENT = 500; private const val PARALLEL = 3; private const val EDIT_CHUNK = 250
        internal fun chunkSizeFor(total: Int): Int = when { total <= 30 -> 10; total <= 600 -> 20; else -> 40 }

        fun rebaseIcon(icon: String?, apiBase: String): String? {
            if (icon.isNullOrBlank()) return null
            val base = apiBase.trimEnd('/').ifEmpty { return icon }
            if (icon.contains("/feed-icon/")) return base + "/feed-icon/" + icon.substringAfter("/feed-icon/")
            val uri = runCatching { URI(icon) }.getOrNull() ?: return icon
            val origin = runCatching { URI(base) }.getOrNull() ?: return icon
            if (uri.host != null && uri.host !in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1")) return icon
            val tail = (uri.rawPath ?: "") + (uri.rawQuery?.let { "?$it" } ?: "")
            return "${origin.scheme}://${origin.rawAuthority}" + (if (tail.startsWith("/")) tail else "/$tail")
        }

        fun toEntities(item: Item, now: Long): Pair<ArticleEntity, ArticleContentEntity>? {
            val id = runCatching { ItemIds.parse(item.id) }.getOrNull() ?: return null
            val feedId = item.origin?.streamId ?: return null
            val url = (item.canonical + item.alternate).firstNotNullOfOrNull { it.href?.takeIf(String::isNotBlank) }
            val raw = item.content?.content?.takeIf(String::isNotBlank) ?: item.summary?.content
            val p = ArticleProcessor.process(raw, url, item.enclosure.firstOrNull { it.type?.startsWith("image") == true }?.href)
            val published = if (item.published > 0) item.published * 1000 else item.crawlTimeMsec?.toLongOrNull() ?: now
            return ArticleEntity(
                id = id, feedId = feedId, title = ArticleProcessor.cleanTitle(item.title).ifBlank { p.summary.take(60).ifBlank { "（无标题）" } },
                author = item.author?.takeIf(String::isNotBlank), url = url, publishedAt = published,
                summary = p.summary, thumbUrl = p.thumbUrl, readingMinutes = p.readingMinutes,
                isRead = item.categories.any { it.endsWith("/state/com.google/read") },
                isStarred = item.categories.any { it.endsWith("/state/com.google/starred") }, fetchedAt = now,
            ) to ArticleContentEntity(id, p.html, null)
        }
    }
}
