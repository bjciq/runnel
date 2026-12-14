package io.github.xccxcxxc.runnel.data

import android.content.*
import android.security.keystore.*
import android.util.Base64
import androidx.collection.MutableLongIntMap
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.room.execSQL
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.xccxcxxc.runnel.content.FullTextFetcher
import io.github.xccxcxxc.runnel.data.db.*
import io.github.xccxcxxc.runnel.sync.SyncEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.*
import kotlinx.serialization.json.Json
import java.net.URI
import java.security.KeyStore
import java.text.Collator
import java.util.*
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class OpenLinks { DEFAULT_BROWSER, IN_APP }
enum class ArticleSort { NEWEST_FIRST, OLDEST_FIRST }
enum class GroupBy { DATE, FEED, NONE }
enum class ReaderView { DEFAULT, READABILITY }
enum class SyncMode { MANUAL, ON_START, BACKGROUND }
enum class SortSubs { ALPHA, FEEDS_FIRST, FOLDERS_FIRST, UNREAD }
enum class SwipeKind { NONE, TOGGLE_READ, TOGGLE_STAR, OPEN_BROWSER, SHARE, ACTION_SHEET }
enum class PullBottom { NONE, NEXT_FEED, MARK_ALL_READ }
enum class AnimSpeed(val factor: Float) { SLOW(0.7f), DEFAULT(1f), FAST(1.5f), FASTER(2.2f) }
enum class ReaderFont { DEFAULT, SERIF, MONO }
enum class AppFont { SANS, SERIF }
enum class ImagePreview { NONE, SMALL, MEDIUM, LARGE }
enum class FilterMode { STARRED, UNREAD, ALL }

enum class AccountType(val label: String) {
    FRESHRSS("FreshRSS"), MINIFLUX("Miniflux"), GREADER("Google Reader API"), LOCAL("本机"), DEMO("演示数据");
    val isGReader: Boolean get() = this == FRESHRSS || this == MINIFLUX || this == GREADER
}

@Immutable
data class Account(val id: String, val type: AccountType, val apiBase: String, val username: String, val description: String = "", val dbName: String) {
    val isRemote: Boolean get() = type.isGReader
    val host: String? get() = if (isRemote) runCatching { URI(apiBase).host }.getOrNull() else null
    val displayName: String get() = description.takeIf { it.isNotBlank() } ?: host ?: type.label
}

val KEEP_DAYS_OPTIONS = listOf(-1, 0, 1, 2, 3, 7, 14, 30)
val SYNC_INTERVAL_OPTIONS = listOf(60, 120, 180, 240, 300, 360)

fun normalizeSyncIntervalMinutes(minutes: Int): Int = when {
    minutes <= SYNC_INTERVAL_OPTIONS.first() -> SYNC_INTERVAL_OPTIONS.first()
    minutes >= SYNC_INTERVAL_OPTIONS.last() -> SYNC_INTERVAL_OPTIONS.last()
    else -> SYNC_INTERVAL_OPTIONS.minBy { kotlin.math.abs(it - minutes) }
}

@Immutable
@Serializable
data class Settings(
    val theme: ThemeMode = ThemeMode.SYSTEM, val autoHideBars: Boolean = true, val coloredLinks: Boolean = false,
    val highContrast: Boolean = false, val readerFont: ReaderFont = ReaderFont.DEFAULT, val useDefaultFontSize: Boolean = false,
    val readerFontSize: Int = 20, val readerLineSpacing: Float = 1.8f, val titleSystemFont: Boolean = false,
    val titleScale: Float = 1.5f, val titleBold: Boolean = true, val titleUppercase: Boolean = false, val titleCenter: Boolean = false,
    val swipeRight: SwipeKind = SwipeKind.TOGGLE_READ, val swipeLeft: SwipeKind = SwipeKind.TOGGLE_STAR,
    val pullBottom: PullBottom = PullBottom.MARK_ALL_READ, val pullToSwitch: Boolean = true,
    val animSpeed: AnimSpeed = AnimSpeed.DEFAULT, val animArticleSwitch: Boolean = true, val animListLoad: Boolean = true,
    val openLinks: OpenLinks = OpenLinks.DEFAULT_BROWSER, val oldestFirstUnread: Boolean = true, val oldestFirstAll: Boolean = false,
    val groupBy: GroupBy = GroupBy.DATE, val autoNextFeed: Boolean = false, val markAllAsk: Boolean = false,
    val markAllOpenNext: Boolean = false, val markAllButtonLeft: Boolean = false, val grayFavicons: Boolean = false,
    val appFont: AppFont = AppFont.SANS, val useSystemFontSize: Boolean = true, val appFontStep: Int = 2,
    val countStarred: Boolean = true, val countUnread: Boolean = true, val countAll: Boolean = true,
    val imagePreview: ImagePreview = ImagePreview.MEDIUM, val showFavicons: Boolean = true, val textPreview: Boolean = true,
    val iosFling: Boolean = true, val maxRefreshRate: Boolean = true, val listPrefetch: Boolean = true,
)

