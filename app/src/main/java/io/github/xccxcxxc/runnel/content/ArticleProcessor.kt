package io.github.xccxcxxc.runnel.content

import android.util.Log
import android.webkit.WebResourceResponse
import io.github.xccxcxxc.runnel.BROWSER_UA
import io.github.xccxcxxc.runnel.data.AccountPrefs
import io.github.xccxcxxc.runnel.data.db.RunnelDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import net.dankito.readability4j.Readability4J
import okhttp3.*
import okio.blackholeSink
import org.jsoup.Jsoup
import org.jsoup.nodes.Entities
import org.jsoup.parser.Parser
import java.io.*
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.*

data class ProcessedContent(val html: String, val summary: String, val thumbUrl: String?, val readingMinutes: Int)

object ArticleProcessor {
    private const val SUMMARY_LENGTH = 200
    private const val SRCSET_MIN_WIDTH = 1200f
    const val EMBED_LINK_TEXT = "嵌入内容 ↗"

    private val lazySrcAttrs = arrayOf("data-src", "data-original", "data-lazy-src", "data-actualsrc", "data-url", "data-hi-res-src")
    private val trackerHints = arrayOf(
        "feeds.feedburner.com/~r", "feedburner.com/~ff", "pixel.wp.com", "stats.wordpress.com",
        "/feed-stats", "doubleclick.net", "google-analytics.com", "/pixel.gif", "/tracking/", "feedsportal.com",
    )
    private val allowedIframeHosts = arrayOf(
        "youtube.com", "youtube-nocookie.com", "player.vimeo.com", "player.bilibili.com", "w.soundcloud.com",
        "video.weibo.com", "weibo.com/tv", "v.qq.com", "player.youku.com", "ixigua.com", "open.iqiyi.com",
        "player.douyin.com", "open.douyin.com",
    )
    private val pairedDropTags = hashSetOf("script", "style", "svg", "form", "button", "select", "textarea", "object")
    private val voidTags = hashSetOf("br", "hr", "img", "col", "source")
    private val blockTags = hashSetOf(
        "p", "div", "section", "article", "header", "footer", "aside", "blockquote", "pre", "ul", "ol", "li",
        "dl", "dt", "dd", "table", "tr", "td", "th", "h1", "h2", "h3", "h4", "h5", "h6", "figure", "figcaption", "hr", "br", "details", "summary",
    )
    private val allowedAttrs: Map<String, Set<String>> = HashMap<String, Set<String>>().apply {
        "b,em,i,strong,u,small,sub,sup,cite,dfn,kbd,samp,var,s,strike,del,ins,mark,abbr,time,p,br,hr,div,span,h1,h2,h3,h4,h5,h6,dd,dl,dt,li,tbody,thead,tfoot,tr,caption,figure,figcaption,picture,details,summary"
            .split(',').forEach { put(it, emptySet()) }
        "a:href,title;blockquote:cite;col:span,width;colgroup:span,width;img:align,alt,height,src,title,width;ol:start,type;q:cite;table:summary,width;td:abbr,axis,colspan,rowspan,width;th:abbr,axis,colspan,rowspan,scope,width;ul:type;source:src,type,media,sizes;video:src,poster,controls,width,height,preload,playsinline;audio:src,controls;iframe:src,width,height,allowfullscreen,frameborder,allow;code:class;pre:class"
            .split(';').forEach { spec -> put(spec.substringBefore(':'), spec.substringAfter(':').split(',').toSet()) }
    }
    private val httpSchemes = setOf("http", "https")
    private val urlAttrs: Map<String, Map<String, Set<String>>> = mapOf(
        "a" to mapOf("href" to setOf("http", "https", "mailto", "ftp")),
        "blockquote" to mapOf("cite" to httpSchemes), "q" to mapOf("cite" to httpSchemes),
        "img" to mapOf("src" to httpSchemes), "source" to mapOf("src" to httpSchemes),
        "video" to mapOf("src" to httpSchemes, "poster" to httpSchemes),
        "audio" to mapOf("src" to httpSchemes), "iframe" to mapOf("src" to httpSchemes),
    )

