package io.github.xccxcxxc.runnel.sync.local

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import io.github.xccxcxxc.runnel.content.ArticleProcessor
import io.github.xccxcxxc.runnel.data.db.*
import io.github.xccxcxxc.runnel.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.json.*
import okhttp3.*
import org.jsoup.Jsoup
import org.jsoup.nodes.*
import org.jsoup.parser.Parser
import java.io.*
import java.net.URI
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.*
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*

data class ParsedFeed(val title: String, val siteUrl: String?, val items: List<ParsedItem>)
data class ParsedItem(val guid: String?, val url: String?, val title: String, val author: String?, val html: String?, val published: Long?, val imageUrl: String?)
class NotAFeedException(message: String = "不是订阅源") : Exception(message)

sealed interface FetchResult {
    data object NotModified : FetchResult
    data class Ok(val feed: ParsedFeed, val etag: String?, val lastModified: String?) : FetchResult
}

class FeedFetcher(http: OkHttpClient) {
    private val http = http.newBuilder().callTimeout(45, TimeUnit.SECONDS).build()

    suspend fun fetch(url: String, etag: String? = null, lastModified: String? = null): FetchResult = withContext(Dispatchers.IO) {
        val (bytes, resp) = get(url, etag, lastModified) ?: return@withContext FetchResult.NotModified
        FetchResult.Ok(withContext(Dispatchers.Default) { FeedParser.parse(bytes, resp.charset, resp.finalUrl) }, resp.etag, resp.lastModified)
    }

    suspend fun discover(input: String): Pair<String, FetchResult.Ok> = withContext(Dispatchers.IO) {
        val (bytes, resp) = try { get(input, null, null) } catch (e: IOException) {
            throw FeedException("打不开这个地址：${e.message ?: e.javaClass.simpleName}")
        } ?: throw FeedException("打不开这个地址")
        val direct = runCatching { FeedParser.parse(bytes, resp.charset, resp.finalUrl) }
        direct.getOrNull()?.let { return@withContext resp.finalUrl to FetchResult.Ok(it, resp.etag, resp.lastModified) }
        if (direct.exceptionOrNull() !is NotAFeedException) direct.exceptionOrNull()?.let { throw FeedException("订阅源格式不对：${it.message}") }
        val page = Jsoup.parse(String(bytes, resp.charset ?: Charsets.UTF_8), resp.finalUrl)
        val origin = URI(resp.finalUrl).let { "${it.scheme}://${it.rawAuthority}" }
        for (c in (FeedParser.discoverLinks(page) + COMMON_PATHS.map { origin + it }).distinct().take(10)) {
            (runCatching { fetch(c) }.getOrNull() as? FetchResult.Ok)?.let { return@withContext c to it }
        }
        throw FeedException("这个地址没有找到订阅源")
    }

    private class Meta(val finalUrl: String, val charset: Charset?, val etag: String?, val lastModified: String?)

    private fun get(url: String, etag: String?, lastModified: String?): Pair<ByteArray, Meta>? {
        val req = Request.Builder().url(url).header("Accept", ACCEPT).apply {
            if (etag != null) header("If-None-Match", etag)
            if (lastModified != null) header("If-Modified-Since", lastModified)
        }.build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 304) return null
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body
            if (body.contentLength() > MAX_BYTES) throw IOException("订阅源太大")
            val source = body.source().apply { request(MAX_BYTES + 1) }
            if (source.buffer.size > MAX_BYTES) throw IOException("订阅源太大")
            return source.buffer.readByteArray() to Meta(resp.request.url.toString(), body.contentType()?.charset(), resp.header("ETag"), resp.header("Last-Modified"))
        }
    }

    companion object {
        private const val MAX_BYTES = 10L * 1024 * 1024
        private const val ACCEPT = "application/rss+xml, application/atom+xml, application/feed+json, application/xml;q=0.9, text/xml;q=0.9, */*;q=0.8"
        private val COMMON_PATHS = listOf("/feed", "/rss", "/feed.xml", "/rss.xml", "/atom.xml", "/index.xml", "/feed/")
    }
}

object FeedParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val BLANK_LINE = Regex("\\n\\s*\\n")

    fun parse(bytes: ByteArray, charset: Charset?, feedUrl: String): ParsedFeed {
        val start = firstSignificantChar(bytes)
        if (start == '{') return parseJson(String(bytes, charset ?: Charsets.UTF_8), feedUrl)
        if (start != '<') throw NotAFeedException()
        val doc = Jsoup.parse(ByteArrayInputStream(bytes), charset?.name(), feedUrl, Parser.xmlParser())
        val root = doc.children().firstOrNull { it.normalName() != "#declaration" } ?: throw NotAFeedException()
        return when (root.local()) {
            "rss" -> parseRss(root, root.child("channel") ?: throw NotAFeedException(), feedUrl)
            "rdf" -> parseRss(root, root.child("channel") ?: root, feedUrl)
            "feed" -> parseAtom(root, feedUrl)
            else -> throw NotAFeedException()
        }
    }

    private fun parseRss(root: Element, channel: Element, feedUrl: String): ParsedFeed {
        val site = rssLink(channel)?.let { resolve(feedUrl, it) }
        val items = (channel.children() + if (channel !== root) root.children() else emptyList()).filter { it.local() == "item" }.map { item ->
            val link = rssLink(item)?.let { resolve(site ?: feedUrl, it) }
            val guidEl = item.child("guid")
            val guid = guidEl?.wholeText()?.trim()?.takeIf(String::isNotEmpty)
            val url = link ?: guid?.takeIf { guidEl.attr("isPermaLink") != "false" && (it.startsWith("http://") || it.startsWith("https://")) }
            ParsedItem(
                guid = guid ?: item.attr("rdf:about").takeIf(String::isNotBlank), url = url,
                title = item.childText("title").orEmpty(), author = item.childText("creator") ?: item.childText("author"),
                html = item.childContent("encoded") ?: item.childContent("description"),
                published = (item.childText("pubDate") ?: item.childText("date") ?: item.childText("published") ?: item.childText("updated"))?.let(FeedDates::parse),
                imageUrl = imageOf(item, url ?: feedUrl),
            )
        }
        return ParsedFeed(channel.childText("title").orEmpty(), site, items)
    }

    private fun parseAtom(feed: Element, feedUrl: String): ParsedFeed {
        val base = feed.attr("xml:base").takeIf(String::isNotBlank)?.let { resolve(feedUrl, it) } ?: feedUrl
        val site = alternateLink(feed, base)
        val feedAuthor = feed.child("author")?.childText("name")
        val items = feed.children().filter { it.local() == "entry" }.map { entry ->
            val entryBase = entry.attr("xml:base").takeIf(String::isNotBlank)?.let { resolve(base, it) } ?: base
            val url = alternateLink(entry, entryBase)
            ParsedItem(
                guid = entry.childText("id"), url = url, title = atomText(entry.child("title")).orEmpty(),
                author = entry.child("author")?.childText("name") ?: feedAuthor,
                html = atomHtml(entry.child("content")) ?: atomHtml(entry.child("summary")),
                published = (entry.childText("published") ?: entry.childText("issued") ?: entry.childText("updated") ?: entry.childText("modified"))?.let(FeedDates::parse),
                imageUrl = imageOf(entry, url ?: entryBase),
            )
        }
        return ParsedFeed(atomText(feed.child("title")).orEmpty(), site, items)
    }

    private fun parseJson(text: String, feedUrl: String): ParsedFeed {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: throw NotAFeedException()
        if (root.str("version")?.contains("jsonfeed.org") != true && root["items"] !is JsonArray) throw NotAFeedException()
        val site = root.str("home_page_url")?.let { resolve(feedUrl, it) }
        val feedAuthor = authorOf(root)
        val items = (root["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.map { item ->
            val url = (item.str("url") ?: item.str("external_url"))?.let { resolve(site ?: feedUrl, it) }
            ParsedItem(
                guid = (item["id"] as? JsonPrimitive)?.contentOrNull, url = url,
                title = item.str("title").orEmpty(), author = authorOf(item) ?: feedAuthor,
                html = item.str("content_html") ?: item.str("content_text")?.let(::textToHtml) ?: item.str("summary")?.let(::textToHtml),
                published = (item.str("date_published") ?: item.str("date_modified"))?.let(FeedDates::parse),
                imageUrl = (item.str("image") ?: item.str("banner_image"))?.let { resolve(url ?: feedUrl, it) },
            )
        }
        return ParsedFeed(root.str("title").orEmpty(), site, items)
    }

    private fun authorOf(o: JsonObject): String? = ((o["authors"] as? JsonArray)?.firstOrNull() as? JsonObject ?: o["author"] as? JsonObject)?.str("name")
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
    private fun rssLink(el: Element): String? = el.children().firstOrNull { it.tagName().equals("link", true) && it.wholeText().isNotBlank() }?.wholeText()?.trim()

    private fun alternateLink(el: Element, base: String): String? {
        val alt = el.children().filter { it.local() == "link" && it.attr("href").isNotBlank() && it.attr("rel").let { r -> r.isEmpty() || r == "alternate" } }
        val pick = alt.firstOrNull { it.attr("type").let { t -> t.isEmpty() || t.contains("html") } } ?: alt.firstOrNull()
            ?: return el.children().firstOrNull { it.local() == "link" && it.attr("href").isBlank() }?.wholeText()?.trim()?.takeIf(String::isNotEmpty)?.let { resolve(base, it) }
        return resolve(base, pick.attr("href"))
    }

    private fun atomHtml(el: Element?): String? {
        el ?: return null
        val type = el.attr("type").lowercase()
        val html = when {
            type == "xhtml" -> (el.children().firstOrNull { it.local() == "div" } ?: el).html()
            type == "html" || type.contains("html") -> contentOf(el)
            type.isEmpty() || type == "text" -> if (el.children().isNotEmpty()) el.html() else textToHtml(el.wholeText())
            else -> null
        }
        return html?.trim()?.takeIf(String::isNotEmpty)
    }

    private fun atomText(el: Element?): String? = el?.let { if (it.attr("type") == "xhtml") it.text() else it.wholeText() }?.trim()
    private fun contentOf(el: Element): String? = (if (el.children().isNotEmpty()) el.html() else el.wholeText()).trim().takeIf(String::isNotEmpty)

    private fun imageOf(item: Element, base: String): String? = item.children().flatMap { c ->
        when (c.local()) {
            "enclosure" -> if (c.attr("type").startsWith("image")) listOf(c.attr("url")) else emptyList()
            "content" -> if (c.tagName().startsWith("media:") && (c.attr("medium") == "image" || c.attr("type").startsWith("image"))) listOf(c.attr("url")) else emptyList()
            "thumbnail" -> listOf(c.attr("url"))
            "group" -> c.children().mapNotNull { g -> if (g.local() == "thumbnail" || (g.local() == "content" && (g.attr("medium") == "image" || g.attr("type").startsWith("image")))) g.attr("url") else null }
            "link" -> if (c.attr("rel") == "enclosure" && c.attr("type").startsWith("image")) listOf(c.attr("href")) else emptyList()
            else -> emptyList()
        }
    }.firstOrNull { it.isNotBlank() }?.let { resolve(base, it) }

    private fun Element.local(): String = tagName().substringAfter(':').lowercase()
    private fun Element.child(name: String): Element? = children().firstOrNull { it.tagName().equals(name, true) } ?: children().firstOrNull { it.local() == name }
    private fun Element.childText(name: String): String? = child(name)?.let(::contentOf)?.let { if ('<' in it) Jsoup.parseBodyFragment(it).text() else it }?.trim()?.takeIf(String::isNotEmpty)
    private fun Element.childContent(name: String): String? = child(name)?.let(::contentOf)

    private fun firstSignificantChar(bytes: ByteArray): Char? {
        if (bytes.size >= 2 && ((bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) || (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()))) return '<'
        var i = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        while (i < bytes.size) { val c = bytes[i++].toInt().toChar(); if (!c.isWhitespace()) return c }
        return null
    }

    private fun textToHtml(text: String): String = text.trim().split(BLANK_LINE).joinToString("") {
        "<p>" + Parser.unescapeEntities(it, false).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>") + "</p>"
    }

    fun resolve(base: String, href: String): String = href.trim().let { h -> runCatching { URI(base).resolve(URI(h.replace(" ", "%20"))).toString() }.getOrDefault(h) }

    fun discoverLinks(doc: Document): List<String> = doc.select("link[rel~=(?i)alternate][href]").filter { el ->
        val t = el.attr("type").lowercase()
        t.contains("rss") || t.contains("atom") || t.contains("feed+json") || t == "application/json" || t.endsWith("/xml")
    }.map { it.absUrl("href").ifBlank { it.attr("href") } }.filter { it.startsWith("http") }.distinct()
}