@Immutable
@Serializable
data class AccountSettings(
    val syncMode: SyncMode = SyncMode.BACKGROUND, val syncIntervalMinutes: Int = 60, val keepDays: Int = 30,
    val sortSubs: SortSubs = SortSubs.FOLDERS_FIRST, val readerView: ReaderView = ReaderView.DEFAULT,
    val readerViewFeeds: Set<String> = emptySet(), val offlineImageFeeds: Set<String> = emptySet(),
    val markReadOnOpen: Boolean = true, val markReadOnScroll: Boolean = false,
    val sourceSort: Map<String, ArticleSort> = emptyMap(), val sourceGroupBy: Map<String, GroupBy> = emptyMap(),
) {
    fun autoReaderView(feedId: String): Boolean = readerView == ReaderView.READABILITY || feedId in readerViewFeeds
    fun effectiveSort(source: ArticleSource, filter: FilterMode, global: Settings): ArticleSort = sourceSort[source.overrideKey] ?: when (filter) {
        FilterMode.UNREAD -> if (global.oldestFirstUnread) ArticleSort.OLDEST_FIRST else ArticleSort.NEWEST_FIRST
        FilterMode.STARRED, FilterMode.ALL -> if (global.oldestFirstAll) ArticleSort.OLDEST_FIRST else ArticleSort.NEWEST_FIRST
    }
    fun effectiveGroupBy(source: ArticleSource, global: Settings): GroupBy = sourceGroupBy[source.overrideKey] ?: global.groupBy
    fun hasListOverride(source: ArticleSource): Boolean = source.overrideKey in sourceSort || source.overrideKey in sourceGroupBy
    fun withSourceSort(source: ArticleSource, sort: ArticleSort?) = copy(sourceSort = if (sort == null) sourceSort - source.overrideKey else sourceSort + (source.overrideKey to sort))
    fun withSourceGroupBy(source: ArticleSource, groupBy: GroupBy?) = copy(sourceGroupBy = if (groupBy == null) sourceGroupBy - source.overrideKey else sourceGroupBy + (source.overrideKey to groupBy))
    fun clearListOverride(source: ArticleSource) = copy(sourceSort = sourceSort - source.overrideKey, sourceGroupBy = sourceGroupBy - source.overrideKey)
}

private val prefsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private const val JSON_KEY = "_json"
private inline fun <reified E : Enum<E>> SharedPreferences.enumOf(key: String, default: E): E =
    getString(key, null)?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

class AccountPrefs(private val sp: SharedPreferences) {
    private val _settings = MutableStateFlow(read(sp))
    val settings: StateFlow<AccountSettings> = _settings.asStateFlow()
    var lastSyncAt: Long get() = sp.getLong("lastSyncAt", 0L); set(value) = sp.edit { putLong("lastSyncAt", value) }
    var lastSyncServerSec: Long get() = sp.getLong("lastSyncServerSec", 0L); set(value) = sp.edit { putLong("lastSyncServerSec", value) }

    fun offlinePrefetchedKeys(): Set<String> = sp.getStringSet(OFFLINE_DONE_KEY, null)?.toSet().orEmpty()
    fun setOfflinePrefetchedKeys(keys: Set<String>) = sp.edit {
        if (keys.isEmpty()) remove(OFFLINE_DONE_KEY) else putStringSet(OFFLINE_DONE_KEY, HashSet(keys))
    }

    fun update(transform: (AccountSettings) -> AccountSettings) {
        val raw = transform(_settings.value)
        val s = raw.copy(syncIntervalMinutes = normalizeSyncIntervalMinutes(raw.syncIntervalMinutes))
        write(sp, s)
        _settings.value = s
    }

    companion object {
        private const val OFFLINE_DONE_KEY = "offlineDone"
        fun fileName(id: String) = "acct_$id"
        fun write(sp: SharedPreferences, s: AccountSettings, commit: Boolean = false) = sp.edit(commit = commit) { putString(JSON_KEY, prefsJson.encodeToString(s)) }

        fun read(sp: SharedPreferences): AccountSettings {
            sp.getString(JSON_KEY, null)?.let {
                runCatching {
                    val decoded = prefsJson.decodeFromString<AccountSettings>(it)
                    return decoded.copy(syncIntervalMinutes = normalizeSyncIntervalMinutes(decoded.syncIntervalMinutes))
                }
            }
            val d = AccountSettings()
            fun <E : Enum<E>> mapOfEnum(key: String, values: Array<E>): Map<String, E> =
                sp.getStringSet(key, null)?.mapNotNull { entry ->
                    val sep = entry.indexOf('\t')
                    if (sep <= 0) null else values.firstOrNull { it.name == entry.substring(0, sep) }?.let { entry.substring(sep + 1) to it }
                }?.filter { it.first.isNotEmpty() }?.toMap().orEmpty()
            return AccountSettings(
                syncMode = if (sp.contains("syncMode")) sp.enumOf("syncMode", d.syncMode) else if (sp.getInt("syncIntervalMinutes", d.syncIntervalMinutes) == 0) SyncMode.ON_START else SyncMode.BACKGROUND,
                syncIntervalMinutes = normalizeSyncIntervalMinutes(sp.getInt("syncIntervalMinutes", d.syncIntervalMinutes).takeIf { it > 0 } ?: d.syncIntervalMinutes),
                keepDays = sp.getInt("keepDays", d.keepDays).takeIf { it in KEEP_DAYS_OPTIONS } ?: d.keepDays,
                sortSubs = sp.enumOf("sortSubs", d.sortSubs), readerView = sp.enumOf("readerView", d.readerView),
                readerViewFeeds = sp.getStringSet("readerViewFeeds", null)?.toSet() ?: d.readerViewFeeds,
                offlineImageFeeds = sp.getStringSet("offlineImageFeeds", null)?.toSet() ?: d.offlineImageFeeds,
                markReadOnOpen = sp.getBoolean("markReadOnOpen", d.markReadOnOpen), markReadOnScroll = sp.getBoolean("markReadOnScroll", d.markReadOnScroll),
                sourceSort = mapOfEnum("sourceSort", ArticleSort.entries.toTypedArray()), sourceGroupBy = mapOfEnum("sourceGroupBy", GroupBy.entries.toTypedArray()),
            )
        }
    }
}