    /** 零 DOM 流式单遍扫描清洗：直接从原字符串扫描输出干净 HTML、流式摘要、首图与字数，消除 Jsoup 建树与序列化开销。 */
    fun process(rawHtml: String?, baseUrl: String?, enclosureImage: String? = null): ProcessedContent {
        if (rawHtml.isNullOrBlank()) return ProcessedContent("", "", enclosureImage, 1)
        val len = rawHtml.length; val out = StringBuilder(len); val sum = StringBuilder(SUMMARY_LENGTH + 8)
        val origin = extractOrigin(baseUrl); val aKeys = arrayOfNulls<String>(24); val aVals = arrayOfNulls<String>(24)
        var thumb: String? = null; var cjk = 0; var words = 0; var inWord = false; var pMark = -1

        fun appendSpace() { inWord = false; if (sum.isNotEmpty() && sum.length <= SUMMARY_LENGTH && sum[sum.length - 1] != ' ') sum.append(' ') }
        fun feedChars(s: String, start: Int, end: Int) {
            for (k in start until end) {
                val ch = s[k]; val code = ch.code
                if (code >= 0x3400) { if (code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0xF900..0xFAFF) cjk++; inWord = false }
                else if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '\'') { if (!inWord) { words++; inWord = true } }
                else inWord = false
                if (sum.length <= SUMMARY_LENGTH) {
                    if (ch <= ' ' && (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') || code == 160) { if (sum.isNotEmpty() && sum[sum.length - 1] != ' ') sum.append(' ') } else sum.append(ch)
                }
            }
        }
        fun feedSlice(start: Int, end: Int) {
            if (start >= end) return
            val amp = rawHtml.indexOf('&', start)
            if (amp < 0 || amp >= end) feedChars(rawHtml, start, end) else Parser.unescapeEntities(rawHtml.substring(start, end), false).let { feedChars(it, 0, it.length) }
        }

        var i = 0
        while (i < len) {
            val lt = rawHtml.indexOf('<', i)
            if (lt < 0) { out.append(rawHtml, i, len); feedSlice(i, len); break }
            if (lt > i) { out.append(rawHtml, i, lt); feedSlice(i, lt) }
            if (lt + 3 < len && rawHtml[lt + 1] == '!' && rawHtml[lt + 2] == '-' && rawHtml[lt + 3] == '-') {
                val endC = rawHtml.indexOf("-->", lt + 4); i = if (endC < 0) len else endC + 3; continue
            }
            if (lt + 1 < len && (rawHtml[lt + 1] == '!' || rawHtml[lt + 1] == '?')) {
                val gt = rawHtml.indexOf('>', lt + 2); i = if (gt < 0) len else gt + 1; continue
            }
            val closing = lt + 1 < len && rawHtml[lt + 1] == '/'
            var p = if (closing) lt + 2 else lt + 1; val nameStart = p
            while (p < len && rawHtml[p].let { (it in 'A'..'Z') || (it in 'a'..'z') || (it in '0'..'9') || it == ':' || it == '-' }) p++
            if (p == nameStart) { out.append("&lt;"); feedChars("<", 0, 1); i = lt + 1; continue }
            val tag = commonTag(rawHtml, nameStart, p)
            val gt = findTagEnd(rawHtml, p, len)
            if (gt < 0) { out.append(rawHtml, lt, len); break }
            i = gt + 1

            if (closing) {
                if (tag in blockTags) appendSpace()
                if (tag == "p" && pMark >= 0) {
                    var blank = true; for (k in (pMark + 3) until out.length) if (!out[k].isWhitespace() && out[k].code != 160) { blank = false; break }
                    if (blank) out.setLength(pMark) else out.append("</p>")
                    pMark = -1
                } else if (tag in allowedAttrs && tag !in voidTags) out.append("</").append(tag).append('>')
                continue
            }

            val selfClosing = gt > p && rawHtml[gt - 1] == '/'
            if (tag in pairedDropTags) { if (!selfClosing) i = skipToCloseTag(rawHtml, i, len, tag); continue }
            if (tag !in allowedAttrs) continue
            if (tag in blockTags) appendSpace()

            val attrEnd = if (selfClosing) gt - 1 else gt
            var curCount = if (p < attrEnd) parseAttrs(rawHtml, p, attrEnd, aKeys, aVals) else 0
            fun getAttr(name: String): String { for (a in 0 until curCount) if (aKeys[a] == name) return aVals[a].orEmpty(); return "" }
            fun setAttr(name: String, v: String) {
                for (a in 0 until curCount) if (aKeys[a] == name) { aVals[a] = v; return }
                if (curCount < aKeys.size) { aKeys[curCount] = name; aVals[curCount] = v; curCount++ }
            }

            if (tag == "img") {
                val lazy = lazySrcAttrs.firstNotNullOfOrNull { getAttr(it).takeIf(String::isNotBlank) }
                val cur = getAttr("src")
                if (lazy != null && (cur.isBlank() || cur.startsWith("data:", true))) setAttr("src", lazy)
                pickSrcset(getAttr("srcset").ifBlank { getAttr("data-srcset") })?.let { setAttr("src", it) }
                val resolved = resolveUrl(baseUrl, origin, getAttr("src"))
                val w = getAttr("width").toIntOrNull(); val h = getAttr("height").toIntOrNull()
                if (resolved.isBlank() || (w != null && w <= 2) || (h != null && h <= 2) || !hasAllowedScheme(resolved, httpSchemes)) continue
                val low = resolved.lowercase()
                if (low.startsWith("data:") || trackerHints.any { low.indexOf(it) >= 0 }) continue
                setAttr("src", resolved)
                if (thumb == null && (w == null || w >= 120) && !low.endsWith(".svg") && low.indexOf("emoji") < 0 && low.indexOf("avatar") < 0 && low.indexOf("gravatar") < 0) thumb = resolved
                emitTag(out, tag, aKeys, aVals, curCount, baseUrl, origin)
                continue
            }

            if (tag == "iframe") {
                if (!selfClosing) i = skipToCloseTag(rawHtml, i, len, "iframe")
                val rawSrc = getAttr("src")
                var src = resolveUrl(baseUrl, origin, rawSrc).ifBlank { if (rawSrc.startsWith("//")) "https:$rawSrc" else "" }
                if (src.startsWith("http://", true) && hostAndPath(src)?.let { (h, pa) -> isVideoSite(h, pa) } == true) src = "https://" + src.substring(7)
                if (embeddable(src, baseUrl)) {
                    setAttr("src", src); setAttr("allowfullscreen", "")
                    emitTag(out, "iframe", aKeys, aVals, curCount, baseUrl, origin); out.append("</iframe>")
                } else if (src.isNotBlank() && hasAllowedScheme(src, httpSchemes)) {
                    val wrapP = pMark < 0; if (wrapP) out.append("<p>")
                    out.append("<a href=\""); appendEscapedAttr(out, src); out.append("\">").append(EMBED_LINK_TEXT).append("</a>")
                    if (wrapP) out.append("</p>")
                    feedChars(EMBED_LINK_TEXT, 0, EMBED_LINK_TEXT.length); appendSpace()
                }
                continue
            }

            val before = out.length
            emitTag(out, tag, aKeys, aVals, curCount, baseUrl, origin)
            if (tag == "p" && out.length == before + 3) pMark = before
        }

        val cleanSum = sum.toString().trim().let { if (it.length <= SUMMARY_LENGTH) it else it.substring(0, SUMMARY_LENGTH).trimEnd() + "…" }
        return ProcessedContent(out.toString().trim(), cleanSum, thumb ?: enclosureImage, max(1, (cjk / 400.0 + words / 220.0).roundToInt()))
    }

    private fun emitTag(out: StringBuilder, tag: String, keys: Array<String?>, vals: Array<String?>, count: Int, baseUrl: String?, origin: String?) {
        val keep = allowedAttrs[tag] ?: emptySet()
        val urlMap = urlAttrs[tag]
        out.append('<').append(tag)
        for (a in 0 until count) {
            val k = keys[a] ?: continue
            if (k !in keep) continue
            var v = vals[a].orEmpty()
            val schemes = urlMap?.get(k)
            if (schemes != null) {
                v = resolveUrl(baseUrl, origin, v)
                if (!hasAllowedScheme(v, schemes)) continue
            }
            out.append(' ').append(k)
            if (k != "allowfullscreen") { out.append("=\""); appendEscapedAttr(out, v); out.append('"') }
        }
        out.append('>')
    }

    private fun appendEscapedAttr(out: StringBuilder, s: String) {
        for (k in 0 until s.length) when (val c = s[k]) { '&' -> out.append("&amp;"); '"' -> out.append("&quot;"); else -> out.append(c) }
    }

    private fun findTagEnd(s: String, start: Int, len: Int): Int {
        var i = start; var quote = '\u0000'
        while (i < len) {
            val c = s[i]
            if (quote != '\u0000') { if (c == quote) quote = '\u0000' }
            else if (c == '"' || c == '\'') quote = c
            else if (c == '>') return i
            i++
        }
        return -1
    }

    private fun skipToCloseTag(s: String, start: Int, len: Int, tag: String): Int {
        var i = start; val tLen = tag.length
        while (i < len) {
            val lt = s.indexOf("</", i)
            if (lt < 0) return len
            if (lt + 2 + tLen <= len && s.regionMatches(lt + 2, tag, 0, tLen, ignoreCase = true)) {
                val next = if (lt + 2 + tLen < len) s[lt + 2 + tLen] else '>'
                if (next == '>' || next.isWhitespace()) {
                    val gt = s.indexOf('>', lt + 2 + tLen)
                    return if (gt < 0) len else gt + 1
                }
            }
            i = lt + 2
        }
        return len
    }

    private fun parseAttrs(s: String, start: Int, end: Int, keys: Array<String?>, vals: Array<String?>): Int {
        var i = start; var n = 0
        while (i < end && n < keys.size) {
            while (i < end && (s[i].isWhitespace() || s[i] == '/')) i++
            if (i >= end) break
            val ks = i
            while (i < end && !s[i].isWhitespace() && s[i] != '=' && s[i] != '/') i++
            if (i == ks) { i++; continue }
            val key = s.substring(ks, i).lowercase()
            while (i < end && s[i].isWhitespace()) i++
            var value = ""
            if (i < end && s[i] == '=') {
                i++
                while (i < end && s[i].isWhitespace()) i++
                if (i < end && (s[i] == '"' || s[i] == '\'')) {
                    val q = s[i++]; val vs = i
                    while (i < end && s[i] != q) i++
                    value = s.substring(vs, i)
                    if (i < end) i++
                } else {
                    val vs = i
                    while (i < end && !s[i].isWhitespace()) i++
                    value = s.substring(vs, i)
                }
                if ('&' in value) value = Parser.unescapeEntities(value, true)
            }
            keys[n] = key; vals[n] = value; n++
        }
        return n
    }

    private fun extractOrigin(base: String?): String? {
        val se = base?.indexOf("://")?.takeIf { it > 0 } ?: return null
        val ps = base.indexOf('/', se + 3)
        return if (ps < 0) base else base.substring(0, ps)
    }

    private fun resolveUrl(base: String?, origin: String?, raw: String): String {
        val u = raw.trim().ifEmpty { return "" }
        if (u.startsWith("https://") || u.startsWith("http://")) return u
        if (u.startsWith("https://", true) || u.startsWith("http://", true) || u.startsWith("mailto:", true) || u.startsWith("ftp://", true) || u.startsWith("data:", true) || u.startsWith("javascript:", true)) return u
        if (u.startsWith("//")) return "${origin?.substringBefore("://", "")?.lowercase()?.takeIf { it == "http" || it == "https" } ?: "https"}:$u"
        if (u.startsWith('/') && origin != null) return origin + u
        return if (base.isNullOrBlank()) u else runCatching { URI(base).resolve(URI(u.replace(" ", "%20"))).toString() }.getOrDefault(u)
    }

    private fun hasAllowedScheme(url: String, schemes: Set<String>): Boolean =
        if (schemes === httpSchemes && (url.startsWith("https://") || url.startsWith("http://"))) true
        else url.indexOf(':').let { it > 0 && url.substring(0, it).lowercase() in schemes }

    fun cleanTitle(raw: String?): String = when {
        raw.isNullOrEmpty() -> ""
        '<' !in raw && '&' !in raw -> raw.trim()
        '<' !in raw -> Parser.unescapeEntities(raw, false).trim()
        else -> Parser.unescapeEntities(Jsoup.parseBodyFragment(raw).text(), false).trim()
    }

    private fun commonTag(s: String, start: Int, end: Int): String = when (end - start) {
        1 -> when (s[start]) { 'p', 'P' -> "p"; 'a', 'A' -> "a"; 'b', 'B' -> "b"; 'i', 'I' -> "i"; else -> s.substring(start, end).lowercase() }
        2 -> when { s.regionMatches(start, "br", 0, 2, true) -> "br"; s.regionMatches(start, "li", 0, 2, true) -> "li"; s.regionMatches(start, "em", 0, 2, true) -> "em"; s.regionMatches(start, "h2", 0, 2, true) -> "h2"; s.regionMatches(start, "h3", 0, 2, true) -> "h3"; else -> s.substring(start, end).lowercase() }
        3 -> when { s.regionMatches(start, "div", 0, 3, true) -> "div"; s.regionMatches(start, "img", 0, 3, true) -> "img"; s.regionMatches(start, "pre", 0, 3, true) -> "pre"; else -> s.substring(start, end).lowercase() }
        4 -> if (s.regionMatches(start, "span", 0, 4, true)) "span" else if (s.regionMatches(start, "code", 0, 4, true)) "code" else s.substring(start, end).lowercase()
        5 -> if (s.regionMatches(start, "style", 0, 5, true)) "style" else s.substring(start, end).lowercase()
        6 -> when { s.regionMatches(start, "figure", 0, 6, true) -> "figure"; s.regionMatches(start, "script", 0, 6, true) -> "script"; s.regionMatches(start, "strong", 0, 6, true) -> "strong"; s.regionMatches(start, "iframe", 0, 6, true) -> "iframe"; else -> s.substring(start, end).lowercase() }
        else -> s.substring(start, end).lowercase()
    }

    private fun hostAndPath(url: String): Pair<String, String>? {
        val se = url.indexOf("://")
        if (se <= 0) return null
        val sch = url.substring(0, se)
        if (!sch.equals("http", true) && !sch.equals("https", true)) return null
        val hs = se + 3
        var he = url.indexOf('/', hs); if (he < 0) he = url.length
        val host = url.substring(hs, he).substringBefore(':').lowercase().ifEmpty { return null }
        val pathEnd = url.indexOf('?', he).let { if (it < 0) url.indexOf('#', he) else it }.let { if (it < 0) url.length else it }
        return host to if (he < pathEnd) url.substring(he, pathEnd) else ""
    }

    fun embeddable(src: String, articleUrl: String?): Boolean {
        val (host, path) = hostAndPath(src) ?: return false
        if (isVideoSite(host, path)) return true
        val (articleHost, _) = articleUrl?.let(::hostAndPath) ?: return false
        return host.removePrefix("www.") == articleHost.removePrefix("www.")
    }

    private fun isVideoSite(host: String, path: String) = allowedIframeHosts.any { entry ->
        val h = entry.substringBefore('/')
        (host == h || host.endsWith(".$h")) && path.startsWith(entry.removePrefix(h))
    }

    fun pickSrcset(srcset: String?): String? {
        if (srcset.isNullOrBlank()) return null
        val n = srcset.length; var i = 0; var kind = '\u0000'
        var minGeUrl: String? = null; var minGeVal = Float.POSITIVE_INFINITY
        var maxUrl: String? = null; var maxVal = Float.NEGATIVE_INFINITY
        while (i < n) {
            while (i < n && (srcset[i].isWhitespace() || srcset[i] == ',')) i++
            val us = i; while (i < n && !srcset[i].isWhitespace()) i++
            var ue = i; var ds = i; var de = i
            if (ue > us && srcset[ue - 1] == ',') { while (ue > us && srcset[ue - 1] == ',') ue-- }
            else {
                while (i < n && srcset[i] != ',') i++
                ds = ue; de = i
                while (ds < de && srcset[ds].isWhitespace()) ds++
                while (de > ds && (srcset[de - 1].isWhitespace() || srcset[de - 1] == ' ')) de--
                val sp = srcset.indexOf(' ', ds); if (sp in (ds + 1) until de) de = sp
            }
            if (ue > us) {
                var cKind = '\u0000'; var cVal = 1f
                if (ds == de) cKind = 'x'
                else {
                    val last = srcset[de - 1]
                    if (last == 'w' || last == 'x') srcset.substring(ds, de - 1).toFloatOrNull()?.let { cKind = last; cVal = it }
                }
                if (cKind != '\u0000' && (kind == '\u0000' || cKind == kind)) {
                    if (kind == '\u0000') kind = cKind
                    val url = srcset.substring(us, ue)
                    val thresh = if (kind == 'w') SRCSET_MIN_WIDTH else 2f
                    if (cVal >= thresh && cVal < minGeVal) { minGeVal = cVal; minGeUrl = url }
                    if (cVal >= maxVal) { maxVal = cVal; maxUrl = url }
                }
            }
        }
        return minGeUrl ?: maxUrl
    }
}

object PageVideo {
    private val MP4 = Regex("""https?:(?:\\u002F|/){2}[^"\s]+?\.mp4""")
    private val MEDIA = Regex("""<(?:img|video|iframe)[\s>]""", RegexOption.IGNORE_CASE)
    private val TAG = Regex("<[^>]*>")
    private val COVER = Regex("""https?:(?:\\u002F|/){2}[^"\s]+?\.(?:jpe?g|png|webp)""")

