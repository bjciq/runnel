package io.github.xccxcxxc.runnel

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import io.github.xccxcxxc.runnel.content.OfflineImages
import io.github.xccxcxxc.runnel.content.ReaderImageCache
import io.github.xccxcxxc.runnel.data.AccountPrefs
import io.github.xccxcxxc.runnel.data.ArticleRepository
import io.github.xccxcxxc.runnel.data.ArticleSource
import io.github.xccxcxxc.runnel.data.FilterMode
import io.github.xccxcxxc.runnel.data.db.ArticleContentEntity
import io.github.xccxcxxc.runnel.data.db.ArticleEntity
import io.github.xccxcxxc.runnel.data.db.FeedEntity
import io.github.xccxcxxc.runnel.data.db.LocalFeedState
import io.github.xccxcxxc.runnel.data.db.RunnelDatabase
import io.github.xccxcxxc.runnel.sync.local.FeedFetcher
import io.github.xccxcxxc.runnel.sync.local.LocalBackend
import io.github.xccxcxxc.runnel.ui.components.FeedIconFailures
import io.github.xccxcxxc.runnel.ui.reader.WebViewPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections

/** 后台省电与缓存优化回归测试：WebView 前后台暂停/内存裁剪、离线图片增量与 4xx 负缓存、Coil/阅读页共享缓存、图标负缓存、只读与 304 不清热缓存。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [35])
class BackgroundPowerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowSystemProperties.override("debug.sqlite.wal.syncmode", "NORMAL")
        FeedIconFailures.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
        FeedIconFailures.clear()
        WebViewPool.trimMemory()
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        WebViewPool.onAppForeground(act)
        WebViewPool.trimMemory()
    }

    private fun validPng(): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
            .compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Test
    fun webViewPoolPausesOnBackgroundResumesActiveOnlyAndTrimsIdle() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        WebViewPool.onAppForeground(activity)
        WebViewPool.trimMemory()

        val activeView = WebViewPool.obtain(activity)
        val parkedView = WebViewPool.obtain(activity)
        parkedView.tag = "<p>parked</p>"
        WebViewPool.park("acct:1", parkedView)
        val pooledView = WebViewPool.obtain(activity)
        WebViewPool.recycle(pooledView)

        WebViewPool.onAppBackground()
        assertTrue(WebViewPool.isBackgroundedForTest())
        assertTrue(WebViewPool.isTimersPausedForTest())
        assertTrue(shadowOf(activeView).wasOnPauseCalled())
        assertTrue(shadowOf(parkedView).wasOnPauseCalled())
        assertTrue(shadowOf(pooledView).wasOnPauseCalled())

        // 后台触发 trimMemory：释放 pool 与 parked，不销毁仍在屏的 activeView
        WebViewPool.trimMemory()
        assertEquals(0, WebViewPool.pooledCountForTest())
        assertEquals(0, WebViewPool.parkedCountForTest())

        // 回到前台：恢复 timers 并恢复 activeView
        WebViewPool.onAppForeground(activity)
        assertFalse(WebViewPool.isBackgroundedForTest())
        assertFalse(WebViewPool.isTimersPausedForTest())
        assertTrue(shadowOf(activeView).wasOnResumeCalled())

        // 释放 activeView 后再模拟后台 trimMemory（无任何实例存活），再回前台新建 WebView 应正常解除 timersPaused
        WebViewPool.recycle(activeView)
        WebViewPool.onAppBackground()
        assertTrue(WebViewPool.isTimersPausedForTest())
        WebViewPool.trimMemory()
        WebViewPool.onAppForeground(activity)
        val fresh = WebViewPool.obtain(activity)
        assertFalse(WebViewPool.isTimersPausedForTest())
        assertTrue(shadowOf(fresh).wasOnResumeCalled())

        WebViewPool.recycle(fresh)
        WebViewPool.trimMemory()
        controller.pause().stop().destroy()
    }

    @Test
    fun prefetchSkipsPermanent4xxFailuresButRetriesTransientErrors() {
        val cache = ReaderImageCache(OkHttpClient(), tmp.newFolder("img-4xx"))
        val notFound = server.url("/missing.png").toString()
        val flaky = server.url("/flaky.png").toString()
        val png = validPng()

        server.enqueue(MockResponse(code = 404))
        assertEquals(ReaderImageCache.PrefetchOutcome.PERMANENT_FAIL, cache.prefetchWithOutcome(notFound, null))
        assertEquals(1, server.requestCount)
        // 第二次命中负缓存，不再发起网络请求
        assertEquals(ReaderImageCache.PrefetchOutcome.PERMANENT_FAIL, cache.prefetchWithOutcome(notFound, null))
        assertEquals(1, server.requestCount)

        // 503 属于临时错误，不进永久负缓存，后续恢复 200 可正常成功
        server.enqueue(MockResponse(code = 503))
        assertEquals(ReaderImageCache.PrefetchOutcome.NETWORK_FAIL, cache.prefetchWithOutcome(flaky, null))
        server.enqueue(
            MockResponse.Builder()
                .headers(headersOf("Content-Type", "image/png"))
                .body(okio.Buffer().write(png))
                .build(),
        )
        assertEquals(ReaderImageCache.PrefetchOutcome.OK, cache.prefetchWithOutcome(flaky, null))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun offlineImagesPrefetchesIncrementallyAndHandlesFullHtmlUpgrade() = runBlocking {
        val png = validPng()
        val requested = Collections.synchronizedList(mutableListOf<String>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requested += request.url.encodedPath
                return if (request.url.encodedPath.endsWith("404.png")) {
                    MockResponse(code = 404)
                } else {
                    MockResponse.Builder()
                        .headers(headersOf("Content-Type", "image/png", "Cache-Control", "no-store"))
                        .body(okio.Buffer().write(png))
                        .build()
                }
            }
        }

        val db = RunnelDatabase.create(context, "test-offline-inc-${System.nanoTime()}.db")
        val spName = "test_offline_prefs_${System.nanoTime()}"
        val sp = context.getSharedPreferences(spName, Context.MODE_PRIVATE)
        val prefs = AccountPrefs(sp)
        val cache = ReaderImageCache(OkHttpClient(), tmp.newFolder("offline-inc"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val now = System.currentTimeMillis()
            db.feedDao().upsertFeeds(listOf(FeedEntity("feed/a", "A", null, null, null, null, 0)))
            db.articleDao().insertArticles(
                listOf(
                    ArticleEntity(1, "feed/a", "第一篇", null, "https://ex.com/1", now - 2, "摘要", null, 1, false, false, now),
                    ArticleEntity(2, "feed/a", "第二篇", null, "https://ex.com/2", now - 1, "摘要", null, 1, false, false, now),
                ),
            )
            db.articleDao().insertContents(
                listOf(
                    ArticleContentEntity(1, """<p><img src="${server.url("/a1.png")}"></p>""", null),
                    ArticleContentEntity(2, """<p><img src="${server.url("/a2-404.png")}"></p>""", null),
                ),
            )
            prefs.update { it.copy(offlineImageFeeds = setOf("feed/a")) }

            val offline = OfflineImages(db, prefs, { cache }, scope)
            offline.requestPrefetch().join()
            assertEquals(listOf("/a1.png", "/a2-404.png"), requested.sorted())

            // 第二次运行（即使新建 OfflineImages 模拟冷启动）：已预取文章直接跳过，0 次新请求
            requested.clear()
            OfflineImages(db, prefs, { cache }, scope).requestPrefetch().join()
            assertTrue("不应重复请求已预取文章：$requested", requested.isEmpty())

            // 新增第 3 篇 + 第 1 篇抓取全文新增 fullHtml 图片：仅下载这两处新增图片
            db.articleDao().insertArticles(
                listOf(ArticleEntity(3, "feed/a", "第三篇", null, "https://ex.com/3", now, "摘要", null, 1, false, false, now)),
            )
            db.articleDao().insertContents(
                listOf(ArticleContentEntity(3, """<p><img src="${server.url("/a3.png")}"></p>""", null)),
            )
            db.articleDao().setFullHtml(1, """<p><img src="${server.url("/a1-full.png")}"></p>""")

            OfflineImages(db, prefs, { cache }, scope).requestPrefetch().join()
            assertEquals(listOf("/a1-full.png", "/a3.png"), requested.sorted())
        } finally {
            scope.cancel()
            db.close()
            context.deleteSharedPreferences(spName)
        }
    }

    @Test
    fun coilAndReaderImageCacheShareSameOkHttpDiskCache() = runBlocking {
        val png = validPng()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse.Builder()
                    .headers(headersOf("Content-Type", "image/png", "Cache-Control", "no-store"))
                    .body(okio.Buffer().write(png))
                    .build()
        }

        val cache = ReaderImageCache(OkHttpClient(), tmp.newFolder("shared-cache"))
        val loader = ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { cache.httpClient })) }
            .diskCache(null)
            .build()

        // 1) 列表 Coil 先下首图，断网后阅读页 ReaderImageCache 直接命中本地缓存
        val url1 = server.url("/hero1.png").toString()
        val r1 = loader.execute(ImageRequest.Builder(context).data(url1).build())
        assertTrue("Coil 首次加载应成功：$r1", r1 is SuccessResult)
        assertEquals(1, server.requestCount)

        // 2) 阅读页预下载图 2，断网后列表 Coil 直接命中本地缓存
        val url2 = server.url("/hero2.png").toString()
        assertTrue(cache.prefetch(url2, "https://ex.com/post"))
        assertEquals(2, server.requestCount)

        server.close() // 彻底断网

        val readerHit = cache.fetch(url1, mapOf("Accept" to "image/webp,*/*", "Referer" to "https://ex.com/post"))
        assertNotNull("阅读页应直接命中 Coil 写入的共享缓存", readerHit)
        assertArrayEquals(png, readerHit!!.data.readBytes())

        val coilHit = loader.execute(ImageRequest.Builder(context).data(url2).build())
        assertTrue("Coil 应直接命中阅读页写入的共享缓存：$coilHit", coilHit is SuccessResult)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun feedIconFailuresRecordsOnlyPermanent4xx() {
        val u404 = "https://ex.com/favicon.ico"
        val u500 = "https://ex.com/500.ico"
        val uNet = "https://ex.com/offline.ico"
        val u429 = "https://ex.com/ratelimit.ico"

        assertTrue(FeedIconFailures.recordIfPermanent(u404, HttpException(NetworkResponse(code = 404))))
        assertTrue(FeedIconFailures.isFailed(u404))

        assertFalse(FeedIconFailures.recordIfPermanent(u500, HttpException(NetworkResponse(code = 500))))
        assertFalse(FeedIconFailures.isFailed(u500))

        assertFalse(FeedIconFailures.recordIfPermanent(u429, HttpException(NetworkResponse(code = 429))))
        assertFalse(FeedIconFailures.isFailed(u429))

        assertFalse(FeedIconFailures.recordIfPermanent(uNet, IOException("no network")))
        assertFalse(FeedIconFailures.isFailed(uNet))
    }

    @Test
    fun readOnlyQueriesAndLocal304DoNotInvalidateRepositoryCache() = runBlocking {
        val db = RunnelDatabase.create(context, "test-304-cache-${System.nanoTime()}.db")
        val spName = "test_304_prefs_${System.nanoTime()}"
        val prefs = AccountPrefs(context.getSharedPreferences(spName, Context.MODE_PRIVATE))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val feedUrl1 = server.url("/f1.xml").toString()
            val feedUrl2 = server.url("/f2.xml").toString()
            val now = System.currentTimeMillis()
            db.feedDao().upsertFeeds(
                listOf(
                    FeedEntity("feed/1", "源1", null, null, feedUrl1, null, 0),
                    FeedEntity("feed/2", "源2", null, null, feedUrl2, null, 1),
                ),
            )
            db.localDao().upsertState(LocalFeedState("feed/1", "\"e1\"", null, now - 10_000, now - 10_000, null))
            db.localDao().upsertState(LocalFeedState("feed/2", "\"e2\"", null, now - 10_000, now - 10_000, null))
            db.articleDao().insertArticles(
                listOf(ArticleEntity(10, "feed/1", "测试文章", null, "https://ex.com/10", now, "摘要", null, 1, false, false, now)),
            )

            val http = OkHttpClient()
            val backend = LocalBackend(db, FeedFetcher(http))
            val repo = ArticleRepository(
                db, Graph.get().prefs, prefs,
                io.github.xccxcxxc.runnel.data.FlagStore(),
                io.github.xccxcxxc.runnel.sync.SyncEngine(db, prefs, backend, http, scope),
                io.github.xccxcxxc.runnel.content.FullTextFetcher(http),
                scope,
            )

            // 预热列表热缓存
            assertEquals(1, repo.loadList(ArticleSource.All, FilterMode.UNREAD).size)
            assertNotNull(repo.peekList(ArticleSource.All, FilterMode.UNREAD))

            // 模拟两个源全部返回 304 Not Modified
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse(code = 304)
            }
            val added = backend.sync {}
            assertEquals(0, added)

            // 304 批量写状态后不应清空文章热缓存，且 checkedAt 已更新
            assertNotNull("304 同步不应误清热缓存", repo.peekList(ArticleSource.All, FilterMode.UNREAD))
            assertTrue(db.localDao().state("feed/1")!!.checkedAt >= now)
            assertTrue(db.localDao().state("feed/2")!!.checkedAt >= now)
        } finally {
            scope.cancel()
            db.close()
            context.deleteSharedPreferences(spName)
        }
    }
}