object FeedDates {
    private val months = arrayOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val zones = mapOf("UT" to 0, "UTC" to 0, "GMT" to 0, "Z" to 0, "EST" to -5, "EDT" to -4, "CST" to -6, "CDT" to -5, "MST" to -7, "MDT" to -6, "PST" to -8, "PDT" to -7)

    fun parse(raw: String, defaultZone: ZoneId = ZoneId.systemDefault()): Long? {
        val s = raw.trim().ifEmpty { return null }
        return parseIso(s, defaultZone) ?: parseRfc822(s)
    }

    private fun readInt(s: String, pos: IntArray, maxDigits: Int): Int {
        var i = pos[0]; val end = minOf(s.length, i + maxDigits); var v = 0; var n = 0
        while (i < end && s[i] in '0'..'9') { v = v * 10 + (s[i++] - '0'); n++ }
        pos[0] = i; return if (n == 0) -1 else v
    }

    private fun skipWs(s: String, pos: IntArray) { while (pos[0] < s.length && s[pos[0]].isWhitespace()) pos[0]++ }

    private fun parseZoneSec(s: String, start: Int): Int? {
        var i = start; while (i < s.length && s[i].isWhitespace()) i++
        if (i >= s.length) return null
        val tok = s.substring(i).substringBefore(' ').removeSurrounding("(", ")")
        if (tok.equals("Z", true)) return 0
        if (tok[0] == '+' || tok[0] == '-') {
            val sign = if (tok[0] == '-') -1 else 1
            val body = tok.substring(1).replace(":", "")
            if (body.length != 2 && body.length != 4) return null
            val p = intArrayOf(0); val zh = readInt(body, p, 2); val zm = if (body.length == 4) readInt(body, p, 2) else 0
            return if (p[0] == body.length && zh in 0..18 && zm in 0..59) sign * (zh * 3600 + zm * 60) else null
        }
        return zones[tok.uppercase()]?.times(3600)
    }