    fun isHuxiu(url: String?): Boolean = url?.let { runCatching { URI(it).host }.getOrNull() }?.lowercase()?.let { it == "huxiu.com" || it.endsWith(".huxiu.com") } == true

    fun shouldFetch(url: String?, html: String?): Boolean {
        if (!isHuxiu(url)) return false
        val body = html.orEmpty()
        return body.length <= 3000 && !MEDIA.containsMatchIn(body) && body.replace(TAG, "").trim().length < 300
    }

    fun find(url: String, pageHtml: String): String? {
        if (!isHuxiu(url)) return null
        val start = listOf("video_info", "\"video_id\"").map { pageHtml.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: return null
        val window = pageHtml.substring(start, minOf(pageHtml.length, start + 4000))
        val videos = MP4.findAll(window).map { it.value.replace("\\u002F", "/") }.toList()
        val src = videos.firstOrNull { "/mp4720p/" in it } ?: videos.firstOrNull() ?: return null
        val poster = COVER.find(window)?.value?.replace("\\u002F", "/")
        fun attr(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;")
        return "<p><video controls preload=\"metadata\" playsinline src=\"${attr(src)}\"${poster?.let { " poster=\"${attr(it)}\"" }.orEmpty()}></video></p>"
    }

    fun page(url: String, pageHtml: String): String? {
        val video = find(url, pageHtml) ?: return null
        val desc = Jsoup.parse(pageHtml).select("meta[property=og:description], meta[name=description]").firstNotNullOfOrNull { it.attr("content").trim().takeIf(String::isNotEmpty) }
        return video + (desc?.let { "<p>${Entities.escape(it)}</p>" } ?: "")
    }
}

class FullTextFetcher(private val http: OkHttpClient) {
    suspend fun fetch(url: String): String = withContext(Dispatchers.IO) {
        val html = http.newCall(Request.Builder().url(url).header("User-Agent", BROWSER_UA).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            resp.body.string()
        }
        withContext(Dispatchers.Default) {
            val content = PageVideo.page(url, html) ?: Readability4J(url, html).parse().let { it.contentWithUtf8Encoding ?: it.content } ?: throw IOException("没有识别出正文")
            ArticleProcessor.process(content, url).html
        }
    }
}

class ReaderImageCache(http: OkHttpClient, dir: File, maxBytes: Long = 500L * 1024 * 1024) {
    private val cache = Cache(dir, maxBytes)
    private val client = http.newBuilder().cache(cache).addNetworkInterceptor { chain ->
        val resp = chain.proceed(chain.request())
        if (!resp.isSuccessful) resp else resp.newBuilder().removeHeader("Pragma").removeHeader("Expires").removeHeader("Vary").header("Cache-Control", "max-age=31536000").build()
    }.build()
    val httpClient: OkHttpClient get() = client
    private val permanentFailures = LinkedHashSet<String>()