class Prefs(private val context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("runnel", Context.MODE_PRIVATE)
    private val acc: SharedPreferences = context.getSharedPreferences(ACCOUNT_FILE, Context.MODE_PRIVATE)
    private val cachedTokens = HashMap<String, String>()
    private val accountPrefs = HashMap<String, AccountPrefs>()
    var upgradedToMultiAccount = false; private set

    init { migrateLegacyAccount(); migrateToMultiAccount() }

    private val _accounts = MutableStateFlow(readAccounts())
    val accounts: StateFlow<List<Account>> = _accounts.asStateFlow()
    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()
    var lastAccountId: String? get() = acc.getString("last", null); set(value) = acc.edit { putString("last", value) }

    fun account(id: String): Account? = _accounts.value.firstOrNull { it.id == id }
    fun accountPrefs(id: String): AccountPrefs = synchronized(accountPrefs) { accountPrefs.getOrPut(id) { AccountPrefs(context.getSharedPreferences(AccountPrefs.fileName(id), Context.MODE_PRIVATE)) } }

    fun addAccount(type: AccountType, apiBase: String, username: String, authToken: String = ""): Account {
        val id = newId(); val account = Account(id, type, apiBase, username, dbName = "account-$id.db")
        val ids = _accounts.value.map { it.id } + id
        acc.edit(commit = true) {
            putString("$id.type", type.name); putString("$id.base", apiBase); putString("$id.user", username)
            putString("$id.desc", ""); putString("$id.db", account.dbName)
            putString("$id.token", if (authToken.isEmpty()) "" else SecretBox.encrypt(authToken))
            putString("ids", ids.joinToString(",")); putString("last", id)
        }
        synchronized(cachedTokens) { cachedTokens[id] = authToken }
        _accounts.value = _accounts.value + account
        return account
    }

    fun removeAccount(id: String) {
        val ids = _accounts.value.map { it.id } - id
        acc.edit(commit = true) {
            listOf("type", "base", "user", "desc", "db", "token").forEach { remove("$id.$it") }
            putString("ids", ids.joinToString(",")); if (acc.getString("last", null) == id) remove("last")
        }
        synchronized(cachedTokens) { cachedTokens.remove(id) }; synchronized(accountPrefs) { accountPrefs.remove(id) }
        context.deleteSharedPreferences(AccountPrefs.fileName(id))
        _accounts.value = _accounts.value.filter { it.id != id }
    }

    fun authToken(id: String): String {
        synchronized(cachedTokens) { cachedTokens[id]?.let { return it } }
        return (SecretBox.decrypt(acc.getString("$id.token", "") ?: "") ?: "").also { synchronized(cachedTokens) { cachedTokens[id] = it } }
    }

    fun setAccountDescription(id: String, text: String) {
        val clean = text.trim(); acc.edit { putString("$id.desc", clean) }
        _accounts.value = _accounts.value.map { if (it.id == id) it.copy(description = clean) else it }
    }

    private fun migrateLegacyAccount() {
        if (!sp.contains("acc_type")) return
        val token = sp.getString("acc_token", "") ?: ""
        acc.edit(commit = true) {
            putString("type", sp.getString("acc_type", null)); putString("base", sp.getString("acc_base", "") ?: "")
            putString("user", sp.getString("acc_user", "") ?: ""); putString("desc", sp.getString("acc_desc", "") ?: "")
            putString("token", runCatching { SecretBox.encrypt(token) }.getOrDefault(""))
        }
        sp.edit(commit = true) { listOf("acc_type", "acc_base", "acc_user", "acc_pass", "acc_token", "acc_desc").forEach(::remove) }
    }

    private fun migrateToMultiAccount() {
        if (acc.contains("ids")) return
        val type = acc.getString("type", null)?.let { runCatching { AccountType.valueOf(it) }.getOrNull() } ?: run { acc.edit(commit = true) { putString("ids", "") }; return }
        val id = newId(); val target = context.getSharedPreferences(AccountPrefs.fileName(id), Context.MODE_PRIVATE)
        AccountPrefs.write(target, AccountPrefs.read(sp), commit = true)
        target.edit(commit = true) { putLong("lastSyncAt", sp.getLong("lastSyncAt", 0L)); putLong("lastSyncServerSec", sp.getLong("lastSyncServerSec", 0L)) }
        acc.edit(commit = true) {
            putString("$id.type", type.name); putString("$id.base", acc.getString("base", "") ?: "")
            putString("$id.user", acc.getString("user", "") ?: ""); putString("$id.desc", acc.getString("desc", "") ?: "")
            putString("$id.db", LEGACY_DB); putString("$id.token", acc.getString("token", "") ?: "")
            listOf("type", "base", "user", "desc", "token").forEach(::remove); putString("ids", id); putString("last", id)
        }
        upgradedToMultiAccount = true
    }

    fun updateSettings(transform: (Settings) -> Settings) { val s = transform(_settings.value); sp.edit { putString(JSON_KEY, prefsJson.encodeToString(s)) }; _settings.value = s }

    private fun readAccounts(): List<Account> = (acc.getString("ids", "") ?: "").split(',').filter { it.isNotEmpty() }.mapNotNull { id ->
        val type = acc.getString("$id.type", null)?.let { runCatching { AccountType.valueOf(it) }.getOrNull() } ?: return@mapNotNull null
        Account(id, type, acc.getString("$id.base", "") ?: "", acc.getString("$id.user", "") ?: "", acc.getString("$id.desc", "") ?: "", acc.getString("$id.db", null) ?: "account-$id.db")
    }

    private fun readSettings(): Settings {
        sp.getString(JSON_KEY, null)?.let { runCatching { return prefsJson.decodeFromString<Settings>(it) } }
        val d = Settings(); fun b(k: String, v: Boolean) = sp.getBoolean(k, v)
        return Settings(
            theme = sp.enumOf("theme", d.theme), autoHideBars = b("autoHideBars", d.autoHideBars), coloredLinks = b("coloredLinks", d.coloredLinks), highContrast = b("highContrast", d.highContrast),
            readerFont = if (sp.contains("readerFont")) sp.enumOf("readerFont", d.readerFont) else if (b("readerSerif", false)) ReaderFont.SERIF else d.readerFont,
            useDefaultFontSize = b("useDefaultFontSize", d.useDefaultFontSize), readerFontSize = sp.getInt("readerFontSize", d.readerFontSize), readerLineSpacing = sp.getFloat("readerLineSpacing", d.readerLineSpacing),
            titleSystemFont = b("titleSystemFont", d.titleSystemFont), titleScale = sp.getFloat("titleScale", d.titleScale), titleBold = b("titleBold", d.titleBold), titleUppercase = b("titleUppercase", d.titleUppercase), titleCenter = b("titleCenter", d.titleCenter),
            openLinks = sp.enumOf("openLinks", d.openLinks), oldestFirstUnread = b("oldestFirstUnread", d.oldestFirstUnread), oldestFirstAll = b("oldestFirstAll", d.oldestFirstAll), groupBy = sp.enumOf("groupBy", d.groupBy),
            autoNextFeed = b("autoNextFeed", d.autoNextFeed), markAllAsk = b("markAllAsk", d.markAllAsk), markAllOpenNext = b("markAllOpenNext", d.markAllOpenNext), markAllButtonLeft = b("markAllButtonLeft", d.markAllButtonLeft),
            grayFavicons = b("grayFavicons", d.grayFavicons), appFont = sp.enumOf("appFont", d.appFont), useSystemFontSize = b("useSystemFontSize", d.useSystemFontSize), appFontStep = sp.getInt("appFontStep", d.appFontStep),
            countStarred = b("countStarred", d.countStarred), countUnread = b("countUnread", d.countUnread), countAll = b("countAll", d.countAll),
            imagePreview = sp.enumOf("imagePreview", d.imagePreview), showFavicons = b("showFavicons", d.showFavicons), textPreview = b("textPreview", d.textPreview),
            iosFling = b("iosFling", d.iosFling), maxRefreshRate = b("maxRefreshRate", d.maxRefreshRate), listPrefetch = b("listPrefetch", d.listPrefetch),
            swipeRight = sp.enumOf("swipeRight", d.swipeRight), swipeLeft = sp.enumOf("swipeLeft", d.swipeLeft),
            pullBottom = if (sp.contains("pullBottom")) sp.enumOf("pullBottom", d.pullBottom) else if (b("pullBottomMarkAll", true)) PullBottom.MARK_ALL_READ else PullBottom.NONE,
            pullToSwitch = b("pullToSwitch", d.pullToSwitch), animSpeed = sp.enumOf("animSpeed", d.animSpeed), animArticleSwitch = b("animArticleSwitch", d.animArticleSwitch), animListLoad = b("animListLoad", d.animListLoad),
        )
    }

    companion object {
        const val ACCOUNT_FILE = "account"; const val LEGACY_DB = "runnel.db"
        private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)
    }
}