    private fun parseIso(s: String, defaultZone: ZoneId): Long? {
        if (s.length < 8 || s[4] != '-') return null
        val p = intArrayOf(0)
        val y = readInt(s, p, 4); if (p[0] != 4 || s[p[0]++] != '-') return null
        val mo = readInt(s, p, 2); if (mo !in 1..12 || p[0] >= s.length || s[p[0]++] != '-') return null
        val d = readInt(s, p, 2); if (d !in 1..31) return null
        val date = runCatching { LocalDate.of(y, mo, d) }.getOrNull() ?: return null
        if (p[0] == s.length) return date.atStartOfDay(defaultZone).toInstant().toEpochMilli()
        val sep = s[p[0]]
        if (sep != 'T' && sep != 't' && !sep.isWhitespace()) return null
        while (p[0] < s.length && (s[p[0]] == 'T' || s[p[0]] == 't' || s[p[0]].isWhitespace())) p[0]++
        val h = readInt(s, p, 2); if (h !in 0..23 || p[0] >= s.length || s[p[0]++] != ':') return null
        val mi = readInt(s, p, 2); if (mi !in 0..59) return null
        var sec = 0; var millis = 0
        if (p[0] < s.length && s[p[0]] == ':') { p[0]++; sec = readInt(s, p, 2); if (sec !in 0..59) return null }
        if (p[0] < s.length && (s[p[0]] == '.' || s[p[0]] == ',')) {
            p[0]++; var scale = 100
            while (p[0] < s.length && s[p[0]] in '0'..'9') { if (scale > 0) { millis += (s[p[0]] - '0') * scale; scale /= 10 }; p[0]++ }
        }
        skipWs(s, p)
        if (p[0] == s.length) return LocalDateTime.of(date, LocalTime.of(h, mi, sec)).atZone(defaultZone).toInstant().toEpochMilli() + millis
        val off = parseZoneSec(s, p[0]) ?: return null
        return date.toEpochDay() * 86_400_000L + (h * 3600L + mi * 60L + sec - off) * 1000L + millis
    }