    internal enum class PrefetchOutcome { OK, PERMANENT_FAIL, NETWORK_FAIL }
    class Downloaded(val bytes: ByteArray, val mime: String?)

    fun fetch(url: String, headers: Map<String, String>): WebResourceResponse? {
        val req = request(url, headers) ?: return null
        val resp = try { client.newCall(req).execute() } catch (_: IOException) { return null }
        if (!resp.isSuccessful) { resp.close(); return null }
        val type = resp.body.contentType()
        return WebResourceResponse(
            type?.let { "${it.type}/${it.subtype}" } ?: "image/*", type?.charset()?.name(), resp.code, resp.message.ifBlank { "OK" },
            resp.headers.toMultimap().mapValues { it.value.joinToString(", ") }, resp.body.byteStream(),
        )
    }

    internal fun prefetchWithOutcome(url: String, referer: String?): PrefetchOutcome {
        if (synchronized(permanentFailures) { url in permanentFailures }) return PrefetchOutcome.PERMANENT_FAIL
        val req = request(url, imageHeaders(referer)) ?: return PrefetchOutcome.PERMANENT_FAIL
        return try {
            client.newCall(req).execute().use { resp ->
                when {
                    resp.isSuccessful -> {
                        if (resp.networkResponse != null) resp.body.source().readAll(blackholeSink())
                        PrefetchOutcome.OK
                    }
                    isPermanentHttpFailure(resp.code) -> {
                        recordPermanentFailure(url)
                        PrefetchOutcome.PERMANENT_FAIL
                    }
                    else -> PrefetchOutcome.NETWORK_FAIL
                }
            }
        } catch (_: IOException) { PrefetchOutcome.NETWORK_FAIL }
    }

