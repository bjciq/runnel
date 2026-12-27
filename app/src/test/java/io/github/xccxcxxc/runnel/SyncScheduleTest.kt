package io.github.xccxcxxc.runnel

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.xccxcxxc.runnel.data.AccountPrefs
import io.github.xccxcxxc.runnel.data.AccountSettings
import io.github.xccxcxxc.runnel.data.SYNC_INTERVAL_OPTIONS
import io.github.xccxcxxc.runnel.data.Settings
import io.github.xccxcxxc.runnel.data.SyncMode
import io.github.xccxcxxc.runnel.data.normalizeSyncIntervalMinutes
import io.github.xccxcxxc.runnel.sync.SyncEngine
import io.github.xccxcxxc.runnel.sync.SyncWorker
import io.github.xccxcxxc.runnel.ui.settings.SettingsSheet
import io.github.xccxcxxc.runnel.ui.theme.RunnelTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 自动刷新策略与后台刷新间隔（1–6 小时）：打开时模式禁止后台定时调度，支持启动同步与切回前台 1 小时冷却同步。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@Config(sdk = [35])
class SyncScheduleTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val graph: AppGraph get() = Graph.get()

    @Before
    fun setUp() {
        org.robolectric.shadows.ShadowSystemProperties.override("debug.sqlite.wal.syncmode", "NORMAL")
        if (!WorkManager.isInitialized()) {
            val single = Executors.newSingleThreadExecutor()
            WorkManager.initialize(
                context,
                Configuration.Builder()
                    .setExecutor(single)
                    .setTaskExecutor(single)
                    .build(),
            )
        }
        graph.accounts.value.forEach { graph.removeAccount(it.id) }
    }

    @After
    fun tearDown() {
        graph.accounts.value.forEach { graph.removeAccount(it.id) }
        if (WorkManager.isInitialized()) {
            WorkManager.getInstance(context).cancelAllWork().result.get()
        }
    }

    private fun workInfos(accountId: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(SyncWorker.name(accountId)).get()

    @Test
    fun intervalOptionsAreOneToSixHoursAndLegacyValuesNormalize() {
        assertEquals(listOf(60, 120, 180, 240, 300, 360), SYNC_INTERVAL_OPTIONS)
        assertEquals(60, normalizeSyncIntervalMinutes(0))
        assertEquals(60, normalizeSyncIntervalMinutes(30))
        assertEquals(60, normalizeSyncIntervalMinutes(60))
        assertEquals(120, normalizeSyncIntervalMinutes(120))
        assertEquals(180, normalizeSyncIntervalMinutes(180))
        assertEquals(240, normalizeSyncIntervalMinutes(240))
        assertEquals(300, normalizeSyncIntervalMinutes(300))
        assertEquals(360, normalizeSyncIntervalMinutes(360))
        assertEquals(360, normalizeSyncIntervalMinutes(720))

        val sp = context.getSharedPreferences("test_acct_legacy_interval", Context.MODE_PRIVATE)
        sp.edit(commit = true) { clear(); putString("_json", """{"syncMode":"BACKGROUND","syncIntervalMinutes":30}""") }
        assertEquals(60, AccountPrefs.read(sp).syncIntervalMinutes)

        sp.edit(commit = true) { clear(); putString("syncMode", SyncMode.BACKGROUND.name); putInt("syncIntervalMinutes", 30) }
        assertEquals(60, AccountPrefs.read(sp).syncIntervalMinutes)
        context.deleteSharedPreferences("test_acct_legacy_interval")
    }

    @Test
    fun onStartAndManualModesCancelBackgroundWork() {
        val account = graph.addLocalAccount()
        val session = graph.session(account.id)!!

        // 默认后台刷新：1 小时
        val initial = workInfos(account.id).single()
        assertEquals(WorkInfo.State.ENQUEUED, initial.state)
        assertEquals(TimeUnit.HOURS.toMillis(1), initial.periodicityInfo?.repeatIntervalMillis)

        // 切到 5 小时
        session.prefs.update { it.copy(syncMode = SyncMode.BACKGROUND, syncIntervalMinutes = 300) }
        graph.scheduleBackgroundSync(account.id)
        val fiveHours = workInfos(account.id).single()
        assertEquals(WorkInfo.State.ENQUEUED, fiveHours.state)
        assertEquals(TimeUnit.HOURS.toMillis(5), fiveHours.periodicityInfo?.repeatIntervalMillis)

        // 切到“打开时”：彻底取消后台周期任务，且 Worker 守卫拒绝执行
        session.prefs.update { it.copy(syncMode = SyncMode.ON_START) }
        graph.scheduleBackgroundSync(account.id)
        assertTrue(workInfos(account.id).all { it.state == WorkInfo.State.CANCELLED })
        assertFalse(SyncWorker.shouldRunBackgroundSync(graph, account.id))

        // 切到“手动”：同样保持取消且拒绝后台执行
        session.prefs.update { it.copy(syncMode = SyncMode.MANUAL) }
        graph.scheduleBackgroundSync(account.id)
        assertTrue(workInfos(account.id).all { it.state == WorkInfo.State.CANCELLED })
        assertFalse(SyncWorker.shouldRunBackgroundSync(graph, account.id))

        // 切回“后台刷新”：允许执行并按间隔调度
        session.prefs.update { it.copy(syncMode = SyncMode.BACKGROUND, syncIntervalMinutes = 120) }
        graph.scheduleBackgroundSync(account.id)
        assertTrue(SyncWorker.shouldRunBackgroundSync(graph, account.id))
        assertEquals(TimeUnit.HOURS.toMillis(2), workInfos(account.id).single().periodicityInfo?.repeatIntervalMillis)
    }

    @Test
    fun syncOnAppStartRespectsModeAndOnlyRunsOnLaunch() {
        val onStartAcc = graph.addLocalAccount()
        val manualAcc = graph.addLocalAccount()
        val onStartSession = graph.session(onStartAcc.id)!!
        val manualSession = graph.session(manualAcc.id)!!

        onStartSession.prefs.update { it.copy(syncMode = SyncMode.ON_START) }
        manualSession.prefs.update { it.copy(syncMode = SyncMode.MANUAL) }
        graph.scheduleBackgroundSync(onStartAcc.id)
        graph.scheduleBackgroundSync(manualAcc.id)

        // 模拟刚在 1 分钟前同步过：打开时模式依然在真正启动时同步，手动模式不同步
        val before = System.currentTimeMillis() - 60_000L
        onStartSession.prefs.lastSyncAt = before
        manualSession.prefs.lastSyncAt = before

        graph.syncOnAppStart(freshLaunch = true)
        val deadline = System.currentTimeMillis() + 3_000L
        while (onStartSession.prefs.lastSyncAt == before && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue("打开时模式在 App 启动时应触发同步", onStartSession.prefs.lastSyncAt > before)
        assertEquals("手动模式不应自动同步", before, manualSession.prefs.lastSyncAt)

        // 非全新启动（配置重建等）不得再次触发
        val afterFirstLaunch = onStartSession.prefs.lastSyncAt
        Thread.sleep(30)
        graph.syncOnAppStart(freshLaunch = false)
        repeat(5) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(afterFirstLaunch, onStartSession.prefs.lastSyncAt)
    }

    @Test
    fun onAppForegroundRespectsOneHourCooldownAndMode() {
        val onStartAcc = graph.addLocalAccount()
        val bgAcc = graph.addLocalAccount()
        val manualAcc = graph.addLocalAccount()
        val onStartSession = graph.session(onStartAcc.id)!!
        val bgSession = graph.session(bgAcc.id)!!
        val manualSession = graph.session(manualAcc.id)!!

        onStartSession.prefs.update { it.copy(syncMode = SyncMode.ON_START) }
        bgSession.prefs.update { it.copy(syncMode = SyncMode.BACKGROUND) }
        manualSession.prefs.update { it.copy(syncMode = SyncMode.MANUAL) }

        // 距上次同步未满 1 小时：从后台切回前台不触发同步
        val recent = System.currentTimeMillis() - 30 * 60_000L
        onStartSession.prefs.lastSyncAt = recent
        bgSession.prefs.lastSyncAt = recent
        manualSession.prefs.lastSyncAt = recent

        graph.onAppBackground()
        graph.onAppForeground()
        repeat(5) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals("冷却时间内打开时模式不应重复同步", recent, onStartSession.prefs.lastSyncAt)
        assertEquals("冷却时间内后台模式不应重复同步", recent, bgSession.prefs.lastSyncAt)
        assertEquals("手动模式不应自动同步", recent, manualSession.prefs.lastSyncAt)

        // 距上次同步满 1 小时：打开时与后台模式在切回前台时自动同步，手动模式仍不同步
        val stale = System.currentTimeMillis() - SyncEngine.FOREGROUND_SYNC_COOLDOWN_MS - 1_000L
        onStartSession.prefs.lastSyncAt = stale
        bgSession.prefs.lastSyncAt = stale
        manualSession.prefs.lastSyncAt = stale

        // 未经过后台时直接调用 onAppForeground（如冷启动紧随的 onStart）不应重复触发
        graph.onAppForeground()
        repeat(3) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals("未退到后台时不应由 onAppForeground 触发", stale, onStartSession.prefs.lastSyncAt)

        // 退到后台再切回前台（含 Activity 重建后恢复）：超过 1 小时触发同步
        graph.onAppBackground()
        graph.syncOnAppStart(freshLaunch = false)
        graph.onAppForeground()
        val deadline = System.currentTimeMillis() + 3_000L
        while ((onStartSession.prefs.lastSyncAt == stale || bgSession.prefs.lastSyncAt == stale) && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue("超过 1 小时冷却后打开时模式切回前台应触发同步", onStartSession.prefs.lastSyncAt > stale)
        assertTrue("超过 1 小时冷却后后台模式切回前台应触发同步", bgSession.prefs.lastSyncAt > stale)
        assertEquals("手动模式切回前台仍不应自动同步", stale, manualSession.prefs.lastSyncAt)
    }

    @Test
    fun settingsSheetShowsOneToSixHourIntervalsAndDisablesBackgroundOnStartMode() {
        val account = graph.addLocalAccount()
        val session = graph.session(account.id)!!
        session.prefs.update { AccountSettings(syncMode = SyncMode.BACKGROUND, syncIntervalMinutes = 60) }
        graph.scheduleBackgroundSync(account.id)

        rule.setContent {
            RunnelTheme(Settings()) {
                SettingsSheet(onDone = {}, onAddAccount = {}, onRemoveAccount = {})
            }
        }

        // 进入本机账号设置页
        rule.onNodeWithText("本机").performClick()
        rule.waitForIdle()

        // 后台刷新下显示间隔，提供 1–6 小时（每小时一档），不再显示 30 分钟
        rule.onNodeWithText("后台同步间隔").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("30 分钟").assertDoesNotExist()
        for (h in 1..6) rule.onAllNodesWithText("$h 小时").onLast().assertExists()

        // 选择 4 小时
        rule.onAllNodesWithText("4 小时").onLast().performClick()
        rule.waitForIdle()
        assertEquals(240, session.prefs.settings.value.syncIntervalMinutes)
        assertEquals(TimeUnit.HOURS.toMillis(4), workInfos(account.id).single().periodicityInfo?.repeatIntervalMillis)

        // 改为“打开时”：隐藏后台间隔并取消后台任务
        rule.onNodeWithText("后台刷新").performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("打开时").onLast().performClick()
        rule.waitForIdle()
        assertEquals(SyncMode.ON_START, session.prefs.settings.value.syncMode)
        rule.onNodeWithText("后台同步间隔").assertDoesNotExist()
        assertTrue(workInfos(account.id).all { it.state == WorkInfo.State.CANCELLED })
    }
}