    private fun parseRfc822(s: String): Long? {
        val p = intArrayOf(0)
        if (s[0] in 'A'..'Z' || s[0] in 'a'..'z') {
            while (p[0] < s.length && (s[p[0]] in 'A'..'Z' || s[p[0]] in 'a'..'z')) p[0]++
            if (p[0] < s.length && s[p[0]] == ',') p[0]++
            skipWs(s, p)
        }
        val d = readInt(s, p, 2); if (d !in 1..31) return null
        skipWs(s, p); val ms = p[0]
        while (p[0] < s.length && (s[p[0]] in 'A'..'Z' || s[p[0]] in 'a'..'z')) p[0]++
        if (p[0] - ms < 3) return null
        val mo = (months.indexOf(s.substring(ms, ms + 3).lowercase()) + 1).takeIf { it > 0 } ?: return null
        while (p[0] < s.length && (s[p[0]] == '.' || s[p[0]] == ',' || s[p[0]].isWhitespace())) p[0]++
        val ys = p[0]; val rawY = readInt(s, p, 4); val yLen = p[0] - ys
        if (rawY < 0 || (yLen != 2 && yLen != 4)) return null
        val y = if (yLen == 2) (if (rawY < 70) 2000 + rawY else 1900 + rawY) else rawY
        while (p[0] < s.length && (s[p[0]] == ',' || s[p[0]].isWhitespace())) p[0]++
        val h = readInt(s, p, 2); if (h !in 0..23 || p[0] >= s.length || s[p[0]++] != ':') return null
        val mi = readInt(s, p, 2); if (mi !in 0..59) return null
        var sec = 0
        if (p[0] < s.length && s[p[0]] == ':') { p[0]++; sec = readInt(s, p, 2); if (sec !in 0..59) return null }
        if (p[0] < s.length && s[p[0]] == '.') { p[0]++; while (p[0] < s.length && s[p[0]] in '0'..'9') p[0]++ }
        val date = runCatching { LocalDate.of(y, mo, d) }.getOrNull() ?: return null
        val off = parseZoneSec(s, p[0]) ?: 0
        return date.toEpochDay() * 86_400_000L + (h * 3600L + mi * 60L + sec - off) * 1000L
    }
}

class LocalBackend(private val db: RunnelDatabase, private val fetcher: FeedFetcher) : AccountBackend {
    private class NotModifiedUpdate(val feedId: String, val state: LocalFeedState?, val now: Long)