    fun prefetch(url: String, referer: String?): Boolean = prefetchWithOutcome(url, referer) != PrefetchOutcome.NETWORK_FAIL

    private fun recordPermanentFailure(url: String) = synchronized(permanentFailures) {
        permanentFailures.add(url)
        if (permanentFailures.size > MAX_PERMANENT_FAILURES) permanentFailures.iterator().let { it.next(); it.remove() }
    }

    fun download(url: String, referer: String?): Downloaded? {
        val req = request(url, imageHeaders(referer)) ?: return null
        return try {
            client.newCall(req).execute().use { if (!it.isSuccessful) null else Downloaded(it.body.bytes(), it.body.contentType()?.let { t -> "${t.type}/${t.subtype}" }) }
        } catch (_: IOException) { null }
    }

    fun usedBytes(): Long = runCatching { cache.size() }.getOrDefault(0L)
    val maxBytes: Long get() = cache.maxSize()
    private fun imageHeaders(referer: String?) = if (referer != null) mapOf("Accept" to IMAGE_ACCEPT, "Referer" to referer) else mapOf("Accept" to IMAGE_ACCEPT)

    private fun request(url: String, headers: Map<String, String>): Request? = try {
        Request.Builder().url(url).apply { for ((k, v) in headers) if (!k.equals("Accept-Encoding", true) && !k.equals("Range", true)) header(k, v) }.build()
    } catch (_: IllegalArgumentException) { null }

