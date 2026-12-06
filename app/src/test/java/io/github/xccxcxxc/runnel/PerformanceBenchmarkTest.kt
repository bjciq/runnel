package io.github.xccxcxxc.runnel

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import io.github.xccxcxxc.runnel.content.ArticleProcessor
import io.github.xccxcxxc.runnel.data.AccountType
import io.github.xccxcxxc.runnel.data.ArticleSort
import io.github.xccxcxxc.runnel.data.ArticleSource
import io.github.xccxcxxc.runnel.data.FilterMode
import io.github.xccxcxxc.runnel.data.FlagStore
import io.github.xccxcxxc.runnel.data.GroupBy
import io.github.xccxcxxc.runnel.data.SyncMode
import io.github.xccxcxxc.runnel.data.db.ArticleContentEntity
import io.github.xccxcxxc.runnel.data.db.ArticleEntity
import io.github.xccxcxxc.runnel.data.db.ArticleListItem
import io.github.xccxcxxc.runnel.data.db.FeedEntity
import io.github.xccxcxxc.runnel.data.db.FolderEntity
import io.github.xccxcxxc.runnel.data.db.RunnelDatabase
import io.github.xccxcxxc.runnel.data.db.inTransaction
import io.github.xccxcxxc.runnel.sync.local.FeedDates
import io.github.xccxcxxc.runnel.ui.clockTime
import io.github.xccxcxxc.runnel.ui.list.ArticleListState
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class PerformanceBenchmarkTest {
    private lateinit var graph: AppGraph
    private lateinit var account: AccountSession

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowSystemProperties.override("debug.sqlite.wal.syncmode", "NORMAL")
        Graph.init(ApplicationProvider.getApplicationContext())
        graph = Graph.get()
        val saved = graph.prefs.addAccount(AccountType.LOCAL, "", "")
        account = graph.session(saved.id)!!
        account.prefs.update { it.copy(syncMode = SyncMode.MANUAL) }
    }

    @After
    fun tearDown() {
        account.close()
        graph.scope.cancel()
    }

    private fun medianMs(warmup: Int = 4, runs: Int = 9, block: () -> Unit): Double {
        repeat(warmup) { block() }
        val samples = DoubleArray(runs) { measureNanoTime(block) / 1_000_000.0 }
        samples.sort()
        return samples[runs / 2]
    }

    @Test
    fun migration3To4PreservesDataAndDropsFts() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration-v3-test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx).name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `folders` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `sortIndex` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `feeds` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `folderId` TEXT, `siteUrl` TEXT, `feedUrl` TEXT, `iconUrl` TEXT, `sortIndex` INTEGER NOT NULL, `localIcon` TEXT, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_feeds_folderId` ON `feeds` (`folderId`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `articles` (`id` INTEGER NOT NULL, `feedId` TEXT NOT NULL, `title` TEXT NOT NULL, `author` TEXT, `url` TEXT, `publishedAt` INTEGER NOT NULL, `summary` TEXT NOT NULL, `thumbUrl` TEXT, `readingMinutes` INTEGER NOT NULL, `isRead` INTEGER NOT NULL, `isStarred` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_feedId_publishedAt` ON `articles` (`feedId`, `publishedAt`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_isRead_publishedAt` ON `articles` (`isRead`, `publishedAt`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_isStarred_publishedAt` ON `articles` (`isStarred`, `publishedAt`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_publishedAt` ON `articles` (`publishedAt`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `article_content` (`articleId` INTEGER NOT NULL, `html` TEXT NOT NULL, `fullHtml` TEXT, PRIMARY KEY(`articleId`))")
                        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `articles_fts` USING FTS4(`title` TEXT NOT NULL, `summary` TEXT NOT NULL, content=`articles`)")
                        db.execSQL("CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_articles_fts_AFTER_INSERT AFTER INSERT ON `articles` BEGIN INSERT INTO `articles_fts`(`docid`, `title`, `summary`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`summary`); END")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `pending_actions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `articleId` INTEGER NOT NULL, `action` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_actions_articleId` ON `pending_actions` (`articleId`)")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `local_feed_state` (`feedId` TEXT NOT NULL, `etag` TEXT, `lastModified` TEXT, `seenStamp` INTEGER NOT NULL, `checkedAt` INTEGER NOT NULL, `error` TEXT, PRIMARY KEY(`feedId`))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS `local_seen` (`articleId` INTEGER NOT NULL, `feedId` TEXT NOT NULL, `lastSeenAt` INTEGER NOT NULL, PRIMARY KEY(`articleId`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_seen_feedId` ON `local_seen` (`feedId`)")
                        db.execSQL("INSERT INTO `feeds` VALUES ('feed/1', '测试源', NULL, 'https://ex.com', 'https://ex.com/rss', NULL, 0, NULL)")
                        db.execSQL("INSERT INTO `articles` VALUES (42, 'feed/1', '迁移保留标题 50% 优惠', '作者', 'https://ex.com/42', 1700000000000, '迁移保留摘要_下划线', NULL, 3, 0, 1, 1700000000000)")
                        db.execSQL("INSERT INTO `article_content` VALUES (42, '<p>正文</p>', NULL)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase.close()
        helper.close()

        val upgraded = RunnelDatabase.create(ctx, dbName)
        try {
            val loaded = upgraded.articleDao().readerArticle(42)!!
            assertEquals("迁移保留标题 50% 优惠", loaded.title)
            val ftsLeft = upgraded.openHelper.readableDatabase.query("SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%articles_fts%'").use {
                it.moveToFirst(); it.getInt(0)
            }
            assertEquals(0, ftsLeft)
        } finally {
            upgraded.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun benchmarkCoreHotPaths() = runBlocking {
        val now = 1_760_000_000_000L
        val items = (1..5_000).map { i ->
            ArticleListItem(
                id = i.toLong(),
                feedId = "feed/${i % 50}",
                feedTitle = "极客科技周刊 ${i % 50}",
                feedIcon = null,
                feedSite = "https://example.com",
                title = "深度解析新一代移动系统架构与人工智能推理引擎优化实践 #$i",
                summary = "本文详细探讨了高刷新率屏幕下的界面排版、SQLite 索引覆盖扫描、零装箱集合与内存缓存策略在实际客户端工程中的落地效果。".repeat(2),
                thumbUrl = if (i % 3 == 0) "https://example.com/$i.jpg" else null,
                publishedAt = now - i * 1_000_000L,
                readingMinutes = 4,
                isRead = i > 3_000,
                isStarred = i % 25 == 0,
            )
        }
        val batchIds = (1L..3_000L).toList()

        // 1. FlagStore 渐进阅读标记 20 次 + 批量全部标已读 3,000 篇 + 6 次列表未读数重算
        val flagMs = medianMs {
            val store = FlagStore()
            var sum = 0
            for (step in 1..20) {
                store.setRead(listOf(step.toLong()), true)
                if (step % 4 == 0) sum += store.countUnread(items)
            }
            store.setRead(batchIds, true)
            val unread = store.countUnread(items)
            assertTrue(sum > 0 && unread == 0)
        }

        // 2. BuiltList 5,000 篇列表构建（日期分组 + 按需索引）+ 双词过滤 + 500 行时间格式化
        val listMs = medianMs {
            val built = ArticleListState.buildOrdered(items, ArticleSort.NEWEST_FIRST, GroupBy.DATE)
            val filtered = ArticleListState.filterItems(items, "人工智能 索引")
            var len = 0
            for (i in 0 until 500) len += clockTime(built.items[i].publishedAt).length
            assertTrue(built.rows.size > 5_000 && filtered.size == 5_000 && len > 0)
        }

        // 3. ArticleProcessor 200 篇复杂 HTML 清洗 + 标题反转义 + RSS/Atom 日期解析
        val sampleHtml = buildString {
            append("<div><script>evil()</script><style>.x{color:red}</style>")
            append("<p>   </p><figure><img data-src=\"https://img.example.com/a.jpg\" ")
            append("srcset=\"https://img.example.com/640.jpg 640w, https://img.example.com/1280.jpg 1280w, https://img.example.com/2400.jpg 2400w\" width=\"1280\"></figure>")
            append("<iframe src=\"//player.bilibili.com/player.html?bvid=BV1xx\" width=\"640\" height=\"360\"></iframe>")
            repeat(8) {
                append("<p>在 Android 120Hz 高刷设备上，每一次多余的 DOM 克隆与 Regex 编译都会累积成可感知的同步耗时。Performance matters in modern RSS readers with offline caching.</p>")
            }
            append("<img src=\"https://pixel.wp.com/g.gif\" width=\"1\" height=\"1\"></div>")
        }
        val dates = listOf("Mon, 06 Oct 2026 08:30:15 +0800", "2026-10-06T08:30:15Z", "2026-10-06 08:30:15")
        val htmlMs = medianMs(warmup = 3, runs = 7) {
            var minutesSum = 0
            repeat(200) { i ->
                val p = ArticleProcessor.process(sampleHtml, "https://www.dapenti.com/blog/p.asp?id=$i")
                val t = ArticleProcessor.cleanTitle("极客日报：高性能架构设计实践 #$i")
                val ts = FeedDates.parse(dates[i % dates.size]) ?: 0L
                minutesSum += p.readingMinutes + t.length + (ts and 1L).toInt()
            }
            assertTrue(minutesSum > 200)
        }

        // 初始化 5,000 篇底表（4,500 已读 + 500 未读）
        val folders = (0 until 5).map { FolderEntity("user/-/label/folder-$it", "文件夹 $it", it) }
        val feeds = (0 until 50).map { FeedEntity("feed/$it", "订阅源 $it", "user/-/label/folder-${it % 5}", "https://ex.com", "https://ex.com/$it.xml", null, it) }
        val entities = items.map { a ->
            ArticleEntity(a.id, a.feedId, a.title, "作者", "https://ex.com/${a.id}", a.publishedAt, a.summary, a.thumbUrl, 4, a.isRead, a.isStarred, now)
        }
        val contents = items.map { a -> ArticleContentEntity(a.id, "<p>正文 ${a.id}</p>", null) }
        account.db.inTransaction {
            account.db.articleDao().clearArticles()
            account.db.articleDao().clearContent()
            account.db.feedDao().upsertFolders(folders)
            account.db.feedDao().upsertFeeds(feeds)
            entities.chunked(500).forEach { account.db.articleDao().insertArticles(it) }
            contents.chunked(500).forEach { account.db.articleDao().insertContents(it) }
        }
        // 4. SQLite 全部标为已读（3,000 篇）+ 批量恢复未读（3,000 篇）
        val dbMarkMs = medianMs(warmup = 2, runs = 5) {
            runBlocking {
                val marked = account.repo.markAllRead(ArticleSource.All, Long.MAX_VALUE)
                assertEquals(3_000, marked)
                account.repo.setRead(batchIds, false)
            }
        }

        // 将 501..3,000 标为已读，保留 500 篇未读供列表与下一订阅源查询基准测试
        account.db.inTransaction { account.db.articleDao().setRead((501L..3_000L).toList(), true) }

        // 5. SQLite 列表与下一订阅源热路径查询（10 次 nextSource + 20 次单源未读 + 10 次文件夹未读）
        val dbQueryMs = medianMs(warmup = 3, runs = 7) {
            runBlocking {
                repeat(10) { i ->
                    val next = account.repo.nextSource(ArticleSource.Feed("feed/${i % 40}", "源", null), FilterMode.ALL)
                    assertTrue(next != null)
                }
                repeat(20) { i ->
                    val feedList = account.repo.loadList(ArticleSource.Feed("feed/${i % 50}", "源", null), FilterMode.UNREAD)
                    assertTrue(feedList.isNotEmpty())
                }
                repeat(10) { i ->
                    val folderList = account.repo.loadList(ArticleSource.Folder("user/-/label/folder-${i % 5}", "文件夹"), FilterMode.UNREAD)
                    assertTrue(folderList.isNotEmpty())
                }
            }
        }

        println(
            "BENCHMARK_RESULT | flagMs=%.2f | listMs=%.2f | htmlMs=%.2f | dbMarkMs=%.2f | dbQueryMs=%.2f | totalMs=%.2f"
                .format(java.util.Locale.US, flagMs, listMs, htmlMs, dbMarkMs, dbQueryMs, flagMs + listMs + htmlMs + dbMarkMs + dbQueryMs),
        )
    }
}