    override suspend fun sync(progress: (SyncProgress) -> Unit): Int {
        val feeds = db.rawFeedDao().allFeeds().filter { !it.feedUrl.isNullOrBlank() }.ifEmpty { return 0 }
        val states = db.localDao().states().associateBy { it.feedId }
        val done = AtomicInteger(0); val failed = AtomicInteger(0); val firstError = AtomicReference<String?>(null)
        val notModified = Collections.synchronizedList(ArrayList<NotModifiedUpdate>())
        val gate = Semaphore(PARALLEL)
        progress(SyncProgress("更新订阅源", 0, feeds.size))
        val added = coroutineScope {
            feeds.map { feed ->
                async {
                    gate.withPermit {
                        val n = try { refresh(feed, states[feed.id], notModified) } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            failed.incrementAndGet()
                            val msg = e.message ?: e.javaClass.simpleName
                            firstError.compareAndSet(null, msg)
                            val now = System.currentTimeMillis()
                            if (states[feed.id] == null) db.localDao().upsertState(LocalFeedState(feed.id, null, null, 0, now, msg))
                            else db.localDao().setError(feed.id, now, msg)
                            0
                        }
                        progress(SyncProgress("更新订阅源", done.incrementAndGet(), feeds.size)); n
                    }
                }
            }.awaitAll().sum()
        }
        if (notModified.isNotEmpty()) {
            db.useWriterConnection { conn ->
                conn.immediateTransaction {
                    val localDao = db.localDao()
                    for (u in notModified) {
                        if (u.state != null) localDao.touchSeen(u.feedId, u.state.seenStamp, u.now)
                        localDao.upsertState(LocalFeedState(u.feedId, u.state?.etag, u.state?.lastModified, u.now, u.now, null))
                    }
                }
            }
        }
        db.localDao().pruneSeen(SEEN_MARGIN_MS)
        if (failed.get() == feeds.size) throw IOException(firstError.get() ?: "订阅源都没有更新成功")
        return added
    }

    private suspend fun refresh(feed: FeedEntity, state: LocalFeedState?, notModified: MutableList<NotModifiedUpdate>): Int {
        val now = System.currentTimeMillis()
        return when (val r = fetcher.fetch(feed.feedUrl!!, state?.etag, state?.lastModified)) {
            FetchResult.NotModified -> {
                notModified.add(NotModifiedUpdate(feed.id, state, now))
                0
            }
            is FetchResult.Ok -> store(feed, r, now)
        }
    }

    private suspend fun store(feed: FeedEntity, r: FetchResult.Ok, now: Long): Int {
        val known = db.localDao().seenIds(feed.id).toHashSet()
        val withIds = r.feed.items.map { articleId(feed.id, it) to it }.distinctBy { it.first }
        val fresh = withIds.filter { it.first !in known }
        val converted = withContext(Dispatchers.Default) { fresh.mapIndexed { idx, (id, item) -> toEntities(id, feed.id, item, now, idx) } }
        db.inTransaction {
            val articleDao = db.articleDao()
            converted.chunked(200).forEach { chunk -> articleDao.insertArticles(chunk.map { it.first }); articleDao.insertContents(chunk.map { it.second }) }
            db.localDao().upsertSeen(withIds.map { LocalSeen(it.first, feed.id, now) })
            db.localDao().upsertState(LocalFeedState(feed.id, r.etag, r.lastModified, now, now, null))
            val title = ArticleProcessor.cleanTitle(r.feed.title)
            if ((feed.siteUrl == null && r.feed.siteUrl != null) || (title.isNotEmpty() && feed.title == feed.feedUrl)) {
                db.feedDao().setFeedInfo(feed.id, if (feed.title == feed.feedUrl && title.isNotEmpty()) title else feed.title, feed.siteUrl ?: r.feed.siteUrl)
            }
        }
        return converted.size
    }

    override suspend fun addFeed(input: String, folder: FolderRef?) {
        val (feedUrl, result) = fetcher.discover(normalizeUrl(input))
        val id = feedId(feedUrl)
        if (db.rawFeedDao().feed(id) != null) throw FeedException("已经订阅了这个订阅源")
        val feed = FeedEntity(
            id = id, title = ArticleProcessor.cleanTitle(result.feed.title).ifBlank { runCatching { URI(feedUrl).host }.getOrNull() ?: feedUrl },
            folderId = folder?.id, siteUrl = result.feed.siteUrl, feedUrl = feedUrl, iconUrl = null, sortIndex = db.rawFeedDao().nextFeedIndex(),
        )
        db.inTransaction { if (folder != null) db.ensureFolder(folder); db.feedDao().insertFeeds(listOf(feed)) }
        store(feed, result, System.currentTimeMillis())
    }

    override suspend fun editFeed(feed: FeedEntity, title: String, folder: FolderRef?) = db.inTransaction {
        if (folder != null) db.ensureFolder(folder)
        db.feedDao().editFeed(feed.id, title.ifBlank { feed.title }, folder?.id)
        db.feedDao().deleteEmptyFolders()
    }

    override suspend fun unsubscribe(feed: FeedEntity) = db.inTransaction {
        db.feedDao().deleteFeed(feed.id); db.articleDao().deleteOrphans(); db.articleDao().deleteOrphanContent()
        db.localDao().deleteSeen(feed.id); db.localDao().deleteState(feed.id); db.feedDao().deleteEmptyFolders()
    }

    suspend fun import(entries: List<OpmlEntry>): Int = withContext(Dispatchers.IO) {
        db.inTransaction {
            val feedDao = db.feedDao()
            val existingFeeds = feedDao.allFeeds().mapTo(HashSet()) { it.id }
            val existingFolders = feedDao.allFolders().mapTo(HashSet()) { it.id }
            var feedIdx = feedDao.nextFeedIndex(); var folderIdx = feedDao.nextFolderIndex()
            val newFolders = ArrayList<FolderEntity>(); val newFeeds = ArrayList<FeedEntity>()
            for (e in entries) {
                val url = e.xmlUrl.trim(); val id = feedId(url)
                if (!existingFeeds.add(id)) continue
                val folder = e.folder?.takeIf(String::isNotBlank)?.let(FolderRef::named)
                if (folder != null && existingFolders.add(folder.id)) newFolders += FolderEntity(folder.id, folder.title, folderIdx++)
                newFeeds += FeedEntity(id, e.title.ifBlank { url }, folder?.id, e.htmlUrl, url, null, feedIdx++)
            }
            if (newFolders.isNotEmpty()) feedDao.upsertFolders(newFolders)
            if (newFeeds.isNotEmpty()) feedDao.insertFeeds(newFeeds)
            newFeeds.size
        }
    }

    companion object {
        private const val PARALLEL = 6
        private const val SEEN_MARGIN_MS = 7L * 24 * 3600_000L
        private val sha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

        fun feedId(feedUrl: String) = "feed/" + feedUrl.trim()

        fun articleId(feedId: String, item: ParsedItem): Long {
            val key = item.guid?.takeIf(String::isNotBlank) ?: item.url?.takeIf(String::isNotBlank) ?: (item.title + "\u0000" + (item.published ?: 0))
            val digest = sha256.get()!!.digest((feedId + "\n" + key).toByteArray())
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (digest[i].toLong() and 0xFF)
            return (v and Long.MAX_VALUE).takeIf { it != 0L } ?: 1L
        }

        fun toEntities(id: Long, feedId: String, item: ParsedItem, now: Long, index: Int): Pair<ArticleEntity, ArticleContentEntity> {
            val p = ArticleProcessor.process(item.html, item.url, item.imageUrl)
            return ArticleEntity(
                id = id, feedId = feedId, title = ArticleProcessor.cleanTitle(item.title).ifBlank { p.summary.take(60).ifBlank { "（无标题）" } },
                author = item.author?.takeIf(String::isNotBlank), url = item.url, publishedAt = (item.published ?: (now - index)).coerceAtMost(now),
                summary = p.summary, thumbUrl = p.thumbUrl, readingMinutes = p.readingMinutes, isRead = false, isStarred = false, fetchedAt = now,
            ) to ArticleContentEntity(id, p.html, null)
        }
    }
}
