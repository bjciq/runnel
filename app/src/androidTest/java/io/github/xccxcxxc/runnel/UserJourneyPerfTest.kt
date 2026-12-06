package io.github.xccxcxxc.runnel

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.xccxcxxc.runnel.data.AccountType
import io.github.xccxcxxc.runnel.data.PullBottom
import io.github.xccxcxxc.runnel.data.SortSubs
import io.github.xccxcxxc.runnel.data.db.ArticleContentEntity
import io.github.xccxcxxc.runnel.data.db.ArticleEntity
import io.github.xccxcxxc.runnel.data.db.FeedEntity
import io.github.xccxcxxc.runnel.data.db.FolderEntity
import io.github.xccxcxxc.runnel.data.db.inTransaction
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.ui.reader.WebViewPool
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 真实用户全链路响应速度与稳定性测试（不挂载 ComposeTestRule 虚拟时钟，100% 跑在真实系统 Choreographer VSync + SQLite + WebView 上）：
 * 测量「手指按下订阅源 → 列表首屏上屏」「手指按压 60ms 点文章 → 抬起 → WebView HTML 注入与真实像素首帧绘出」「连续翻篇、右滑返回与千篇列表快滑点选稳定性」。
 */
@RunWith(AndroidJUnit4::class)
class UserJourneyPerfTest {
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var activityRef: MainActivity
    private lateinit var account: AccountSession

    @Before
    fun setUp() {
        PerfMonitor.reset()
        PerfMonitor.clearClickLog()
        account = TestAccounts.fresh(AccountType.LOCAL)
        account.prefs.update { it.copy(sortSubs = SortSubs.FEEDS_FIRST) }
        Graph.get().prefs.updateSettings {
            it.copy(pullBottom = PullBottom.NEXT_FEED, oldestFirstUnread = false, markAllAsk = false)
        }
        seedRealisticLibrary()
    }

    @After
    fun tearDown() {
        scenario?.close()
    }

    private fun seedRealisticLibrary() = runBlocking {
        val now = 1_760_000_000_000L
        val folders = (1..4).map { FolderEntity("folder/$it", "资讯分类 $it", it) }
        val feeds = (1..20).map { f ->
            FeedEntity(
                id = "feed/$f", title = "深度专栏源 #$f", folderId = if (f <= 6) null else "folder/${(f % 4) + 1}",
                siteUrl = "https://ex$f.com", feedUrl = "https://ex$f.com/rss", iconUrl = null, sortIndex = f,
            )
        }
        val bodyParagraphs = (1..45).joinToString("") {
            "<p>第 $it 段真实长文内容：用于检验在大量订阅文章下，从手指点击列表项到 Chromium WebView 真正完成排版并绘制上屏的全链路响应耗时与帧率稳定性。</p>"
        }
        val articles = ArrayList<ArticleEntity>(2_000)
        val contents = ArrayList<ArticleContentEntity>(2_000)
        for (i in 1..2_000) {
            val f = ((i - 1) % 20) + 1
            val id = i.toLong()
            articles += ArticleEntity(
                id = id, feedId = "feed/$f", title = "专栏源#$f 文章标题 $id", author = "编辑部",
                url = "https://ex$f.com/post/$id", publishedAt = now - i * 60_000L,
                summary = "这是第 $id 篇文章的列表摘要预览，模拟真实日常阅读场景下的多行文本排版开销与数据库读写负载。",
                thumbUrl = null, readingMinutes = 5, isRead = i > 1_200, isStarred = i % 30 == 0, fetchedAt = now,
            )
            contents += ArticleContentEntity(id, "<div id=\"probe-$id\" style=\"height:64px;background:#24c48e\">正文探针 $id</div>$bodyParagraphs", null)
        }
        account.db.inTransaction {
            account.db.feedDao().upsertFolders(folders)
            account.db.feedDao().upsertFeeds(feeds)
            articles.chunked(500).forEach { account.db.articleDao().insertArticles(it) }
            contents.chunked(500).forEach { account.db.articleDao().insertContents(it) }
        }
    }