object SecretBox {
    private const val ALIAS = "runnel-account"; private const val PREFIX = "v1:"; private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        }.generateKey()
    }

    @Synchronized fun encrypt(plain: String): String =
        if (plain.isEmpty()) "" else Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }.let { PREFIX + Base64.encodeToString(it.iv + it.doFinal(plain.toByteArray()), Base64.NO_WRAP) }

    @Synchronized fun decrypt(stored: String): String? =
        if (stored.isEmpty()) "" else if (!stored.startsWith(PREFIX)) null else runCatching {
            val b = Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
            String(Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }.doFinal(b, 12, b.size - 12))
        }.getOrNull()
}

@Immutable
sealed interface ArticleSource {
    val title: String; val overrideKey: String
    data object All : ArticleSource { override val title = "全部"; override val overrideKey = "all" }
    data class Folder(val id: String, override val title: String) : ArticleSource { override val overrideKey get() = "folder:$id" }
    data class Feed(val id: String, override val title: String, val iconUrl: String?) : ArticleSource { override val overrideKey get() = "feed:$id" }
}

class FlagStore {
    private var readVer by mutableIntStateOf(0)
    private var starVer by mutableIntStateOf(0)
    private var bits = MutableLongIntMap()
    private var hasUnreadOverride = false

    inner class FlagView(private val knownBit: Int, private val valueBit: Int, private val isStar: Boolean) {
        operator fun get(id: Long): Boolean? {
            if ((if (isStar) starVer else readVer) == 0) return null
            val b = bits.getOrDefault(id, 0)
            return if ((b and knownBit) != 0) (b and valueBit) != 0 else null
        }
        fun isEmpty(): Boolean {
            if ((if (isStar) starVer else readVer) == 0) return true
            var empty = true; bits.forEachValue { if ((it and knownBit) != 0) empty = false }; return empty
        }
    }