    companion object {
        private const val MAX_PERMANENT_FAILURES = 2_000
        private const val IMAGE_ACCEPT = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
        private val IMAGE_EXT = Regex("""\.(jpe?g|png|gif|webp|avif|svg|bmp|ico)$""", RegexOption.IGNORE_CASE)

        internal fun isPermanentHttpFailure(code: Int): Boolean = code in 400..499 && code != 408 && code != 429

        fun isImageRequest(method: String, scheme: String?, path: String?, headers: Map<String, String>): Boolean {
            if (method != "GET" || (scheme != "http" && scheme != "https")) return false
            val accept = headers.entries.firstOrNull { it.key.equals("Accept", true) }?.value
            return if (accept != null) accept.startsWith("image/") else path?.let { IMAGE_EXT.containsMatchIn(it) } == true
        }
    }
}

class OfflineImages(private val db: RunnelDatabase, private val prefs: AccountPrefs, private val cache: () -> ReaderImageCache, private val scope: CoroutineScope) {
    private var job: Job? = null
    private var again = false

    fun requestPrefetch(): Job = synchronized(this) {
        job?.takeIf { it.isActive }?.let { again = true; return it }
        scope.launch(Dispatchers.IO) {
            do {
                synchronized(this@OfflineImages) { again = false }
                runCatching { runOnce() }.onFailure { Log.w("OfflineImages", "prefetch failed", it) }
            } while (synchronized(this@OfflineImages) { again })
        }.also { job = it }
    }

