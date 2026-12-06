package io.github.xccxcxxc.runnel.ui

import android.content.*
import android.widget.Toast
import androidx.core.net.toUri
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicReferenceArray

private val monthDay = DateTimeFormatter.ofPattern("M月d日")
private val fullDate = DateTimeFormatter.ofPattern("yyyy年M月d日")
private val fullDateTime = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm")
private val dayHeader = DateTimeFormatter.ofPattern("yyyy年M月d日 EEEE", Locale.CHINA)
private val hhmmTable = Array(1440) { "%02d:%02d".format(Locale.US, it / 60, it % 60) }

private class ClockSlot(val min: Long, val zone: ZoneId, val text: String)
private val clockSlots = AtomicReferenceArray<ClockSlot?>(512)

internal class DaySlot(val startMs: Long, val endMs: Long, val nowMin: Long, val zone: ZoneId, val label: String)
private val daySlots = AtomicReferenceArray<DaySlot?>(128)
@Volatile private var lastDaySlot: DaySlot? = null
@Volatile private var zoneTick = 0L
@Volatile private var cachedZone: ZoneId = ZoneId.systemDefault()

internal fun fastZone(): ZoneId {
    val now = System.nanoTime()
    if (now - zoneTick < 500_000_000L) return cachedZone
    return ZoneId.systemDefault().also { cachedZone = it; zoneTick = now }
}

fun relativeTime(ts: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = (now - ts) / 60_000
    return when {
        minutes < 1 -> "刚刚"
        minutes < 60 -> "$minutes 分钟"
        minutes < 1440 -> "${minutes / 60} 小时"
        else -> {
            val zone = ZoneId.systemDefault()
            val date = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
            val today = LocalDate.now(zone)
            val days = today.toEpochDay() - date.toEpochDay()
            when {
                days <= 1L -> "昨天"
                days < 7 -> "$days 天"
                date.year == today.year -> date.format(monthDay)
                else -> date.format(fullDate)
            }
        }
    }
}

fun fullTime(ts: Long): String = Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(fullDateTime)

fun syncedAgo(ts: Long, now: Long = System.currentTimeMillis()): String =
    if (ts <= 0) "尚未同步" else when (val m = (now - ts) / 60_000) {
        in Long.MIN_VALUE..0 -> "刚刚更新"
        in 1..59 -> "$m 分钟前更新"
        in 60..1439 -> "${m / 60} 小时前更新"
        else -> "${m / 1440} 天前更新"
    }

internal fun resolveDaySlot(ts: Long, nowMin: Long, zone: ZoneId, todayEpoch: Long): DaySlot {
    lastDaySlot?.let { if (ts >= it.startMs && ts < it.endMs && it.nowMin == nowMin && it.zone == zone) return it }
    val idx = (Math.floorDiv(ts, 86_400_000L).toInt() and 127)
    daySlots[idx]?.let { if (ts >= it.startMs && ts < it.endMs && it.nowMin == nowMin && it.zone == zone) { lastDaySlot = it; return it } }
    val date = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate()
    val startMs = date.atStartOfDay(zone).toInstant().toEpochMilli()
    val endMs = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val label = when (todayEpoch - date.toEpochDay()) { 0L -> "今天"; 1L -> "昨天"; else -> date.format(dayHeader) }
    return DaySlot(startMs, endMs, nowMin, zone, label).also { daySlots[idx] = it; lastDaySlot = it }
}

fun dayLabel(ts: Long): String {
    val zone = fastZone()
    val nowMin = System.currentTimeMillis() / 60_000L
    lastDaySlot?.let { if (ts >= it.startMs && ts < it.endMs && it.nowMin == nowMin && it.zone == zone) return it.label }
    return resolveDaySlot(ts, nowMin, zone, LocalDate.now(zone).toEpochDay()).label
}

fun clockTime(ts: Long): String {
    val min = Math.floorDiv(ts, 60_000L)
    val zone = fastZone()
    val idx = (min.toInt() xor (min ushr 16).toInt()) and 511
    clockSlots[idx]?.let { if (it.min == min && it.zone == zone) return it.text }
    val zdt = Instant.ofEpochMilli(ts).atZone(zone)
    return hhmmTable[zdt.hour * 60 + zdt.minute].also { clockSlots[idx] = ClockSlot(min, zone, it) }
}

object ArticleActions {
    fun share(context: Context, title: String, url: String?) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TEXT, listOfNotNull(title, url).joinToString("\n"))
        runCatching { context.startActivity(Intent.createChooser(send, null)) }
    }

    fun openInDefaultBrowser(context: Context, url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Toast.makeText(context, "没有可以打开链接的浏览器", Toast.LENGTH_SHORT).show() }
    }

    fun copyLink(context: Context, url: String) {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("link", url)) ?: return
        Toast.makeText(context, "已复制链接", Toast.LENGTH_SHORT).show()
    }
}