    val read = FlagView(1, 2, false); val starred = FlagView(4, 8, true)

    fun countUnread(items: List<ArticleListItem>): Int {
        val m = bits; var n = 0
        if (readVer == 0 || m.isEmpty()) { for (i in items.indices) if (!items[i].isRead) n++; return n }
        if (!hasUnreadOverride) { for (i in items.indices) { val it = items[i]; if (!it.isRead && (m.getOrDefault(it.id, 0) and 3) != 3) n++ }; return n }
        for (i in items.indices) { val it = items[i]; val b = m.getOrDefault(it.id, 0); if (!(if ((b and 1) != 0) (b and 2) != 0 else it.isRead)) n++ }
        return n
    }

    fun unreadIds(items: List<ArticleListItem>): List<Long> {
        val m = bits; val empty = readVer == 0 || m.isEmpty(); val out = ArrayList<Long>()
        for (i in items.indices) {
            val it = items[i]
            val isRead = if (empty) it.isRead else if (!hasUnreadOverride && it.isRead) true else m.getOrDefault(it.id, 0).let { b -> if ((b and 1) != 0) (b and 2) != 0 else it.isRead }
            if (!isRead) out.add(it.id)
        }
        return out
    }

    fun setRead(ids: Collection<Long>, value: Boolean) { if (!value && ids.isNotEmpty()) hasUnreadOverride = true; if (setBits(ids, 1, if (value) 2 else 0)) readVer++ }
    fun setStarred(ids: Collection<Long>, value: Boolean) { if (setBits(ids, 4, if (value) 8 else 0)) starVer++ }

    private fun setBits(ids: Collection<Long>, knownBit: Int, valueBits: Int): Boolean {
        if (ids.isEmpty()) return false
        val mark = knownBit or valueBits
        if (bits.isEmpty()) {
            val m = MutableLongIntMap(ids.size)
            if (ids is List<Long> && ids is RandomAccess) { for (i in ids.indices) m[ids[i]] = mark } else { for (id in ids) m[id] = mark }
            bits = m
        } else {
            val clearMask = (knownBit or (knownBit shl 1)).inv(); val m = bits
            if (ids is List<Long> && ids is RandomAccess) { for (i in ids.indices) { val id = ids[i]; m[id] = (m.getOrDefault(id, 0) and clearMask) or mark } }
            else { for (id in ids) m[id] = (m.getOrDefault(id, 0) and clearMask) or mark }
        }
        return true
    }

    fun clear() { if (!bits.isEmpty()) { bits.clear(); hasUnreadOverride = false; readVer++; starVer++ } }
}

@Immutable data class SourceSequence(val filter: FilterMode, val sortSubs: SortSubs, val ids: List<String>)
data class OrderedFolder(val folder: FolderEntity, val feeds: List<FeedEntity>, val count: Int)
data class OrderedSubs(val folders: List<OrderedFolder>, val loose: List<FeedEntity>, val feedsFirst: Boolean) {
    val orderedFeeds: List<FeedEntity> get() = if (feedsFirst) loose + folders.flatMap { it.feeds } else folders.flatMap { it.feeds } + loose
    val orderedFolders: List<FolderEntity> get() = folders.map { it.folder }
}