    private fun findNodeBounds(match: (AccessibilityNodeInfo, Rect) -> Boolean): Rect? {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeFirst()
            val r = Rect()
            n.getBoundsInScreen(r)
            if (match(n, r)) return r
            for (i in 0 until n.childCount) n.getChild(i)?.let(stack::addLast)
        }
        return null
    }

    private fun awaitBounds(label: String = "", timeoutMs: Long = 10_000L, settleMs: Long = 180L, match: (AccessibilityNodeInfo, Rect) -> Boolean): Rect {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val r = findNodeBounds(match)
            if (r != null) {
                if (settleMs > 0) {
                    SystemClock.sleep(settleMs)
                    findNodeBounds(match)?.let { return it }
                }
                return r
            }
            SystemClock.sleep(12)
        }
        val dump = ArrayList<String>()
        findNodeBounds { n, r ->
            if (!n.text.isNullOrEmpty() || !n.contentDescription.isNullOrEmpty()) dump += "[t=${n.text} d=${n.contentDescription} b=$r]"
            false
        }
        error("等待界面节点超时($label): ${dump.take(20)}")
    }

    private fun awaitOnScreenText(text: String, substring: Boolean = false, settleMs: Long = 220L): Rect =
        awaitBounds(label = text, settleMs = settleMs) { n, r ->
            val t = n.text?.toString().orEmpty()
            val ok = if (substring) t.contains(text) else t == text || t.contains(text)
            ok && r.left in 0..500 && r.width() > 40 && r.top in 80..2300
        }

    private fun awaitDesc(desc: String, settleMs: Long = 120L): Rect =
        awaitBounds(label = desc, settleMs = settleMs) { n, r -> n.contentDescription?.toString()?.contains(desc) == true && r.width() > 20 && r.left >= 0 }

    private fun realFingerTap(x: Float, y: Float, holdMs: Long = 60L): Long {
        val inst = InstrumentationRegistry.getInstrumentation()
        val downAt = SystemClock.uptimeMillis()
        MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, x, y, 0).also { inst.sendPointerSync(it); it.recycle() }
        if (holdMs > 0) SystemClock.sleep(holdMs)
        val upAt = SystemClock.uptimeMillis()
        val t0 = SystemClock.elapsedRealtime()
        MotionEvent.obtain(downAt, upAt, MotionEvent.ACTION_UP, x, y, 0).also { inst.sendPointerSync(it); it.recycle() }
        return t0
    }

    private fun realSwipe(x0: Float, y0: Float, x1: Float, y1: Float, steps: Int = 10, durationMs: Long = 110L) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val downAt = SystemClock.uptimeMillis()
        MotionEvent.obtain(downAt, downAt, MotionEvent.ACTION_DOWN, x0, y0, 0).also { inst.sendPointerSync(it); it.recycle() }
        val stepSleep = (durationMs / steps).coerceAtLeast(4L)
        for (s in 1..steps) {
            SystemClock.sleep(stepSleep)
            val f = s.toFloat() / steps
            val t = SystemClock.uptimeMillis()
            MotionEvent.obtain(downAt, t, MotionEvent.ACTION_MOVE, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, 0).also { inst.sendPointerSync(it); it.recycle() }
        }
        val upAt = SystemClock.uptimeMillis()
        MotionEvent.obtain(downAt, upAt, MotionEvent.ACTION_UP, x1, y1, 0).also { inst.sendPointerSync(it); it.recycle() }
    }

    private fun collectWebViews(v: View, out: MutableList<WebView>) {
        if (v is WebView && v.isAttachedToWindow) out += v
        else if (v is ViewGroup) for (i in 0 until v.childCount) collectWebViews(v.getChildAt(i), out)
    }

    private fun awaitArticlePainted(articleId: Long, t0: Long): Triple<Long, Long, Long> {
        val htmlLoadedAt = AtomicLong(-1L)
        val committedAt = AtomicLong(-1L)
        val paintedAt = AtomicLong(-1L)
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline && paintedAt.get() < 0L) {
            val latch = CountDownLatch(1)
            activityRef.runOnUiThread {
                val views = ArrayList<WebView>(4)
                collectWebViews(activityRef.window.decorView, views)
                val target = views.firstOrNull { (it.tag as? String)?.contains("probe-$articleId") == true }
                if (target != null) {
                    if (htmlLoadedAt.get() < 0L) htmlLoadedAt.compareAndSet(-1L, SystemClock.elapsedRealtime() - t0)
                    if (committedAt.get() < 0L && WebViewPool.isCommitted(target)) committedAt.compareAndSet(-1L, SystemClock.elapsedRealtime() - t0)
                    if (WebViewPool.isPainted(target)) paintedAt.compareAndSet(-1L, SystemClock.elapsedRealtime() - t0)
                }
                latch.countDown()
            }
            latch.await(1, TimeUnit.SECONDS)
            if (paintedAt.get() < 0L) SystemClock.sleep(6)
        }
        check(paintedAt.get() >= 0L) { "等待文章 $articleId WebView 绘制超时 (html=${htmlLoadedAt.get()}, commit=${committedAt.get()})" }
        return Triple(htmlLoadedAt.get(), committedAt.get().let { if (it < 0L) paintedAt.get() else it }, paintedAt.get())
    }

    @Test
    fun fullUserJourneySpeedAndStability() {
        scenario = ActivityScenario.launch(Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java))
        scenario!!.onActivity { activityRef = it }
        awaitOnScreenText("深度专栏源 #1", settleMs = 350L)
        PerfMonitor.reset()

        val feedVisibleSamples = ArrayList<Long>()
        val htmlLoadSamples = ArrayList<Long>()
        val commitSamples = ArrayList<Long>()
        val webPaintSamples = ArrayList<Long>()
        val w = activityRef.window.decorView.width.toFloat()
        val h = activityRef.window.decorView.height.toFloat()

        for (feedIdx in 1..5) {
            val feedTitle = "深度专栏源 #$feedIdx"
            val firstId = feedIdx.toLong()
            val secondId = (feedIdx + 20).toLong()
            val thirdId = (feedIdx + 40).toLong()
            val firstTitle = "专栏源#$feedIdx 文章标题 $firstId"
            val thirdTitle = "专栏源#$feedIdx 文章标题 $thirdId"

            val feedRect = awaitOnScreenText(feedTitle, settleMs = 260L)
            val tFeed = realFingerTap(feedRect.exactCenterX(), feedRect.exactCenterY(), holdMs = 60L)
            awaitOnScreenText(firstTitle, settleMs = 0L)
            feedVisibleSamples += (SystemClock.elapsedRealtime() - tFeed)

            val row1 = awaitOnScreenText(firstTitle, settleMs = 360L)
            val tArt1 = realFingerTap(row1.exactCenterX(), row1.exactCenterY(), holdMs = 65L)
            val (load1, commit1, paint1) = awaitArticlePainted(firstId, tArt1)
            htmlLoadSamples += load1; commitSamples += commit1; webPaintSamples += paint1
            SystemClock.sleep(520)

            val nextRect = awaitDesc("下一篇", settleMs = 100L)
            val tNext = realFingerTap(nextRect.exactCenterX(), nextRect.exactCenterY(), holdMs = 40L)
            val (_, _, paint2) = awaitArticlePainted(secondId, tNext)
            assertTrue("下一篇必须正常绘出: $paint2 ms", paint2 >= 0L)
            SystemClock.sleep(520)

            // 真实全屏右滑返回列表页
            realSwipe(w * 0.08f, h * 0.5f, w * 0.88f, h * 0.5f, steps = 10, durationMs = 110L)
            val row3 = awaitOnScreenText(thirdTitle, settleMs = 420L)

            val tArt3 = realFingerTap(row3.exactCenterX(), row3.exactCenterY(), holdMs = 65L)
            val (load3, commit3, paint3) = awaitArticlePainted(thirdId, tArt3)
            htmlLoadSamples += load3; commitSamples += commit3; webPaintSamples += paint3
            SystemClock.sleep(520)

            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitOnScreenText(thirdTitle, settleMs = 450L)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            awaitOnScreenText("深度专栏源 #${(feedIdx % 5) + 1}", settleMs = 450L)
        }

        // 进入「全部未读（1,200 篇）」快速连续上滑 5 次后立即点击可见文章，验证零错开、零崩溃
        val allRect = awaitBounds(settleMs = 150L) { n, r -> n.viewIdResourceName == "row_all" && r.width() > 100 }
        realFingerTap(allRect.exactCenterX(), allRect.exactCenterY(), holdMs = 60L)
        awaitOnScreenText("文章标题 ", substring = true, settleMs = 300L)
        repeat(5) {
            realSwipe(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.18f, steps = 8, durationMs = 85L)
            SystemClock.sleep(160)
        }
        // 模拟真实用户：高速连滑后先轻触一下屏幕刹停 iOS 惯性滚动，再点选目标文章
        SystemClock.sleep(250)
        realFingerTap(w * 0.5f, h * 0.5f, holdMs = 30L)
        SystemClock.sleep(180)
        val deepRect = awaitBounds(label = "deepArticle", settleMs = 100L) { n, r ->
            val t = n.text?.toString().orEmpty()
            t.contains("文章标题 ") && r.left in 0..450 && r.top in 320..1400 && r.bottom < 1800
        }
        val prevOpenCount = PerfMonitor.recentListClicks().count { it.outcome == "OPEN" }
        val tDeep = realFingerTap(deepRect.exactCenterX(), deepRect.exactCenterY(), holdMs = 60L)
        val clickDeadline = SystemClock.elapsedRealtime() + 5_000L
        while (PerfMonitor.recentListClicks().count { it.outcome == "OPEN" } <= prevOpenCount && SystemClock.elapsedRealtime() < clickDeadline) SystemClock.sleep(8)
        val deepClick = PerfMonitor.recentListClicks().first { it.outcome == "OPEN" }
        val (deepLoad, deepCommit, deepPaint) = awaitArticlePainted(deepClick.itemId, tDeep)
        htmlLoadSamples += deepLoad; commitSamples += deepCommit; webPaintSamples += deepPaint
        SystemClock.sleep(350)

        val clicks = PerfMonitor.recentListClicks().filter { it.outcome == "OPEN" }
        assertTrue("应记录全部真实点击打开事件, 实际=${clicks.size}", clicks.size >= 11)
        for (c in clicks) {
            assertEquals("列表点击文章与阅读页实际打开文章必须 100% 一致: $c", c.itemId, c.readerId)
        }

        val stats = PerfMonitor.snapshot()
        fun List<Long>.median() = sorted()[size / 2]
        fun List<Long>.avg() = map { it.toDouble() }.average()
        val summary = "E2E_PERF | feedVisible(med=${feedVisibleSamples.median()}ms avg=${"%.1f".format(feedVisibleSamples.avg())}ms $feedVisibleSamples) | " +
            "htmlInject(med=${htmlLoadSamples.median()}ms avg=${"%.1f".format(htmlLoadSamples.avg())}ms $htmlLoadSamples) | " +
            "webCommit(med=${commitSamples.median()}ms avg=${"%.1f".format(commitSamples.avg())}ms $commitSamples) | " +
            "webPainted(med=${webPaintSamples.median()}ms avg=${"%.1f".format(webPaintSamples.avg())}ms $webPaintSamples) | " +
            "frames(total=${stats.total} janky=${stats.janky} jankPct=${"%.2f".format(stats.jankPercent)}% worst=${"%.1f".format(stats.worstMs)}ms)"
        Log.i("JourneyPerf", summary)
    }
}
