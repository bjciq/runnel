package io.github.xccxcxxc.runnel.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.xccxcxxc.runnel.sync.SyncProgress
import io.github.xccxcxxc.runnel.ui.theme.Runnel
import kotlin.math.roundToInt

/** 顶栏下方的实时同步进度条高度（30dp 文字区 + 2dp 细进度线）。 */
val SyncBannerHeight: Dp = 32.dp

/**
 * 把实时同步计数平滑追赶到最新值：
 * - 单条上报时零延迟落位；
 * - 整块快速返回（例如 0 → 20）时在极短时间内滚过中间数字，肉眼能看到在持续刷新；
 * - 切换阶段或新一轮同步时立刻重置，绝不往回跳。
 */
@Composable
fun rememberDisplayedCount(progress: SyncProgress): Int {
    val target = progress.current.coerceIn(0, progress.total.coerceAtLeast(0))
    val displayed = remember(progress.message, progress.total) { mutableIntStateOf(target) }
    LaunchedEffect(progress.message, progress.total, target) {
        val start = displayed.intValue
        if (target <= start) {
            if (target == 0) displayed.intValue = 0
            return@LaunchedEffect
        }
        val delta = target - start
        if (delta == 1) {
            displayed.intValue = target
            return@LaunchedEffect
        }
        val durationMs = (delta * 8).coerceIn(60, 180)
        val anim = Animatable(start.toFloat())
        anim.animateTo(
            targetValue = target.toFloat(),
            animationSpec = tween(durationMillis = durationMs, easing = LinearEasing),
        ) {
            val v = value.roundToInt()
            if (v > displayed.intValue) displayed.intValue = v
        }
        displayed.intValue = target
    }
    return displayed.intValue
}

/**
 * 贴在顶栏下方的实时同步进度条：左面转圈 + 当前阶段，右面等宽数字实时滚动（如 150/300），
 * 底部是一条 2dp 的细进度线（有总数时按比例推进，无总数时做流动扫光）。
 */
@Composable
fun SyncStatusStrip(
    progress: SyncProgress?,
    modifier: Modifier = Modifier,
) {
    var last by remember { mutableStateOf(progress) }
    if (progress != null) last = progress

    AnimatedVisibility(
        visible = progress != null,
        enter = expandVertically(expandFrom = Alignment.Top, animationSpec = tween(160)) + fadeIn(tween(140)),
        exit = shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = tween(180)) + fadeOut(tween(150)),
        modifier = modifier,
    ) {
        val current = last ?: return@AnimatedVisibility
        val displayed = rememberDisplayedCount(current)
        val colors = Runnel.colors
        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.bar)
                .testTag("sync_progress_bar"),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(30.dp)
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp,
                    color = colors.accent,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    current.message,
                    style = Runnel.type.footnote,
                    color = colors.secondaryLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (current.total > 0) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "$displayed/${current.total}",
                        style = Runnel.type.footnote.copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = colors.accent,
                        maxLines = 1,
                        modifier = Modifier.testTag("sync_progress_count"),
                    )
                }
            }
            SyncProgressTrack(
                fraction = if (current.total > 0) (displayed.toFloat() / current.total).coerceIn(0f, 1f) else null,
            )
        }
    }
}

@Composable
private fun SyncProgressTrack(fraction: Float?) {
    val colors = Runnel.colors
    if (fraction != null) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(2.dp)
                .drawBehind {
                    drawRect(colors.separator)
                    val w = size.width * fraction.coerceIn(0f, 1f)
                    if (w > 0f) drawRect(colors.accent, size = Size(w, size.height))
                },
        )
    } else {
        val transition = rememberInfiniteTransition(label = "syncSweep")
        val sweep by transition.animateFloat(
            initialValue = -0.35f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1050, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "syncSweepPos",
        )
        Box(
            Modifier
                .fillMaxWidth()
                .height(2.dp)
                .drawBehind {
                    drawRect(colors.separator)
                    val barW = size.width * 0.35f
                    val startX = (sweep * size.width).coerceAtLeast(0f)
                    val endX = (sweep * size.width + barW).coerceAtMost(size.width)
                    if (endX > startX) {
                        drawRect(colors.accent, topLeft = Offset(startX, 0f), size = Size(endX - startX, size.height))
                    }
                },
        )
    }
}
