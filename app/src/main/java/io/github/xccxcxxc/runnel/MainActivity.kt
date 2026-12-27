package io.github.xccxcxxc.runnel

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.*
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.*
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import io.github.xccxcxxc.runnel.content.*
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.data.db.RunnelDatabase
import io.github.xccxcxxc.runnel.perf.*
import io.github.xccxcxxc.runnel.sync.*
import io.github.xccxcxxc.runnel.sync.greader.*
import io.github.xccxcxxc.runnel.sync.local.*
import io.github.xccxcxxc.runnel.ui.components.*
import io.github.xccxcxxc.runnel.ui.home.*
import io.github.xccxcxxc.runnel.ui.list.*
import io.github.xccxcxxc.runnel.ui.login.*
import io.github.xccxcxxc.runnel.ui.nav.*
import io.github.xccxcxxc.runnel.ui.reader.*
import io.github.xccxcxxc.runnel.ui.settings.SettingsSheet
import io.github.xccxcxxc.runnel.ui.theme.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

const val BROWSER_UA = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"
val LocalAccount = staticCompositionLocalOf<AccountSession> { error("no account") }

class RunnelApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Graph.init(this)
        val graph = Graph.get()
        SingletonImageLoader.setSafe { ctx ->
            ImageLoader.Builder(ctx)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { graph.readerImages.httpClient })) }
                .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.25).build() }
                .diskCache(null)
                .build()
        }
        SyncWorker.cancelLegacy(this)
        graph.prefs.accounts.value.forEach { graph.scheduleBackgroundSync(it.id) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            if (Looper.myLooper() == Looper.getMainLooper()) WebViewPool.trimMemory()
            else Handler(Looper.getMainLooper()).post { WebViewPool.trimMemory() }
        }
    }
}

class AccountSession(graph: AppGraph, initial: Account) {
    val id: String = initial.id
    val type: AccountType = initial.type
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val account: StateFlow<Account> = graph.prefs.accounts.mapNotNull { list -> list.firstOrNull { it.id == id } }.stateIn(scope, SharingStarted.Eagerly, initial)
    val prefs: AccountPrefs = graph.prefs.accountPrefs(id)
    val db: RunnelDatabase = RunnelDatabase.create(graph.app, initial.dbName)
    val flags = FlagStore()
    private val localBackend: LocalBackend? = if (type == AccountType.LOCAL) LocalBackend(db, FeedFetcher(graph.http)) else null
    private val backend: AccountBackend = when {
        type.isGReader -> GReaderBackend(initial, db, prefs, graph.http, flags) { graph.prefs.authToken(id) }
        localBackend != null -> localBackend
        else -> DemoBackend(db)
    }
    val offlineImages = OfflineImages(db, prefs, { graph.readerImages }, scope)
    val sync = SyncEngine(db, prefs, backend, graph.http, scope, afterSync = { offlineImages.requestPrefetch() })
    val repo = ArticleRepository(db, graph.prefs, prefs, flags, sync, graph.fullText, scope)
    val canImportOpml: Boolean get() = localBackend != null

    suspend fun importOpml(entries: List<OpmlEntry>): Int = (localBackend?.import(entries) ?: 0).also { if (it > 0) sync.requestSyncAfterCurrent() }
    fun close() { scope.cancel(); db.close() }
}

