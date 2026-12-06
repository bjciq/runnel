package io.github.xccxcxxc.runnel.perf

import android.app.Activity
import android.os.Build
import android.os.StrictMode
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import io.github.xccxcxxc.runnel.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object RefreshRate {
    fun apply(activity: Activity, useHighest: Boolean) {
        if (Build.VERSION.SDK_INT < 30) return
        val modes = activity.display?.supportedModes ?: return
        val target = (if (useHighest) modes.toList() else modes.filter { it.refreshRate <= 61f }).maxByOrNull { it.refreshRate }
        activity.window.attributes = activity.window.attributes.apply { preferredDisplayModeId = target?.modeId ?: 0 }
    }
}

object PerfMonitor {
    data class Stats(val total: Long, val janky: Long, val worstMs: Double, val refreshRate: Float) {
        val jankPercent: Double get() = if (total == 0L) 0.0 else janky * 100.0 / total
    }
    data class ScreenStats(var total: Long = 0, var janky: Long = 0, var worstNs: Long = 0)
    data class JankEvent(val timeMillis: Long, val screen: String, val action: String, val ms: Double)
    data class ClickEvent(
        val timeMillis: Long, val outcome: String, val itemId: Long, val rowIndex: Int, val title: String,
        val visibleRange: String, val scrolling: Boolean, val prefetch: Boolean, val readerId: Long? = null,
    )

    private val perScreen = ConcurrentHashMap<String, ScreenStats>()
    private val perAction = ConcurrentHashMap<String, ScreenStats>()
    private val recent = ArrayDeque<JankEvent>()
    private val clickEvents = ArrayDeque<ClickEvent>()
    private const val IDLE = "无操作"

    private var transition: String? = null
    private val scrolling = HashSet<Any>()
    private var syncing = false
    private var total = 0L; private var janky = 0L; private var worstNs = 0L
    private var refreshRate = 60f
    private var jankStats: JankStats? = null
    private var metricsState: PerformanceMetricsState.Holder? = null

    fun install(activity: Activity) {
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().detectActivityLeaks().penaltyLog().build())
        }
        updateRefreshRate(activity)
        metricsState = PerformanceMetricsState.getHolderForHierarchy(activity.window.decorView)
        jankStats = JankStats.createAndTrack(activity.window) { frame ->
            total++
            val screen = frame.states.firstOrNull { it.key == "screen" }?.value ?: "?"
            val action = frame.states.firstOrNull { it.key == "action" }?.value ?: IDLE
            for (st in arrayOf(perScreen.getOrPut(screen) { ScreenStats() }, perAction.getOrPut(action) { ScreenStats() })) {
                st.total++; if (frame.isJank) st.janky++; if (frame.frameDurationUiNanos > st.worstNs) st.worstNs = frame.frameDurationUiNanos
            }
            if (frame.isJank) {
                janky++
                val ms = frame.frameDurationUiNanos / 1_000_000.0
                synchronized(recent) { recent.addFirst(JankEvent(System.currentTimeMillis(), screen, action, ms)); if (recent.size > 12) recent.removeLast() }
                Log.i("RunnelPerf", "jank %.1fms screen=%s action=%s".format(ms, screen, action))
            }
            if (frame.frameDurationUiNanos > worstNs) worstNs = frame.frameDurationUiNanos
        }
    }

    fun setTracking(enabled: Boolean) { jankStats?.isTrackingEnabled = enabled }
    fun setScreen(name: String) { metricsState?.state?.putState("screen", name) }
    fun setTransition(kind: String?) { transition = kind; updateAction() }
    fun setScrolling(list: Any, isScrolling: Boolean) { if (if (isScrolling) scrolling.add(list) else scrolling.remove(list)) updateAction() }
    fun setSyncing(isSyncing: Boolean) { if (syncing != isSyncing) { syncing = isSyncing; updateAction() } }
    fun updateRefreshRate(activity: Activity) { refreshRate = ContextCompat.getDisplayOrDefault(activity).refreshRate }
    fun snapshot() = Stats(total, janky, worstNs / 1_000_000.0, refreshRate)

    private fun updateAction() {
        metricsState?.state?.putState("action", listOfNotNull(transition, "滚动".takeIf { scrolling.isNotEmpty() }, "同步".takeIf { syncing }).joinToString("+").ifEmpty { IDLE })
    }

    fun perScreenSnapshot(): List<Triple<String, ScreenStats, Double>> =
        perScreen.entries.sortedByDescending { it.value.total }.map { Triple(it.key, it.value.copy(), it.value.worstNs / 1_000_000.0) }

    fun perActionSnapshot(): List<Triple<String, ScreenStats, Double>> =
        perAction.entries.sortedWith(compareByDescending<Map.Entry<String, ScreenStats>> { it.value.janky }.thenByDescending { it.value.total })
            .map { Triple(it.key, it.value.copy(), it.value.worstNs / 1_000_000.0) }

    fun recentJanks(): List<JankEvent> = synchronized(recent) { recent.toList() }
    fun recentListClicks(): List<ClickEvent> = synchronized(clickEvents) { clickEvents.toList() }
    fun clearClickLog() = synchronized(clickEvents) { clickEvents.clear() }

    fun recordListClick(outcome: String, itemId: Long, rowIndex: Int, title: String, visibleRange: String, scrolling: Boolean, prefetch: Boolean) {
        val clean = title.replace('\n', ' ').trim().take(24)
        synchronized(clickEvents) {
            clickEvents.addFirst(ClickEvent(System.currentTimeMillis(), outcome, itemId, rowIndex, clean, visibleRange, scrolling, prefetch))
            if (clickEvents.size > 40) clickEvents.removeLast()
        }
        val msg = "$outcome id=$itemId row=$rowIndex scroll=$scrolling prefetch=$prefetch $visibleRange title=\"$clean\""
        if (outcome.startsWith("BLOCK")) Log.w("RunnelClick", msg) else Log.i("RunnelClick", msg)
    }

    fun recordReaderOpened(readerId: Long) {
        if (readerId < 0L) return
        var matched: ClickEvent? = null
        synchronized(clickEvents) {
            val idx = clickEvents.indexOfFirst { it.outcome == "OPEN" && it.readerId == null }
            if (idx >= 0) clickEvents[idx].copy(readerId = readerId).also { clickEvents[idx] = it; matched = it }
        }
        matched?.takeIf { it.itemId != readerId }?.let { Log.e("RunnelClick", "MISMATCH clickId=${it.itemId} readerId=$readerId row=${it.rowIndex}") }
    }

    fun formatClickLog(listPrefetch: Boolean, iosFling: Boolean): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val events = recentListClicks()
        return buildString {
            appendLine("Runnel ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("settings: listPrefetch=$listPrefetch iosFling=$iosFling refreshRate=${"%.0f".format(Locale.US, refreshRate)}Hz")
            appendLine("events (${events.size}, newest first):")
            for (e in events) {
                append(fmt.format(Date(e.timeMillis))).append(" [").append(e.outcome).append("] id=").append(e.itemId)
                if (e.readerId != null) append(" reader=").append(e.readerId).append(if (e.readerId != e.itemId) "(MISMATCH!)" else "")
                append(" row=").append(e.rowIndex).append(" scroll=").append(e.scrolling).append(" prefetch=").append(e.prefetch).append(' ').append(e.visibleRange).append(" title=\"").append(e.title).appendLine('"')
            }
        }
    }

    fun reset() { perScreen.clear(); perAction.clear(); synchronized(recent) { recent.clear() }; total = 0; janky = 0; worstNs = 0 }
}