object FeedOrdering {
    fun order(folders: List<FolderEntity>, feeds: List<FeedEntity>, counts: Map<String, Int>, sortSubs: SortSubs, hideEmpty: Boolean = false, locale: Locale = Locale.getDefault()): OrderedSubs {
        val baseFolders = folders.sortedWith(compareBy({ it.sortIndex }, { it.title.lowercase(locale) }))
        val baseFeeds = feeds.sortedWith(compareBy({ it.sortIndex }, { it.title.lowercase(locale) }))
        val visible = if (hideEmpty) baseFeeds.filter { (counts[it.id] ?: 0) > 0 } else baseFeeds
        val byFolder = visible.groupBy { it.folderId }
        val folderIds = baseFolders.mapTo(HashSet()) { it.id }
        var orderedFolders = baseFolders.mapNotNull { f -> byFolder[f.id]?.takeIf { it.isNotEmpty() }?.let { OrderedFolder(f, it, it.sumOf { c -> counts[c.id] ?: 0 }) } }
        var orderedLoose = visible.filter { it.folderId == null || it.folderId !in folderIds }
        when (sortSubs) {
            SortSubs.ALPHA -> {
                val collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
                val cmp = Comparator<String> { a, b -> collator.compare(a, b).let { if (it != 0) it else a.lowercase(locale).compareTo(b.lowercase(locale)) } }
                orderedFolders = orderedFolders.map { it.copy(feeds = it.feeds.sortedWith(compareBy(cmp) { f -> f.title })) }.sortedWith(compareBy(cmp) { it.folder.title })
                orderedLoose = orderedLoose.sortedWith(compareBy(cmp) { it.title })
            }
            SortSubs.UNREAD -> {
                orderedFolders = orderedFolders.map { it.copy(feeds = it.feeds.sortedByDescending { counts[it.id] ?: 0 }) }.sortedByDescending { it.count }
                orderedLoose = orderedLoose.sortedByDescending { counts[it.id] ?: 0 }
            }
            SortSubs.FEEDS_FIRST, SortSubs.FOLDERS_FIRST -> Unit
        }
        return OrderedSubs(orderedFolders, orderedLoose, sortSubs == SortSubs.FEEDS_FIRST)
    }

    fun nextSource(
        current: ArticleSource, filter: FilterMode, folders: List<FolderEntity>, feeds: List<FeedEntity>,
        hasCounts: Map<String, Int>, sortCounts: Map<String, Int>, sortSubs: SortSubs, sequence: SourceSequence? = null, locale: Locale = Locale.getDefault(),
    ): ArticleSource? {
        val seq = sequence?.takeIf { it.filter == filter && it.sortSubs == sortSubs }
        fun <T> after(curId: String, items: List<T>, idOf: (T) -> String, ordered: () -> List<T>): List<T> =
            seq?.ids?.let { ids -> ids.indexOf(curId).takeIf { it >= 0 }?.let { idx -> ids.drop(idx + 1).mapNotNull(items.associateBy(idOf)::get) } }
                ?: ordered().let { all -> all.indexOfFirst { idOf(it) == curId }.let { if (it < 0) emptyList() else all.drop(it + 1) } }
        fun has(feedId: String) = (hasCounts[feedId] ?: 0) > 0
        return when (current) {
            is ArticleSource.Feed -> after(current.id, feeds, { it.id }, { order(folders, feeds, sortCounts, sortSubs, locale = locale).orderedFeeds })
                .firstOrNull { has(it.id) }?.let { ArticleSource.Feed(it.id, it.title, it.iconUrl ?: it.localIcon?.takeIf(String::isNotEmpty)) }
            is ArticleSource.Folder -> {
                val byFolder = feeds.groupBy { it.folderId }
                after(current.id, folders, { it.id }, { order(folders, feeds, sortCounts, sortSubs, locale = locale).orderedFolders })
                    .firstOrNull { byFolder[it.id].orEmpty().any { f -> has(f.id) } }?.let { ArticleSource.Folder(it.id, it.title) }
            }
            ArticleSource.All -> null
        }
    }
}