class AppGraph(val app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val prefs = Prefs(app)
    val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { c -> c.request().let { r -> c.proceed(if (r.header("User-Agent") != null) r else r.newBuilder().header("User-Agent", BROWSER_UA).build()) } }
        .build()
    val fullText = FullTextFetcher(http)
    val readerImages by lazy { ReaderImageCache(http, app.cacheDir.resolve("reader-images")) }
    private val sessions = HashMap<String, AccountSession>()
    val accounts: StateFlow<List<Account>> get() = prefs.accounts

    fun session(id: String): AccountSession? = synchronized(sessions) {
        sessions[id] ?: prefs.account(id)?.let { AccountSession(this, it).also { s -> sessions[id] = s } }
    }

    fun startAccount(): Account? = prefs.lastAccountId?.let(prefs::account) ?: prefs.accounts.value.firstOrNull()

    @OptIn(ExperimentalCoroutinesApi::class)
    val anySyncing: Flow<Boolean> = prefs.accounts.flatMapLatest { list ->
        val states = list.mapNotNull { session(it.id)?.sync?.state }
        if (states.isEmpty()) flowOf(false) else combine(states) { all -> all.any { it is SyncState.Running } }
    }

    suspend fun addGReaderAccount(type: AccountType, server: String, username: String, password: String, onProgress: ((SyncProgress) -> Unit)? = null): Account {
        val base = GReaderApi.normalizeBase(type, server)
        val token = GReaderApi(http, base).login(username, password)
        val account = prefs.addAccount(type, base, username, token)
        val sync = session(account.id)!!.sync
        val job = onProgress?.let { cb -> scope.launch { sync.state.collect { s -> if (s is SyncState.Running) cb(s.progress) } } }
        try { sync.sync() } finally { job?.cancel() }
        scheduleBackgroundSync(account.id)
        return account
    }

    fun addLocalAccount(): Account = prefs.addAccount(AccountType.LOCAL, "", "").also { scheduleBackgroundSync(it.id) }

    suspend fun addDemoAccount(): Account {
        prefs.accounts.value.firstOrNull { it.type == AccountType.DEMO }?.let { return it }
        val account = prefs.addAccount(AccountType.DEMO, "", "demo")
        val s = session(account.id)!!
        withContext(Dispatchers.IO) { DemoData.populate(s.db) }
        s.prefs.lastSyncAt = System.currentTimeMillis()
        return account
    }

    fun removeAccount(id: String) {
        val account = prefs.account(id) ?: return
        SyncWorker.cancel(app, id)
        prefs.removeAccount(id)
        val session = synchronized(sessions) { sessions.remove(id) }
        session?.scope?.cancel()
        scope.launch(Dispatchers.IO) { delay(1_000); session?.close(); app.deleteDatabase(account.dbName) }
    }

    private var launchSynced = false
    private var inBackground = false

    fun scheduleBackgroundSync(id: String) {
        val account = prefs.account(id) ?: return
        if (account.type == AccountType.DEMO) { SyncWorker.cancel(app, id); return }
        val s = prefs.accountPrefs(id).settings.value
        SyncWorker.schedule(app, id, if (s.syncMode == SyncMode.BACKGROUND) normalizeSyncIntervalMinutes(s.syncIntervalMinutes) else 0)
    }

    fun onAppBackground() {
        inBackground = true
        val activeSessions = synchronized(sessions) { sessions.values.toList() }
        activeSessions.forEach { it.sync.cancelIconFill() }
    }

    fun onAppForeground(cooldownMs: Long = SyncEngine.FOREGROUND_SYNC_COOLDOWN_MS) {
        if (!inBackground) return
        inBackground = false
        for (a in prefs.accounts.value) {
            if (a.type == AccountType.DEMO) continue
            when (prefs.accountPrefs(a.id).settings.value.syncMode) {
                SyncMode.ON_START, SyncMode.BACKGROUND -> session(a.id)?.sync?.syncIfStale(cooldownMs)
                SyncMode.MANUAL -> Unit
            }
        }
    }

    fun syncOnAppStart(freshLaunch: Boolean = true) {
        if (!freshLaunch && launchSynced) return
        launchSynced = true
        inBackground = false
        for (a in prefs.accounts.value) {
            if (a.type == AccountType.DEMO) continue
            when (prefs.accountPrefs(a.id).settings.value.syncMode) {
                SyncMode.ON_START -> session(a.id)?.sync?.requestSync()
                SyncMode.BACKGROUND -> session(a.id)?.sync?.syncIfStale()
                SyncMode.MANUAL -> Unit
            }
        }
    }
}

object Graph {
    private lateinit var graph: AppGraph
    fun init(app: Application) { graph = AppGraph(app) }
    fun get(): AppGraph = graph
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        PerfMonitor.install(this)
        RefreshRate.apply(this, Graph.get().prefs.settings.value.maxRefreshRate)
        setContent { RunnelRoot(this, intent.getBooleanExtra(EXTRA_DEMO, false)) }
        Graph.get().syncOnAppStart(freshLaunch = savedInstanceState == null)
        window.decorView.post { WebViewPool.prewarm(this) }
    }

    override fun onStart() { super.onStart(); WebViewPool.onAppForeground(this); Graph.get().onAppForeground() }
    override fun onResume() { super.onResume(); PerfMonitor.setTracking(true) }
    override fun onPause() { PerfMonitor.setTracking(false); super.onPause() }
    override fun onStop() { WebViewPool.onAppBackground(); Graph.get().onAppBackground(); super.onStop() }

    companion object { const val EXTRA_DEMO = "runnel.demo" }
}