    private suspend fun runOnce() {
        val feeds = prefs.settings.value.offlineImageFeeds
        if (feeds.isEmpty()) {
            if (prefs.offlinePrefetchedKeys().isNotEmpty()) prefs.setOfflinePrefetchedKeys(emptySet())
            return
        }
        val dao = db.rawArticleDao()
        val candidates = feeds.toList().chunked(500).flatMap { dao.offlineCandidates(it) }
        val done = prefs.offlinePrefetchedKeys().toMutableSet()
        val validKeys = HashSet<String>(candidates.size * 2).apply {
            for (c in candidates) { add("${c.id}"); add("${c.id}f") }
        }
        var dirty = done.retainAll(validKeys)
        val imgCache = cache()
        val gate = Semaphore(4)
        val failures = AtomicInteger(0)
        var newlyDone = 0
        try {
            for (c in candidates) {
                val neededKey = if (c.hasFull) "${c.id}f" else "${c.id}"
                val baseDone = "${c.id}" in done
                val fullDone = "${c.id}f" in done
                if (fullDone || (!c.hasFull && baseDone)) continue
                if (failures.get() >= 8) break
                val article = dao.readerArticle(c.id) ?: continue
                val urls = if (baseDone && c.hasFull) imageUrls(article.fullHtml, article.url)
                else (imageUrls(article.html, article.url) + imageUrls(article.fullHtml, article.url)).distinct()
                val hadNetworkFailure = AtomicBoolean(false)
                if (urls.isNotEmpty()) {
                    coroutineScope {
                        urls.map { url ->
                            async {
                                gate.withPermit {
                                    if (failures.get() >= 8) { hadNetworkFailure.set(true); return@withPermit }
                                    when (imgCache.prefetchWithOutcome(url, article.url)) {
                                        ReaderImageCache.PrefetchOutcome.OK -> failures.set(0)
                                        ReaderImageCache.PrefetchOutcome.PERMANENT_FAIL -> Unit
                                        ReaderImageCache.PrefetchOutcome.NETWORK_FAIL -> {
                                            failures.incrementAndGet()
                                            hadNetworkFailure.set(true)
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
                if (!hadNetworkFailure.get() && failures.get() < 8) {
                    if (c.hasFull) done.remove("${c.id}")
                    done.add(neededKey)
                    dirty = true
                    if (++newlyDone % 20 == 0) { prefs.setOfflinePrefetchedKeys(done); dirty = false }
                }
            }
        } finally {
            if (dirty) prefs.setOfflinePrefetchedKeys(done)
        }
    }

    companion object {
        fun imageUrls(html: String?, baseUrl: String?): List<String> {
            if (html.isNullOrBlank() || !html.contains("<img", ignoreCase = true)) return emptyList()
            return Jsoup.parseBodyFragment(html, baseUrl.orEmpty()).select("img[src]")
                .map { it.absUrl("src").ifBlank { it.attr("src") } }.filter { it.startsWith("http://") || it.startsWith("https://") }.distinct()
        }
    }
}