class ArticleRepository(
    private val db: RunnelDatabase, private val prefs: Prefs, private val accountPrefs: AccountPrefs,
    val flags: FlagStore, private val sync: SyncEngine, private val fullText: FullTextFetcher,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val feedDao = db.rawFeedDao(); private val articleDao = db.rawArticleDao()
    val folders = feedDao.observeFolders(); val feeds = feedDao.observeFeeds()

    private data class ListKey(val source: ArticleSource, val filter: FilterMode, val limit: Int)
    private class MetaCounts(val folders: List<FolderEntity>, val feeds: List<FeedEntity>, val all: Map<String, Int>, val unread: Map<String, Int>, val starred: Map<String, Int>)
    private val cacheLock = Any()
    private val listCache = object : LinkedHashMap<ListKey, List<ArticleListItem>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ListKey, List<ArticleListItem>>) = size > 64
    }
    private val readerCache = object : LinkedHashMap<Long, ReaderArticle>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ReaderArticle>) = size > 32
    }
    @Volatile private var metaCounts: MetaCounts? = null
    init { db.onMutated = { synchronized(cacheLock) { listCache.clear(); readerCache.clear(); metaCounts = null } } }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun counts(filter: Flow<FilterMode>): Flow<Map<String, Int>> = filter.flatMapLatest { mode ->
        if (mode == FilterMode.STARRED) articleDao.observeStarredCounts() else articleDao.observeUnreadCounts()
    }.map { list -> list.associate { it.feedId to it.cnt } }

    fun peekList(source: ArticleSource, filter: FilterMode, limit: Int = 5_000): List<ArticleListItem>? = synchronized(cacheLock) { listCache[ListKey(source, filter, limit)] }
    fun prewarmList(source: ArticleSource, filter: FilterMode) { if (peekList(source, filter) == null) scope.launch(Dispatchers.IO) { runCatching { loadList(source, filter) } } }

    suspend fun loadList(source: ArticleSource, filter: FilterMode, limit: Int = 5_000): List<ArticleListItem> {
        peekList(source, filter, limit)?.let { return it }
        return withContext(Dispatchers.IO) {
            peekList(source, filter, limit)?.let { return@withContext it }
            val (where, args) = where(source, filter)
            val rows = articleDao.listItems(SimpleSQLiteQuery("$LIST_SELECT WHERE $where ORDER BY a.publishedAt DESC, a.id DESC LIMIT $limit", args.toTypedArray()))
            if (rows.size < limit) synchronized(cacheLock) { listCache[ListKey(source, filter, limit)] = rows }
            rows
        }
    }

    suspend fun loadOrdered(source: ArticleSource, filter: FilterMode): List<ArticleListItem> {
        val list = loadList(source, filter); val acct = accountPrefs.settings.value; val global = prefs.settings.value
        val sorted = if (acct.effectiveSort(source, filter, global) == ArticleSort.OLDEST_FIRST) list.asReversed() else list
        return if (acct.effectiveGroupBy(source, global) == GroupBy.FEED) sorted.groupBy { it.feedId }.values.flatten() else sorted
    }

    private suspend fun ensureMeta(): MetaCounts = metaCounts ?: withContext(Dispatchers.IO) {
        metaCounts ?: MetaCounts(feedDao.allFolders(), feedDao.allFeeds(), articleDao.allCounts().associate { it.feedId to it.cnt }, articleDao.unreadCounts().associate { it.feedId to it.cnt }, articleDao.starredCounts().associate { it.feedId to it.cnt })
            .also { synchronized(cacheLock) { metaCounts = it } }
    }

    suspend fun nextSource(current: ArticleSource, filter: FilterMode, sequence: SourceSequence? = null): ArticleSource? {
        if (current is ArticleSource.All) return null
        val s = ensureMeta()
        val hasCounts = when (filter) { FilterMode.UNREAD -> s.unread; FilterMode.STARRED -> s.starred; FilterMode.ALL -> s.all }
        return FeedOrdering.nextSource(current, filter, s.folders, s.feeds, hasCounts, if (filter == FilterMode.ALL) s.unread else hasCounts, accountPrefs.settings.value.sortSubs, sequence)
    }

    suspend fun search(query: String, limit: Int = 300): List<ArticleListItem> = withContext(Dispatchers.IO) {
        val q = query.trim().ifEmpty { return@withContext emptyList() }
        val p = "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        articleDao.listItems(SimpleSQLiteQuery("$LIST_SELECT WHERE a.title LIKE ? ESCAPE '\\' OR a.summary LIKE ? ESCAPE '\\' ORDER BY a.publishedAt DESC LIMIT $limit", arrayOf(p, p)))
    }

    fun peekReader(id: Long): ReaderArticle? = synchronized(cacheLock) { readerCache[id] }
    fun prewarmReader(id: Long) { if (peekReader(id) == null) scope.launch(Dispatchers.IO) { runCatching { reader(id) } } }
    suspend fun reader(id: Long): ReaderArticle? = peekReader(id) ?: withContext(Dispatchers.IO) { articleDao.readerArticle(id)?.also { synchronized(cacheLock) { readerCache[id] = it } } }
    fun observeFlags(id: Long) = articleDao.observeFlags(id)

    suspend fun setRead(ids: List<Long>, read: Boolean) {
        if (ids.isEmpty()) return
        flags.setRead(ids, read); persistFlags(ids, "isRead", if (read) 1 else 0, if (read) PendingActionEntity.READ else PendingActionEntity.UNREAD)
    }

    suspend fun markReadIfUnread(id: Long) {
        flags.read[id]?.let { if (it) return }
        val read = peekReader(id)?.isRead ?: withContext(Dispatchers.IO) { articleDao.isRead(id) } ?: return
        if (read && flags.read[id] == null) return
        setRead(listOf(id), true)
    }

    suspend fun setStarred(id: Long, starred: Boolean) {
        flags.setStarred(listOf(id), starred); persistFlags(listOf(id), "isStarred", if (starred) 1 else 0, if (starred) PendingActionEntity.STAR else PendingActionEntity.UNSTAR)
    }

    suspend fun markAllRead(source: ArticleSource, before: Long): Int {
        val ids = peekList(source, FilterMode.UNREAD)?.mapNotNull { if (it.publishedAt <= before) it.id else null }
            ?: withContext(Dispatchers.IO) { val (where, args) = where(source, FilterMode.UNREAD); articleDao.ids(SimpleSQLiteQuery("SELECT a.id FROM articles a WHERE $where AND a.publishedAt <= ?", (args + before).toTypedArray())) }
        if (ids.isEmpty()) return 0
        flags.setRead(ids, true)
        var lo = Long.MAX_VALUE; var hi = Long.MIN_VALUE
        for (i in ids.indices) { val v = ids[i]; if (v < lo) lo = v; if (v > hi) hi = v }
        persistFlags(ids, "isRead", 1, PendingActionEntity.READ, if (hi - lo + 1L == ids.size.toLong()) lo to hi else null)
        return ids.size
    }

    suspend fun fetchFullText(article: ReaderArticle): String =
        fullText.fetch(article.url ?: error("文章没有原文链接")).also { html ->
            synchronized(cacheLock) { readerCache[article.id] = (readerCache[article.id] ?: article).copy(fullHtml = html) }
            withContext(Dispatchers.IO) { articleDao.setFullHtml(article.id, html) }
        }

    private suspend fun persistFlags(ids: List<Long>, column: String, bit: Int, action: Int, pkRange: Pair<Long, Long>? = null) {
        applyFlagCacheUpdate(ids, column, bit == 1)
        val remote = sync.queuesActions
        val range = pkRange ?: contiguousRange(ids)
        withContext(Dispatchers.IO) {
            db.useWriterConnection { conn ->
                conn.immediateTransaction {
                    if (range != null && !remote) {
                        val sql = if (column == "isRead") "UPDATE articles SET isRead = ? WHERE id BETWEEN ? AND ?" else "UPDATE articles SET isStarred = ? WHERE id BETWEEN ? AND ?"
                        usePrepared(sql) { st -> st.bindLong(1, bit.toLong()); st.bindLong(2, range.first); st.bindLong(3, range.second); st.step() }
                    } else {
                        val whereId = range?.let { (lo, hi) -> "id BETWEEN $lo AND $hi" }
                            ?: buildString(ids.size * 10 + 16) { append("id IN ("); for (i in ids.indices) { if (i > 0) append(','); append(ids[i]) }; append(')') }
                        execSQL("UPDATE articles SET $column = $bit WHERE $whereId")
                        if (remote) {
                            val now = System.currentTimeMillis()
                            execSQL(buildString(ids.size * 28 + 64) {
                                append("INSERT INTO pending_actions (articleId, action, createdAt) VALUES ")
                                for (i in ids.indices) { if (i > 0) append(','); append('(').append(ids[i]).append(',').append(action).append(',').append(now).append(')') }
                            })
                        }
                    }
                }
            }
        }
        if (remote) sync.scheduleFlush()
    }

    private fun applyFlagCacheUpdate(ids: List<Long>, column: String, flag: Boolean) = synchronized(cacheLock) {
        metaCounts = null
        val set = if (ids.size == 1) null else ids.toHashSet()
        val one = if (ids.size == 1) ids[0] else -1L
        fun has(id: Long) = if (set != null) id in set else id == one
        val it = listCache.entries.iterator()
        if (column == "isRead") {
            for (id in ids) readerCache[id]?.let { readerCache[id] = it.copy(isRead = flag) }
            while (it.hasNext()) {
                val e = it.next()
                when (e.key.filter) {
                    FilterMode.UNREAD -> if (!flag) it.remove() else if (e.value.any { a -> has(a.id) }) e.setValue(e.value.filter { a -> !has(a.id) })
                    else -> if (e.value.any { a -> has(a.id) && a.isRead != flag }) e.setValue(e.value.map { a -> if (has(a.id)) a.copy(isRead = flag) else a })
                }
            }
        } else {
            for (id in ids) readerCache[id]?.let { readerCache[id] = it.copy(isStarred = flag) }
            while (it.hasNext()) {
                val e = it.next()
                if (e.key.filter == FilterMode.STARRED) it.remove()
                else if (e.value.any { a -> has(a.id) && a.isStarred != flag }) e.setValue(e.value.map { a -> if (has(a.id)) a.copy(isStarred = flag) else a })
            }
        }
    }

    private fun contiguousRange(ids: List<Long>): Pair<Long, Long>? {
        if (ids.size < 2) return null
        val d = ids[1] - ids[0]; if (d != 1L && d != -1L) return null
        for (i in 2 until ids.size) if (ids[i] - ids[i - 1] != d) return null
        return if (d == 1L) ids.first() to ids.last() else ids.last() to ids.first()
    }

    private fun where(source: ArticleSource, filter: FilterMode): Pair<String, List<Any>> {
        val clauses = ArrayList<String>(2); val args = ArrayList<Any>(1)
        if (filter == FilterMode.UNREAD) clauses += "a.isRead = 0" else if (filter == FilterMode.STARRED) clauses += "a.isStarred = 1"
        when (source) {
            ArticleSource.All -> Unit
            is ArticleSource.Folder -> { clauses += "a.feedId IN (SELECT id FROM feeds WHERE folderId = ?)"; args += source.id }
            is ArticleSource.Feed -> { clauses += "a.feedId = ?"; args += source.id }
        }
        return clauses.joinToString(" AND ").ifEmpty { "1" } to args
    }

    companion object {
        private const val LIST_SELECT = "SELECT a.id, a.feedId, COALESCE(f.title, '') AS feedTitle, COALESCE(NULLIF(f.iconUrl, ''), NULLIF(f.localIcon, '')) AS feedIcon, f.siteUrl AS feedSite, a.title, a.summary, a.thumbUrl, a.publishedAt, a.readingMinutes, a.isRead, a.isStarred FROM articles a LEFT JOIN feeds f ON f.id = a.feedId"
    }
}