private sealed interface Sheet {
    data object Settings : Sheet
    data class AddFeed(val accountId: String) : Sheet
    data class EditFeed(val accountId: String, val feedId: String) : Sheet
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RunnelRoot(activity: MainActivity, autoDemo: Boolean) {
    val graph = Graph.get()
    val settings by graph.prefs.settings.collectAsStateWithLifecycle()
    SideEffect { Motion.speed = settings.animSpeed.factor }
    LaunchedEffect(settings.maxRefreshRate) { RefreshRate.apply(activity, settings.maxRefreshRate); PerfMonitor.updateRefreshRate(activity) }
    LaunchedEffect(Unit) { graph.anySyncing.collect { PerfMonitor.setSyncing(it) } }

    RunnelTheme(settings) {
        val scope = rememberCoroutineScope()
        val navigator = remember {
            val start = graph.startAccount()
            Navigator(if (start == null) listOf(Route.AddAccount) else listOf(Route.Accounts, Route.Home(start.id)), scope)
        }
        val sheet = remember { SheetState<Sheet>(scope) }
        val dark = Runnel.colors.isDark
        val view = LocalView.current
        SideEffect {
            WindowCompat.getInsetsController(activity.window, view).apply {
                isAppearanceLightStatusBars = !dark && !sheet.isOpen
                isAppearanceLightNavigationBars = !dark
            }
        }
        LaunchedEffect(navigator.top, sheet.content) {
            PerfMonitor.setScreen(when (sheet.content) { Sheet.Settings -> "Settings"; is Sheet.AddFeed, is Sheet.EditFeed -> "AddFeed"; null -> navigator.top.route.perfName })
        }
        fun opened(account: Account) = navigator.replaceAll(Route.Accounts, Route.Home(account.id))
        Box(
            Modifier.fillMaxSize().background(Runnel.colors.background)
                .drawBehind { if (sheet.progress > 0f) drawRect(Color.Black, alpha = sheet.progress) }
                .semantics { testTagsAsResourceId = true },
        ) {
            Box(Modifier.fillMaxSize().behindSheet(sheet)) {
                NavHost(navigator) { entry ->
                    val route = entry.route
                    val accountId = route.accountId
                    if (accountId == null) {
                        when (route) {
                            Route.AddAccount -> AddAccountScreen(autoDemo, navigator.stack.firstOrNull()?.route != Route.AddAccount, navigator::pop, { navigator.push(Route.Login(it)) }, ::opened)
                            is Route.Login -> LoginScreen(route.type, onBack = navigator::pop, onAdded = ::opened)
                            Route.Accounts -> AccountsScreen({ navigator.push(Route.Home(it)) }, { sheet.show(Sheet.Settings) }, { navigator.push(Route.AddAccount) })
                            else -> Unit
                        }
                        return@NavHost
                    }
                    val session = remember(accountId) { graph.session(accountId) } ?: return@NavHost
                    CompositionLocalProvider(LocalAccount provides session) {
                        when (route) {
                            is Route.Home -> HomeScreen(navigator::pop, { s, f, seq -> navigator.push(Route.Articles(accountId, s, f, seq)) }, { navigator.push(Route.Search(accountId)) }, { sheet.show(Sheet.AddFeed(accountId)) }, { sheet.show(Sheet.EditFeed(accountId, it)) })
                            is Route.Articles -> ArticleListScreen(route.source, route.filter, route.sequence, navigator::pop, { navigator.push(Route.Reader(accountId, it)) }, { s, f, seq -> navigator.replaceTop(Route.Articles(accountId, s, f, seq)) })
                            is Route.Reader -> ReaderScreen(route.session, onBack = navigator::pop)
                            is Route.Search -> SearchScreen(onBack = navigator::pop, onOpenArticle = { navigator.push(Route.Reader(accountId, it)) })
                            else -> Unit
                        }
                    }
                }
            }
            SheetHost(sheet) { kind ->
                when (kind) {
                    Sheet.Settings -> SettingsSheet(
                        onDone = sheet::dismiss,
                        onAddAccount = { sheet.dismiss(); navigator.push(Route.AddAccount) },
                        onRemoveAccount = { id ->
                            sheet.hideNow()
                            if (graph.accounts.value.none { it.id != id }) navigator.replaceAll(Route.AddAccount) else navigator.replaceAll(Route.Accounts)
                            graph.removeAccount(id)
                        },
                    )
                    is Sheet.AddFeed -> graph.session(kind.accountId)?.let { CompositionLocalProvider(LocalAccount provides it) { AddFeedSheet(sheet::dismiss) } }
                    is Sheet.EditFeed -> graph.session(kind.accountId)?.let { CompositionLocalProvider(LocalAccount provides it) { EditFeedSheet(kind.feedId, sheet::dismiss) } }
                }
            }
        }
    }
}
