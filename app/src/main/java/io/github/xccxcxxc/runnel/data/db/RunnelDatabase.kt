package io.github.xccxcxxc.runnel.data.db

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "folders")
data class FolderEntity(@PrimaryKey val id: String, val title: String, val sortIndex: Int)

@Entity(tableName = "feeds", indices = [Index("folderId")])
data class FeedEntity(
    @PrimaryKey val id: String, val title: String, val folderId: String?, val siteUrl: String?,
    val feedUrl: String?, val iconUrl: String?, val sortIndex: Int, val localIcon: String? = null,
)

@Entity(
    tableName = "articles",
    indices = [
        Index(value = ["isRead", "publishedAt", "id"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
        Index(value = ["feedId", "publishedAt", "id"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
        Index(value = ["isStarred", "publishedAt", "id"], orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.DESC]),
    ],
)
data class ArticleEntity(
    @PrimaryKey val id: Long, val feedId: String, val title: String, val author: String?, val url: String?,
    val publishedAt: Long, val summary: String, val thumbUrl: String?, val readingMinutes: Int,
    val isRead: Boolean, val isStarred: Boolean, val fetchedAt: Long,
)

@Entity(tableName = "article_content")
data class ArticleContentEntity(@PrimaryKey val articleId: Long, val html: String, val fullHtml: String?)

@Entity(tableName = "pending_actions", indices = [Index("articleId")])
data class PendingActionEntity(@PrimaryKey(autoGenerate = true) val id: Long = 0, val articleId: Long, val action: Int, val createdAt: Long) {
    companion object { const val READ = 0; const val UNREAD = 1; const val STAR = 2; const val UNSTAR = 3 }
}

@Entity(tableName = "local_feed_state")
data class LocalFeedState(@PrimaryKey val feedId: String, val etag: String?, val lastModified: String?, val seenStamp: Long, val checkedAt: Long, val error: String?)

@Entity(tableName = "local_seen", indices = [Index("feedId")])
data class LocalSeen(@PrimaryKey val articleId: Long, val feedId: String, val lastSeenAt: Long)

@Immutable
data class ArticleListItem(
    val id: Long, val feedId: String, val feedTitle: String, val feedIcon: String?, val feedSite: String?,
    val title: String, val summary: String, val thumbUrl: String?, val publishedAt: Long,
    val readingMinutes: Int, val isRead: Boolean, val isStarred: Boolean,
)

data class ReaderArticle(
    val id: Long, val feedId: String, val feedTitle: String, val title: String, val author: String?, val url: String?,
    val publishedAt: Long, val readingMinutes: Int, val isRead: Boolean, val isStarred: Boolean, val html: String?, val fullHtml: String?,
)

data class FeedCount(val feedId: String, val cnt: Int)
data class ArticleFlags(val id: Long, val isRead: Boolean, val isStarred: Boolean)
data class OfflineCandidate(val id: Long, val hasFull: Boolean)

@Dao
interface FeedDao {
    @Query("SELECT * FROM folders ORDER BY sortIndex, title COLLATE NOCASE") fun observeFolders(): Flow<List<FolderEntity>>
    @Query("SELECT * FROM feeds ORDER BY sortIndex, title COLLATE NOCASE") fun observeFeeds(): Flow<List<FeedEntity>>
    @Query("SELECT * FROM feeds") suspend fun allFeeds(): List<FeedEntity>
    @Query("SELECT * FROM folders ORDER BY sortIndex, title COLLATE NOCASE") suspend fun allFolders(): List<FolderEntity>
    @Upsert suspend fun upsertFolders(folders: List<FolderEntity>)
    @Upsert suspend fun upsertFeeds(feeds: List<FeedEntity>)
    @Query("DELETE FROM folders WHERE id NOT IN (:keep)") suspend fun deleteFoldersExcept(keep: List<String>)
    @Query("DELETE FROM feeds WHERE id NOT IN (:keep)") suspend fun deleteFeedsExcept(keep: List<String>)
    @Query("SELECT * FROM feeds WHERE id = :id") suspend fun feed(id: String): FeedEntity?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertFeeds(feeds: List<FeedEntity>)
    @Query("SELECT COALESCE(MAX(sortIndex) + 1, 0) FROM feeds") suspend fun nextFeedIndex(): Int
    @Query("SELECT COALESCE(MAX(sortIndex) + 1, 0) FROM folders") suspend fun nextFolderIndex(): Int
    @Query("UPDATE feeds SET title = :title, folderId = :folderId WHERE id = :id") suspend fun editFeed(id: String, title: String, folderId: String?)
    @Query("UPDATE feeds SET title = :title, siteUrl = :siteUrl WHERE id = :id") suspend fun setFeedInfo(id: String, title: String, siteUrl: String?)
    @Query("DELETE FROM feeds WHERE id = :id") suspend fun deleteFeed(id: String)
    @Query("DELETE FROM folders WHERE id NOT IN (SELECT folderId FROM feeds WHERE folderId IS NOT NULL)") suspend fun deleteEmptyFolders()
    @Query("UPDATE feeds SET localIcon = :icon WHERE id = :id") suspend fun setLocalIcon(id: String, icon: String)
}

@Dao
interface ArticleDao {
    @RawQuery suspend fun listItems(query: SupportSQLiteQuery): List<ArticleListItem>
    @RawQuery suspend fun ids(query: SupportSQLiteQuery): List<Long>
    @Query("SELECT feedId, COUNT(*) AS cnt FROM articles WHERE isRead = 0 GROUP BY feedId") fun observeUnreadCounts(): Flow<List<FeedCount>>
    @Query("SELECT feedId, COUNT(*) AS cnt FROM articles WHERE isRead = 0 GROUP BY feedId") suspend fun unreadCounts(): List<FeedCount>
    @Query("SELECT feedId, COUNT(*) AS cnt FROM articles WHERE isStarred = 1 GROUP BY feedId") fun observeStarredCounts(): Flow<List<FeedCount>>
    @Query("SELECT feedId, COUNT(*) AS cnt FROM articles WHERE isStarred = 1 GROUP BY feedId") suspend fun starredCounts(): List<FeedCount>
    @Query("SELECT feedId, COUNT(*) AS cnt FROM articles GROUP BY feedId") suspend fun allCounts(): List<FeedCount>
    @Query("SELECT COUNT(*) FROM articles WHERE isRead = 0 AND feedId IN (SELECT id FROM feeds)") fun observeUnreadTotal(): Flow<Int>
    @Query("SELECT a.id, a.feedId, COALESCE(f.title, '') AS feedTitle, a.title, a.author, a.url, a.publishedAt, a.readingMinutes, a.isRead, a.isStarred, c.html, c.fullHtml FROM articles a LEFT JOIN feeds f ON f.id = a.feedId LEFT JOIN article_content c ON c.articleId = a.id WHERE a.id = :id")
    suspend fun readerArticle(id: Long): ReaderArticle?
    @Query("SELECT id FROM articles WHERE feedId IN (:feedIds) AND (isRead = 0 OR isStarred = 1) ORDER BY publishedAt DESC") suspend fun offlineCandidateIds(feedIds: List<String>): List<Long>
    @Query("SELECT a.id, CASE WHEN c.fullHtml IS NOT NULL THEN 1 ELSE 0 END AS hasFull FROM articles a LEFT JOIN article_content c ON c.articleId = a.id WHERE a.feedId IN (:feedIds) AND (a.isRead = 0 OR a.isStarred = 1) ORDER BY a.publishedAt DESC") suspend fun offlineCandidates(feedIds: List<String>): List<OfflineCandidate>
    @Query("SELECT id, isRead, isStarred FROM articles WHERE id = :id") fun observeFlags(id: Long): Flow<ArticleFlags?>
    @Query("SELECT isRead FROM articles WHERE id = :id") suspend fun isRead(id: Long): Boolean?
    @Query("SELECT id, isRead, isStarred FROM articles") suspend fun allFlags(): List<ArticleFlags>
    @Query("SELECT id FROM articles") suspend fun allIds(): List<Long>
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertArticles(articles: List<ArticleEntity>)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertContents(contents: List<ArticleContentEntity>)
    @Query("UPDATE article_content SET fullHtml = :html WHERE articleId = :id") suspend fun setFullHtml(id: Long, html: String)
    @Query("UPDATE articles SET isRead = :read WHERE id IN (:ids)") suspend fun setRead(ids: List<Long>, read: Boolean)
    @Query("UPDATE articles SET isStarred = :starred WHERE id IN (:ids)") suspend fun setStarred(ids: List<Long>, starred: Boolean)
    @Query("DELETE FROM articles WHERE isRead = 1 AND isStarred = 0 AND publishedAt < :before") suspend fun deleteOldRead(before: Long): Int
    @Query("DELETE FROM articles WHERE feedId NOT IN (SELECT id FROM feeds)") suspend fun deleteOrphans(): Int
    @Query("DELETE FROM article_content WHERE articleId NOT IN (SELECT id FROM articles)") suspend fun deleteOrphanContent(): Int
    @Query("DELETE FROM articles") suspend fun clearArticles()
    @Query("DELETE FROM article_content") suspend fun clearContent()
}

@Dao
interface PendingDao {
    @Insert suspend fun insert(actions: List<PendingActionEntity>)
    @Query("SELECT * FROM pending_actions ORDER BY id") suspend fun all(): List<PendingActionEntity>
    @Query("SELECT DISTINCT articleId FROM pending_actions") suspend fun pendingArticleIds(): List<Long>
    @Query("DELETE FROM pending_actions WHERE id <= :maxId") suspend fun deleteUpTo(maxId: Long)
    @Query("DELETE FROM pending_actions") suspend fun clear()
}

@Dao
interface LocalDao {
    @Query("SELECT * FROM local_feed_state") suspend fun states(): List<LocalFeedState>
    @Query("SELECT * FROM local_feed_state WHERE feedId = :feedId") suspend fun state(feedId: String): LocalFeedState?
    @Upsert suspend fun upsertState(state: LocalFeedState)
    @Query("UPDATE local_feed_state SET checkedAt = :now, error = :error WHERE feedId = :feedId") suspend fun setError(feedId: String, now: Long, error: String)
    @Query("SELECT articleId FROM local_seen WHERE feedId = :feedId") suspend fun seenIds(feedId: String): List<Long>
    @Upsert suspend fun upsertSeen(rows: List<LocalSeen>)
    @Query("UPDATE local_seen SET lastSeenAt = :now WHERE feedId = :feedId AND lastSeenAt = :stamp") suspend fun touchSeen(feedId: String, stamp: Long, now: Long)
    @Query("DELETE FROM local_seen WHERE lastSeenAt < (SELECT s.seenStamp FROM local_feed_state s WHERE s.feedId = local_seen.feedId) - :marginMs AND articleId NOT IN (SELECT id FROM articles)")
    suspend fun pruneSeen(marginMs: Long): Int
    @Query("DELETE FROM local_seen WHERE feedId = :feedId") suspend fun deleteSeen(feedId: String)
    @Query("DELETE FROM local_feed_state WHERE feedId = :feedId") suspend fun deleteState(feedId: String)
}

@Database(
    entities = [FolderEntity::class, FeedEntity::class, ArticleEntity::class, ArticleContentEntity::class, PendingActionEntity::class, LocalFeedState::class, LocalSeen::class],
    version = 4, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)],
)
abstract class RunnelDatabase : RoomDatabase() {
    internal abstract fun rawFeedDao(): FeedDao
    internal abstract fun rawArticleDao(): ArticleDao
    fun feedDao(): FeedDao = rawFeedDao().also { onMutated() }
    fun articleDao(): ArticleDao = rawArticleDao().also { onMutated() }
    abstract fun pendingDao(): PendingDao
    abstract fun localDao(): LocalDao
    @Volatile var onMutated: () -> Unit = {}
    internal fun notifyMutated() = onMutated()

    companion object {
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf("BEFORE_UPDATE", "BEFORE_DELETE", "AFTER_UPDATE", "AFTER_INSERT").forEach { db.execSQL("DROP TRIGGER IF EXISTS `room_fts_content_sync_articles_fts_$it`") }
                db.execSQL("DROP TABLE IF EXISTS `articles_fts`")
                listOf("feedId_publishedAt", "isRead_publishedAt", "isStarred_publishedAt", "publishedAt").forEach { db.execSQL("DROP INDEX IF EXISTS `index_articles_$it`") }
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_isRead_publishedAt_id` ON `articles` (`isRead` ASC, `publishedAt` DESC, `id` DESC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_feedId_publishedAt_id` ON `articles` (`feedId` ASC, `publishedAt` DESC, `id` DESC)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_articles_isStarred_publishedAt_id` ON `articles` (`isStarred` ASC, `publishedAt` DESC, `id` DESC)")
            }
        }

        fun create(context: Context, name: String): RunnelDatabase = Room.databaseBuilder(context, RunnelDatabase::class.java, name)
            .addMigrations(MIGRATION_3_4).setQueryCoroutineContext(Dispatchers.IO).setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build()
    }
}

suspend fun <R> RunnelDatabase.inTransaction(block: suspend () -> R): R = useWriterConnection { it.immediateTransaction { block() } }.also { onMutated() }
