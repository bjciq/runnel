package io.github.xccxcxxc.runnel.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*
import coil3.compose.*
import coil3.network.HttpException
import coil3.request.ImageRequest
import io.github.xccxcxxc.runnel.data.FilterMode
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.sync.SyncProgress
import io.github.xccxcxxc.runnel.ui.nav.*
import io.github.xccxcxxc.runnel.ui.theme.*
import kotlinx.coroutines.*
import java.net.URI
import kotlin.math.*

val BarHeight: Dp = 44.dp
val ToolbarHeight: Dp = 48.dp
val LocalGrayIcons = staticCompositionLocalOf { false }
private val GrayColorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
private const val FILLER_KEY = "__bounce_filler"
private val SheetShape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp)
private val BehindShape = RoundedCornerShape(12.dp)
private val ThumbWidth = 38.dp; private val ThumbHeight = 24.dp; private val TrackHeight = 4.dp

@Composable
fun TopBar(title: String, collapse: State<Float>, modifier: Modifier = Modifier, navigation: @Composable (BoxScope.() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val colors = Runnel.colors
    Box(
        modifier.fillMaxWidth()
            .drawBehind { val c = collapse.value; drawRect(colors.bar, alpha = c); drawLine(colors.separator, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f, alpha = c) }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .windowInsetsPadding(WindowInsets.statusBars).height(BarHeight),
    ) {
        if (navigation != null) Box(Modifier.align(Alignment.CenterStart), content = navigation)
        Text(title, style = Runnel.type.headline, color = colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.Center).padding(horizontal = 88.dp).graphicsLayer { alpha = ((collapse.value - 0.6f) / 0.4f).coerceIn(0f, 1f) })
        Row(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically, content = actions)
    }
}

@Composable
fun BottomToolbar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    val colors = Runnel.colors
    Row(
        modifier.fillMaxWidth().drawBehind { drawRect(colors.bar); drawLine(colors.separator, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
            .windowInsetsPadding(WindowInsets.navigationBars).height(ToolbarHeight).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, content = content,
    )
}

@Composable
fun BarButton(icon: ImageVector, contentDescription: String?, modifier: Modifier = Modifier, tint: Color = Runnel.colors.icon, enabled: Boolean = true, iconSize: Dp = 24.dp, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }; val pressed by source.collectIsPressedAsState()
    Box(modifier.size(44.dp).clickable(source, indication = null, enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = contentDescription, tint = tint.copy(alpha = if (!enabled) 0.3f else if (pressed) 0.35f else 1f), modifier = Modifier.size(iconSize))
    }
}

@Composable
fun BarTextButton(text: String, modifier: Modifier = Modifier, color: Color = Runnel.colors.icon, style: TextStyle = Runnel.type.body, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }; val pressed by source.collectIsPressedAsState()
    Box(modifier.height(44.dp).clickable(source, indication = null, enabled = enabled, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        Text(text, style = style, color = color.copy(alpha = if (!enabled) 0.3f else if (pressed) 0.35f else 1f))
    }
}
@Composable fun Modifier.pressHighlight(onClick: () -> Unit): Modifier = pressHighlight(null, Unit, null, onClick)
@Composable fun Modifier.pressHighlight(onLongClick: (() -> Unit)?, onClick: () -> Unit): Modifier = pressHighlight(onLongClick, Unit, null, onClick)
@Composable fun Modifier.pressHighlight(onLongClick: (() -> Unit)?, key: Any?, onClick: () -> Unit): Modifier = pressHighlight(onLongClick, key, null, onClick)

@Composable
fun Modifier.pressHighlight(onLongClick: (() -> Unit)?, key: Any?, onPressStart: (() -> Unit)?, onClick: () -> Unit): Modifier {
    val source = remember(key) { MutableInteractionSource() }; val pressed by source.collectIsPressedAsState()
    val highlight = Runnel.colors.highlight; val currentOnPress = rememberUpdatedState(onPressStart)
    if (onLongClick == null) {
        val base = background(if (pressed) highlight else Color.Transparent)
        val downHook = if (onPressStart == null) base else base.pointerInput(key) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial); currentOnPress.value?.invoke() } }
        return downHook.clickable(source, indication = null, onClick = onClick)
    }
    val currentOnClick = remember(key) { mutableStateOf(onClick) }.apply { value = onClick }
    val currentOnLongClick = remember(key) { mutableStateOf(onLongClick) }.apply { value = onLongClick }
    val haptic = LocalHapticFeedback.current
    return background(if (pressed) highlight else Color.Transparent)
        .semantics(mergeDescendants = true) { this.onClick { currentOnClick.value(); true }; this.onLongClick { currentOnLongClick.value(); true } }
        .pointerInput(key, source) {
            detectTapGestures(
                onPress = { offset ->
                    currentOnPress.value?.invoke()
                    val press = PressInteraction.Press(offset)
                    coroutineScope {
                        val delayJob = launch { delay(100); source.emit(press) }
                        val released = tryAwaitRelease()
                        if (delayJob.isActive) { delayJob.cancel(); if (released) { source.emit(press); source.emit(PressInteraction.Release(press)) } }
                        else source.emit(if (released) PressInteraction.Release(press) else PressInteraction.Cancel(press))
                    }
                },
                onLongPress = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); currentOnLongClick.value() },
                onTap = { currentOnClick.value() },
            )
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LargeTitleList(
    title: String, listState: LazyListState, modifier: Modifier = Modifier, listModifier: Modifier = Modifier,
    overscrollEffect: OverscrollEffect? = rememberOverscrollEffect(), background: Color = Runnel.colors.background,
    subtitle: String? = null, subtitleColor: Color? = null, titleStyle: TextStyle? = null, contentStart: Dp = 20.dp,
    navigation: @Composable (BoxScope.() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {},
    bottomBar: (@Composable () -> Unit)? = null, refreshing: Boolean = false, syncProgress: SyncProgress? = null,
    onRefresh: (() -> Unit)? = null, overlay: @Composable BoxScope.() -> Unit = {}, titleExtra: (@Composable () -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val titleHeightPx = with(LocalDensity.current) { 50.dp.toPx() }
    val collapse = remember(listState) { derivedStateOf { if (listState.firstVisibleItemIndex > 0) 1f else (listState.firstVisibleItemScrollOffset / titleHeightPx).coerceIn(0f, 1f) } }
    LaunchedEffect(listState) { snapshotFlow { listState.isScrollInProgress }.collect { PerfMonitor.setScrolling(listState, it) } }
    DisposableEffect(listState) { onDispose { PerfMonitor.setScrolling(listState, false) } }
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomPad = maxOf(WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + (if (bottomBar != null) ToolbarHeight else 0.dp), WindowInsets.ime.asPaddingValues().calculateBottomPadding()) + 12.dp
    val fillerPx = remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo; val items = info.visibleItemsInfo.filter { it.key != FILLER_KEY }
            if (items.isEmpty() || items.first().index != 0 || items.size < info.totalItemsCount - 1) 0
            else (info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding - (items.last().offset + items.last().size - items.first().offset) + 1).coerceAtLeast(0)
        }
    }
    val hasSyncBanner = refreshing && syncProgress != null
    val bannerSpace by animateDpAsState(if (hasSyncBanner) 32.dp else 0.dp, tween(180), label = "syncBanner")

    Box(modifier.fillMaxSize().background(background)) {
        val list: @Composable () -> Unit = {
            LazyColumn(listModifier.fillMaxSize(), listState, PaddingValues(top = statusTop + BarHeight + bannerSpace, bottom = bottomPad), flingBehavior = listFling(), overscrollEffect = overscrollEffect) {
                item(key = "__large_title", contentType = "large_title") {
                    Column {
                        Column(Modifier.padding(start = contentStart, end = 16.dp, top = 2.dp, bottom = 10.dp)) {
                            Text(title, style = titleStyle ?: Runnel.type.largeTitle, color = Runnel.colors.label, maxLines = 2)
                            if (subtitle != null) Text(subtitle, style = Runnel.type.subhead, color = subtitleColor ?: Runnel.colors.secondaryLabel, maxLines = 1)
                        }
                        titleExtra?.invoke()
                    }
                }
                content()
                item(key = FILLER_KEY, contentType = FILLER_KEY) { Spacer(Modifier.fillMaxWidth().height(with(LocalDensity.current) { fillerPx.value.toDp() })) }
            }
        }
        if (onRefresh != null) {
            val state = rememberPullToRefreshState()
            PullToRefreshBox(refreshing, onRefresh, state = state, indicator = {
                if (!hasSyncBanner) PullToRefreshDefaults.Indicator(state = state, isRefreshing = refreshing, modifier = Modifier.align(Alignment.TopCenter).padding(top = statusTop + BarHeight), containerColor = Runnel.colors.cell, color = Runnel.colors.accent)
            }) { list() }
        } else list()
        TopBar(title, collapse, Modifier.align(Alignment.TopCenter), navigation, actions)
        SyncStatusStrip(if (hasSyncBanner) syncProgress else null, Modifier.align(Alignment.TopCenter).padding(top = statusTop + BarHeight))
        if (bottomBar != null) Box(Modifier.align(Alignment.BottomCenter)) { bottomBar() }
        overlay()
    }
}

@Composable
fun FilterBottomBar(current: FilterMode, onChange: (FilterMode) -> Unit, modifier: Modifier = Modifier, leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null) {
    val colors = Runnel.colors
    BottomToolbar(modifier) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { leading?.invoke() }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((mode, icon, label) in listOf(Triple(FilterMode.STARRED, RunnelIcons.Star, "星标"), Triple(FilterMode.UNREAD, RunnelIcons.Circle, "未读"), Triple(FilterMode.ALL, RunnelIcons.List, "全部"))) {
                val selected = mode == current
                Row(
                    Modifier.height(36.dp).clip(RoundedCornerShape(50)).background(if (selected) colors.highlight else Color.Transparent)
                        .clickable(remember { MutableInteractionSource() }, indication = null) { onChange(mode) }
                        .padding(horizontal = if (selected) 14.dp else 12.dp).testTag("filter_${mode.name.lowercase()}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, label, tint = colors.icon, modifier = Modifier.size(if (selected) 16.dp else 20.dp))
                    if (selected) { Spacer(Modifier.width(7.dp)); Text(label, style = Runnel.type.footnote, color = colors.icon) }
                }
            }
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { trailing?.invoke() }
    }
}

@Composable
fun FilterField(value: String, onValueChange: (String) -> Unit, onClear: () -> Unit, onSubmit: () -> Unit, focusPending: Boolean, onFocused: () -> Unit, modifier: Modifier = Modifier, placeholder: String = "筛选") {
    val colors = Runnel.colors; val focus = remember { FocusRequester() }
    LaunchedEffect(focusPending) { if (focusPending) { runCatching { focus.requestFocus() }; onFocused() } }
    Row(modifier.fillMaxWidth().height(36.dp).clip(RoundedCornerShape(10.dp)).background(colors.highlight).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(placeholder, style = Runnel.type.body, color = colors.tertiaryLabel, maxLines = 1)
            BasicTextField(
                value = value, onValueChange = onValueChange, singleLine = true,
                textStyle = Runnel.type.body.copy(color = colors.label), cursorBrush = SolidColor(colors.icon),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        }
        BarButton(RunnelIcons.Close, "清除", modifier = Modifier.size(36.dp), tint = colors.secondaryLabel, iconSize = 16.dp, onClick = onClear)
    }
}

@Composable
fun rememberDisplayedCount(progress: SyncProgress): Int {
    val target = progress.current.coerceIn(0, progress.total.coerceAtLeast(0))
    val displayed = remember(progress.message, progress.total) { mutableIntStateOf(target) }
    LaunchedEffect(progress.message, progress.total, target) {
        val start = displayed.intValue
        if (target <= start) { if (target == 0) displayed.intValue = 0; return@LaunchedEffect }
        val delta = target - start
        if (delta == 1) { displayed.intValue = target; return@LaunchedEffect }
        Animatable(start.toFloat()).animateTo(target.toFloat(), tween((delta * 8).coerceIn(60, 180), easing = LinearEasing)) {
            val v = value.roundToInt(); if (v > displayed.intValue) displayed.intValue = v
        }
        displayed.intValue = target
    }
    return displayed.intValue
}

@Composable
fun SyncStatusStrip(progress: SyncProgress?, modifier: Modifier = Modifier) {
    var last by remember { mutableStateOf(progress) }
    if (progress != null) last = progress
    AnimatedVisibility(progress != null, modifier, expandVertically(expandFrom = Alignment.Top, animationSpec = tween(160)) + fadeIn(tween(140)), shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = tween(180)) + fadeOut(tween(150))) {
        val current = last ?: return@AnimatedVisibility
        val displayed = rememberDisplayedCount(current); val colors = Runnel.colors
        Column(Modifier.fillMaxWidth().background(colors.bar).testTag("sync_progress_bar")) {
            Row(Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp, color = colors.accent); Spacer(Modifier.width(8.dp))
                Text(current.message, style = Runnel.type.footnote, color = colors.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (current.total > 0) { Spacer(Modifier.width(10.dp)); Text("$displayed/${current.total}", style = Runnel.type.tabularFootnote, color = colors.accent, maxLines = 1, modifier = Modifier.testTag("sync_progress_count")) }
            }
            if (current.total > 0) {
                val fraction = (displayed.toFloat() / current.total).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(2.dp).drawBehind { drawRect(colors.separator); val w = size.width * fraction; if (w > 0f) drawRect(colors.accent, size = Size(w, size.height)) })
            } else {
                val sweep by rememberInfiniteTransition(label = "syncSweep").animateFloat(-0.35f, 1.0f, infiniteRepeatable(tween(1050, easing = FastOutSlowInEasing), RepeatMode.Restart), label = "syncSweepPos")
                Box(Modifier.fillMaxWidth().height(2.dp).drawBehind {
                    drawRect(colors.separator); val s = (sweep * size.width).coerceAtLeast(0f); val e = (sweep * size.width + size.width * 0.35f).coerceAtMost(size.width)
                    if (e > s) drawRect(colors.accent, topLeft = Offset(s, 0f), size = Size(e - s, size.height))
                })
            }
        }
    }
}

private fun faviconOf(site: String?): String? = site?.takeIf(String::isNotBlank)?.let {
    runCatching { URI(it).let { u -> "${u.scheme}://${u.host}${if (u.port > 0) ":${u.port}" else ""}/favicon.ico" } }.getOrNull()
}

internal fun initialOf(title: String): String = title.trim().let { if (it.isEmpty()) "" else String(Character.toChars(it.codePointAt(0))).uppercase() }

internal object FeedIconFailures {
    private const val MAX_ENTRIES = 512
    private val failed = LinkedHashSet<String>()

    fun isFailed(url: String): Boolean = synchronized(failed) { url in failed }

    fun isPermanent(throwable: Throwable): Boolean =
        throwable is HttpException && throwable.response.code in 400..499 && throwable.response.code != 408 && throwable.response.code != 429

    fun recordIfPermanent(url: String, throwable: Throwable): Boolean {
        if (!isPermanent(throwable)) return false
        synchronized(failed) {
            failed.add(url)
            if (failed.size > MAX_ENTRIES) failed.iterator().let { it.next(); it.remove() }
        }
        return true
    }

    fun clear() = synchronized(failed) { failed.clear() }
}

@Composable
fun FeedIcon(title: String, url: String?, size: Dp = 16.dp, site: String? = null, modifier: Modifier = Modifier) {
    val colors = Runnel.colors
    val candidates = remember(url, site) { listOfNotNull(url?.takeIf(String::isNotBlank), faviconOf(site)).distinct().filterNot(FeedIconFailures::isFailed) }
    var index by remember(candidates) { mutableIntStateOf(0) }
    val gray = LocalGrayIcons.current
    Box(modifier.size(size).clip(RoundedCornerShape(size / 4.5f)).background(colors.highlight), contentAlignment = Alignment.Center) {
        val letterSize = with(LocalDensity.current) { (size * 0.58f).toSp() }
        Text(initialOf(title), color = colors.secondaryLabel, fontSize = letterSize, lineHeight = letterSize, fontWeight = FontWeight.SemiBold, maxLines = 1)
        candidates.getOrNull(index)?.let { current ->
            val px = with(LocalDensity.current) { size.roundToPx() }
            val ctx = LocalPlatformContext.current
            AsyncImage(
                remember(current, px) { ImageRequest.Builder(ctx).data(current).size(px * 2).build() },
                contentDescription = null, contentScale = ContentScale.Crop, colorFilter = if (gray) GrayColorFilter else null,
                onError = { err -> FeedIconFailures.recordIfPermanent(current, err.result.throwable); index++ },
                modifier = Modifier.fillMaxSize().background(colors.background),
            )
        }
    }
}

@Composable
fun Thumbnail(url: String, size: Dp, modifier: Modifier = Modifier) {
    val px = with(LocalDensity.current) { size.roundToPx() }; val ctx = LocalPlatformContext.current
    AsyncImage(remember(url, px) { ImageRequest.Builder(ctx).data(url).size(px).build() }, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.size(size).clip(RoundedCornerShape(5.dp)).background(Runnel.colors.highlight))
}

@Composable
fun GroupedSection(title: String? = null, footer: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        if (title != null) Text(title, style = Runnel.type.footnote, color = Runnel.colors.secondaryLabel, modifier = Modifier.padding(start = 16.dp, top = 22.dp, bottom = 7.dp)) else Box(Modifier.padding(top = 22.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(Runnel.colors.cell), content = content)
        if (footer != null) Text(footer, style = Runnel.type.footnote, color = Runnel.colors.secondaryLabel, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 7.dp))
    }
}

@Composable
fun GroupedRow(title: String, value: String? = null, titleColor: Color = Runnel.colors.label, valueColor: Color = Runnel.colors.secondaryLabel, centered: Boolean = false, onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.pressHighlight(onClick) else Modifier).heightIn(min = 46.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (centered) Arrangement.Center else Arrangement.SpaceBetween) {
        Text(title, style = Runnel.type.body, color = titleColor, modifier = Modifier.weight(1f, fill = false))
        if (value != null) Text(value, style = Runnel.type.body, color = valueColor, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp))
        trailing?.invoke()
    }
}

@Composable
fun <T> PickerRow(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }; val colors = Runnel.colors
    GroupedRow(title, value = options.firstOrNull { it.first == selected }?.second, onClick = { open = true }) {
        Box {
            Icon(RunnelIcons.ChevronDown, null, tint = colors.tertiaryLabel, modifier = Modifier.padding(start = 6.dp).size(16.dp))
            DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = colors.cell) {
                for ((value, label) in options) DropdownMenuItem(text = { Text(label, style = Runnel.type.body, color = if (value == selected) colors.accent else colors.label) }, onClick = { open = false; onSelect(value) })
            }
        }
    }
}

@Composable
fun SliderRow(title: String, value: Float, range: ClosedFloatingPointRange<Float>, steps: Int, display: String, enabled: Boolean = true, onChange: (Float) -> Unit) {
    val colors = Runnel.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Runnel.type.body, color = if (enabled) colors.label else colors.tertiaryLabel, modifier = Modifier.width(88.dp))
        IosSlider(value, onChange, range, steps, enabled, Modifier.weight(1f))
        Box(Modifier.padding(start = 12.dp).width(46.dp).height(26.dp).clip(RoundedCornerShape(6.dp)).background(if (enabled) colors.secondaryLabel else colors.separator), contentAlignment = Alignment.Center) {
            Text(display, style = Runnel.type.footnote.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1)
        }
    }
}

@Composable
private fun IosSlider(value: Float, onValueChange: (Float) -> Unit, range: ClosedFloatingPointRange<Float>, steps: Int, enabled: Boolean, modifier: Modifier = Modifier) {
    val colors = Runnel.colors; val span = range.endInclusive - range.start
    fun fractionOf(v: Float) = if (span == 0f) 0f else ((v - range.start) / span).coerceIn(0f, 1f)
    fun snap(f: Float) = if (steps > 0) (f * (steps + 1)).roundToInt().toFloat() / (steps + 1) else f
    fun valueAt(f: Float) = range.start + snap(f.coerceIn(0f, 1f)) * span
    val latestValue by rememberUpdatedState(value); val latestOnChange by rememberUpdatedState(onValueChange); val scope = rememberCoroutineScope()
    val settled = remember { Animatable(fractionOf(value)) }
    var dragging by remember { mutableStateOf(false) }; var dragFraction by remember { mutableFloatStateOf(0f) }; var widthPx by remember { mutableIntStateOf(0) }
    fun thumbFraction() = if (dragging) dragFraction else settled.value
    LaunchedEffect(value, range) { if (!dragging) settled.animateTo(fractionOf(value), Motion.ios(0.3f)) }

    Box(
        modifier.height(44.dp).onSizeChanged { widthPx = it.width }
            .semantics(mergeDescendants = true) { progressBarRangeInfo = ProgressBarRangeInfo(value, range, steps); if (enabled) setProgress { v -> latestOnChange(valueAt(fractionOf(v))); true } else disabled() }
            .pointerInput(enabled, range, steps) {
                if (!enabled) return@pointerInput
                val thumbW = ThumbWidth.toPx(); val grabSlack = 10.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(); SwipeBackGuard.claim(down.id)
                    try {
                        val track = (size.width - thumbW).coerceAtLeast(1f)
                        fun fractionAtX(x: Float) = ((x - thumbW / 2) / track).coerceIn(0f, 1f)
                        val thumbCenter = thumbW / 2 + thumbFraction() * track
                        var grab = 0f
                        val start = if (abs(down.position.x - thumbCenter) <= thumbW / 2 + grabSlack) { down.consume(); grab = down.position.x - thumbCenter; down }
                        else awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        if (start == null) {
                            val up = currentEvent.changes.firstOrNull { it.id == down.id }
                            if (up != null && up.changedToUp()) { up.consume(); latestOnChange(valueAt(fractionAtX(up.position.x))) }
                            return@awaitEachGesture
                        }
                        var lastStep = snap(fractionOf(latestValue))
                        fun moveTo(x: Float) { dragFraction = fractionAtX(x - grab); val step = snap(dragFraction); if (step != lastStep) { lastStep = step; latestOnChange(valueAt(step)) } }
                        dragFraction = thumbFraction(); dragging = true
                        try { moveTo(start.position.x); drag(start.id) { moveTo(it.position.x); it.consume() } }
                        finally { val from = dragFraction; scope.launch { settled.snapTo(from); dragging = false; settled.animateTo(fractionOf(latestValue), Motion.ios(0.3f)) } }
                    } finally { SwipeBackGuard.release(down.id) }
                }
            }
            .drawBehind { val h = TrackHeight.toPx(); val inset = ThumbWidth.toPx() / 2; drawRoundRect(if (enabled) colors.secondaryLabel else colors.separator, topLeft = Offset(inset, (size.height - h) / 2), size = Size(size.width - inset * 2, h), cornerRadius = CornerRadius(h / 2)) },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.offset { IntOffset(((widthPx - ThumbWidth.roundToPx()) * thumbFraction()).roundToInt(), 0) }.size(ThumbWidth, ThumbHeight).shadow(if (enabled) 3.dp else 1.dp, CircleShape).background(Color.White, CircleShape))
    }
}

@Composable
fun <T> SquareToggleGroup(options: List<T>, selected: T, onSelect: (T) -> Unit, label: @Composable (T, Boolean) -> Unit) {
    val colors = Runnel.colors
    Row(Modifier.clip(RoundedCornerShape(7.dp))) {
        for (o in options) {
            val on = o == selected
            Box(Modifier.size(width = 48.dp, height = 34.dp).background(if (on) colors.secondaryLabel else colors.highlight).clickable(remember { MutableInteractionSource() }, indication = null) { onSelect(o) }, contentAlignment = Alignment.Center) { label(o, on) }
        }
    }
}

@Composable fun NavRow(title: String, value: String? = null, onClick: () -> Unit) = GroupedRow(title, value = value, onClick = onClick) { Icon(RunnelIcons.ChevronRight, null, tint = Runnel.colors.tertiaryLabel, modifier = Modifier.padding(start = 6.dp).size(16.dp)) }
@Composable fun CheckRow(title: String, checked: Boolean, onClick: () -> Unit) = GroupedRow(title, onClick = onClick) { if (checked) Icon(RunnelIcons.Check, "已选", tint = Runnel.colors.accent, modifier = Modifier.size(20.dp)) }
@Composable fun SwitchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) = GroupedRow(title, onClick = { onChange(!checked) }) {
    Switch(checked = checked, onCheckedChange = onChange, colors = SwitchDefaults.colors(checkedTrackColor = Runnel.colors.accent, checkedThumbColor = Color.White, checkedBorderColor = Color.Transparent, uncheckedTrackColor = Runnel.colors.highlight, uncheckedThumbColor = Color.White, uncheckedBorderColor = Color.Transparent))
}
@Composable fun RowDivider() = Box(Modifier.fillMaxWidth().padding(start = 16.dp).height(0.5.dp).background(Runnel.colors.separator))

@Composable
fun InputRow(
    value: String, onChange: (String) -> Unit, placeholder: String = "", label: String? = null,
    keyboard: KeyboardType = KeyboardType.Text, imeAction: ImeAction = ImeAction.Done, secret: Boolean = false,
    enabled: Boolean = true, focusRequester: FocusRequester? = null, tag: String? = null, onDone: (() -> Unit)? = null,
) {
    val colors = Runnel.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (label != null) Text(label, style = Runnel.type.body, color = colors.label, modifier = Modifier.width(72.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, style = Runnel.type.body, color = colors.tertiaryLabel)
            BasicTextField(
                value, onChange, Modifier.fillMaxWidth().then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier).then(if (tag != null) Modifier.testTag(tag) else Modifier),
                enabled = enabled, singleLine = true, textStyle = Runnel.type.body.copy(color = colors.label), cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = imeAction, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            )
        }
    }
}

@Composable
fun ConfirmDialog(title: String, text: String, confirmLabel: String, destructive: Boolean = false, dismissLabel: String = "取消", onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val colors = Runnel.colors
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) }, confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel, color = if (destructive) colors.destructive else colors.accent) } }, dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel, color = colors.icon) } }, containerColor = colors.cell)
}

@Stable
class SheetState<T : Any>(private val scope: CoroutineScope) {
    var content by mutableStateOf<T?>(null); private set
    var isOpen by mutableStateOf(false); private set
    var progress by mutableFloatStateOf(0f); private set
    internal var heightPx = 1f
    private var dragged = false; private var job: Job? = null

    fun show(what: T) {
        if (isOpen) return
        job?.cancel(); content = what; isOpen = true
        job = scope.launch { withFrameNanos { }; withFrameNanos { }; animate(progress, 1f, animationSpec = Motion.sheet) { v, _ -> progress = v } }
    }

    fun dismiss(velocity: Float = 0f) {
        if (!isOpen) return
        isOpen = false; dragged = false
        animateTo(0f, velocity, if (velocity == 0f) Motion.sheet else Motion.sheetRelease) { content = null }
    }

    fun hideNow() { job?.cancel(); isOpen = false; dragged = false; progress = 0f; content = null }

    internal fun drag(dy: Float): Float {
        if (!isOpen || dy == 0f || (dy < 0f && !dragged)) return 0f
        job?.cancel(); val old = progress; progress = (old - dy / heightPx).coerceIn(0f, 1f)
        if (progress < 1f) dragged = true
        return (old - progress) * heightPx
    }

    internal fun release(velocityY: Float) {
        if (!dragged || !isOpen) return
        dragged = false; val v = velocityY / heightPx
        if (v > 1.2f || (progress < 0.65f && v > -0.3f)) dismiss(-v) else animateTo(1f, -v, Motion.sheetRelease) {}
    }

    private fun animateTo(target: Float, velocity: Float, spec: SpringSpec<Float>, then: () -> Unit) {
        job?.cancel(); job = scope.launch { animate(progress, target, initialVelocity = velocity, animationSpec = spec) { v, _ -> progress = v }; then() }
    }

    internal val nestedScroll = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource) = if (source == NestedScrollSource.UserInput && available.y < 0f) Offset(0f, drag(available.y)) else Offset.Zero
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = if (source == NestedScrollSource.UserInput && available.y > 0f) Offset(0f, drag(available.y)) else Offset.Zero
        override suspend fun onPreFling(available: Velocity) = if (!dragged) Velocity.Zero else { release(available.y); available }
    }
}

fun Modifier.behindSheet(state: SheetState<*>): Modifier = graphicsLayer {
    val p = state.progress; val s = 1f - (1f - Motion.SHEET_BEHIND_SCALE) * p
    scaleX = s; scaleY = s; shape = BehindShape; clip = p > 0f
}

@Composable
fun <T : Any> SheetHost(state: SheetState<T>, content: @Composable (T) -> Unit) {
    val what = state.content ?: return
    BackHandler(enabled = state.isOpen) { state.dismiss() }
    val topGap = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 10.dp
    Box(
        Modifier.fillMaxSize().pointerInput(state) {
            val tracker = VelocityTracker(); var y = 0f
            detectVerticalDragGestures(onDragStart = { tracker.resetTracking(); y = 0f }, onDragEnd = { state.release(tracker.calculateVelocity().y) }, onDragCancel = { state.release(0f) }) { change, dy ->
                change.consume(); y += dy; tracker.addPosition(change.uptimeMillis, Offset(0f, y)); state.drag(dy)
            }
        },
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = state.progress }.background(Color.Black.copy(alpha = 0.3f)).pointerInput(state) { detectTapGestures { state.dismiss() } })
        Box(
            Modifier.fillMaxSize().padding(top = topGap).onSizeChanged { state.heightPx = it.height.toFloat().coerceAtLeast(1f) }
                .graphicsLayer { translationY = (1f - state.progress) * size.height; shape = SheetShape; clip = true }
                .background(Runnel.colors.groupedBackground).nestedScroll(state.nestedScroll)
                .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } },
        ) { content(what) }
    }
}

@Stable
class SheetPages<P : Any>(root: P, private val scope: CoroutineScope) {
    val stack = mutableStateListOf(root)
    var progress by mutableFloatStateOf(1f); private set
    var transitioning by mutableStateOf(false); private set
    internal var widthPx = 1f
    val canPop: Boolean get() = stack.size > 1
    private var job: Job? = null

    fun push(page: P) {
        if (transitioning) return
        transitioning = true; progress = 0f; stack += page
        job = scope.launch { withFrameNanos { }; animate(0f, 1f, animationSpec = Motion.navigation) { v, _ -> progress = v }; transitioning = false }
    }

    fun pop() {
        if (stack.size <= 1 || transitioning) return
        transitioning = true
        job = scope.launch { animate(progress, 0f, animationSpec = Motion.navigation) { v, _ -> progress = v }; removeTop() }
    }

    internal fun beginDrag(): Boolean { if (stack.size <= 1 || transitioning) return false; transitioning = true; return true }
    internal fun drag(dxPx: Float) { progress = (progress - dxPx / widthPx).coerceIn(0f, 1f) }
    internal fun endDrag(velocityX: Float) {
        val v = velocityX / widthPx; val commit = v > 0.8f || (progress < 0.55f && v > -0.3f)
        job = scope.launch {
            if (commit) { animate(progress, 0f, initialVelocity = -v.coerceAtLeast(0f), animationSpec = Motion.navigationRelease) { p, _ -> progress = p }; removeTop() }
            else { animate(progress, 1f, animationSpec = Motion.navigationRelease) { p, _ -> progress = p }; transitioning = false }
        }
    }
    private fun removeTop() { stack.removeAt(stack.lastIndex); progress = 1f; transitioning = false }
}

@Composable
fun <P : Any> SheetPageHost(pages: SheetPages<P>, content: @Composable (P) -> Unit) {
    BackHandler(enabled = pages.canPop) { pages.pop() }
    val background = Runnel.colors.groupedBackground
    Box(
        Modifier.fillMaxSize().clipToBounds().onSizeChanged { pages.widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .horizontalSwipeBack(key = pages, canStart = { pages.canPop && pages.beginDrag() }, onDrag = { _, dx, _ -> pages.drag(dx) }, onEnd = { vx, _ -> pages.endDrag(vx) }),
    ) {
        val stack = pages.stack; val top = stack.last()
        for (page in stack.takeLast(2)) key(page) {
            val isTop = page == top
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    val p = pages.progress
                    if (isTop) translationX = (1f - p) * size.width else { translationX = -0.3f * p * size.width; alpha = if (p >= 0.999f && !pages.transitioning) 0f else 1f }
                }.background(background).then(if (isTop) Modifier.pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } } else Modifier),
            ) { content(page) }
        }
    }
}

@Composable
fun SheetPage(title: String, subtitle: String? = null, leading: @Composable RowScope.() -> Unit = {}, trailing: @Composable RowScope.() -> Unit = {}, listState: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) {
    val colors = Runnel.colors; val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(56.dp).drawBehind { if (listState.canScrollBackward) drawLine(colors.separator, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f) }) {
            Row(Modifier.align(Alignment.CenterStart).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically, content = leading)
            Column(Modifier.align(Alignment.Center).padding(horizontal = 88.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = Runnel.type.headline, color = colors.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) Text(subtitle, style = Runnel.type.caption, color = colors.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically, content = trailing)
        }
        LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().weight(1f).imePadding(), contentPadding = PaddingValues(bottom = navBottom + 24.dp), flingBehavior = listFling(), content = content)
    }
}

class ContextMenuItem(val label: String, val icon: ImageVector, val onClick: () -> Unit)

@Composable
fun ContextMenuOverlay(anchorTop: Int, groups: List<List<ContextMenuItem>>, onClosed: () -> Unit, preview: @Composable () -> Unit) {
    val colors = Runnel.colors; val progress = remember { Animatable(0f) }; var closing by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { progress.animateTo(1f, Motion.ios(0.42f, 0.78f)) }
    fun close() { if (closing) return; closing = true; scope.launch { progress.animateTo(0f, Motion.ios(0.32f)); onClosed() } }
    BackHandler(onBack = ::close)

    val scrim = Color.Black.copy(alpha = if (colors.isDark) 0.45f else 0.2f)
    Box(Modifier.fillMaxSize().testTag("context_scrim").graphicsLayer { alpha = progress.value.coerceIn(0f, 1f) }.background(scrim).pointerInput(Unit) {
        awaitEachGesture { awaitFirstDown(requireUnconsumed = false).consume(); close(); do { val e = awaitPointerEvent(); e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed }) }
    })
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding(); val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val panelShape = RoundedCornerShape(22.dp); val panelBg = if (colors.isDark) Color(0xFF2C2C2E) else Color(0xFFF2F1EF); val fg = if (colors.isDark) Color.White else Color(0xFF1C1C1E)

    Layout(
        content = {
            Box(Modifier.background(colors.background)) { preview() }
            Column(Modifier.shadow(16.dp, panelShape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f)).clip(panelShape).background(panelBg).padding(vertical = 8.dp).testTag("context_menu")) {
                groups.forEachIndexed { i, group ->
                    if (i > 0) { Spacer(Modifier.height(8.dp)); Box(Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(1.dp).background(colors.separator)); Spacer(Modifier.height(8.dp)) }
                    group.forEach { item ->
                        Row(Modifier.fillMaxWidth().height(44.dp).pressHighlight { item.onClick(); close() }.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(item.icon, null, tint = fg, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(16.dp))
                            Text(item.label, style = Runnel.type.body, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { measurables, constraints ->
        val w = constraints.maxWidth; val h = constraints.maxHeight; val margin = 16.dp.toPx(); val gap = 12.dp.toPx()
        val card = measurables[0].measure(Constraints(minWidth = w, maxWidth = w))
        val menuW = minOf(250.dp.roundToPx(), w - 2 * margin.toInt())
        val menu = measurables[1].measure(Constraints(minWidth = menuW, maxWidth = menuW))
        val scale = (w - 2 * margin) / w; val inset = card.height * (1 - scale) / 2
        val cardTop = anchorTop + inset; val cardBottom = anchorTop + card.height - inset
        val topLimit = statusTop.toPx() + 8.dp.toPx(); val bottomLimit = h - navBottom.toPx() - 8.dp.toPx()
        var shift = 0f
        if (cardTop < topLimit) shift = topLimit - cardTop
        if (cardBottom + shift > bottomLimit) shift = bottomLimit - cardBottom
        var below = cardBottom + shift + gap + menu.height <= bottomLimit
        if (!below && cardTop + shift - gap - menu.height < topLimit) { shift = maxOf(bottomLimit - gap - menu.height - cardBottom, topLimit - cardTop); below = true }
        val menuY = if (below) cardBottom + shift + gap else cardTop + shift - gap - menu.height
        val corner = 14.dp.toPx(); val elevation = 12.dp.toPx()
        layout(w, h) {
            card.placeWithLayer(0, anchorTop) { val p = progress.value; val s = 1f + (scale - 1f) * p; scaleX = s; scaleY = s; translationY = shift * p; shape = RoundedCornerShape(corner * p.coerceIn(0f, 1f) / scale); clip = true; shadowElevation = elevation * p.coerceIn(0f, 1f) }
            menu.placeWithLayer(margin.toInt(), menuY.toInt()) { val p = progress.value; alpha = p.coerceIn(0f, 1f); val s = 0.5f + 0.5f * p; scaleX = s; scaleY = s; transformOrigin = TransformOrigin(0.2f, if (below) 0f else 1f); translationY = -shift * (1f - p) }
        }
    }
}

class TopMenuItem(val label: String, val checked: Boolean = false, val accent: Boolean = false, val destructive: Boolean = false, val onClick: () -> Unit)
class TopMenuSection(val title: String? = null, val items: List<TopMenuItem>)

@Composable
fun TopMenuOverlay(visible: Boolean, sections: List<TopMenuSection>, onDismiss: () -> Unit) {
    BackHandler(enabled = visible, onBack = onDismiss); BlockSwipeBack(visible)
    val colors = Runnel.colors; val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val panelBg = if (colors.isDark) Color(0xFF2C2C2E) else Color(0xFFF7F6F4)
    val sectionGapBg = if (colors.isDark) Color(0xFF1F1F21) else Color(0xFFEAE8E5)
    val fg = if (colors.isDark) Color.White else Color(0xFF1C1C1E); val shape = RoundedCornerShape(16.dp)

    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(visible, enter = fadeIn(tween(140)), exit = fadeOut(tween(120))) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (colors.isDark) 0.35f else 0.12f)).testTag("top_menu_scrim").clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss))
        }
        AnimatedVisibility(
            visible, Modifier.align(Alignment.TopEnd).padding(top = statusTop + BarHeight + 4.dp, end = 12.dp),
            fadeIn(tween(130)) + scaleIn(Motion.ios(0.32f, 0.86f), initialScale = 0.85f, transformOrigin = TransformOrigin(1f, 0f)),
            fadeOut(tween(110)) + scaleOut(tween(110), targetScale = 0.9f, transformOrigin = TransformOrigin(1f, 0f)),
        ) {
            Column(Modifier.width(236.dp).shadow(16.dp, shape, ambientColor = Color.Black.copy(alpha = 0.24f), spotColor = Color.Black.copy(alpha = 0.24f)).clip(shape).background(panelBg).clickable(remember { MutableInteractionSource() }, indication = null) {}.testTag("top_menu")) {
                sections.filter { it.items.isNotEmpty() }.forEachIndexed { si, section ->
                    if (si > 0) Box(Modifier.fillMaxWidth().height(6.dp).background(sectionGapBg))
                    if (section.title != null) Text(section.title, style = Runnel.type.caption, color = colors.secondaryLabel, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp))
                    section.items.forEachIndexed { ii, item ->
                        if (ii > 0) RowDivider()
                        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).pressHighlight { onDismiss(); item.onClick() }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(item.label, style = Runnel.type.callout, color = when { item.destructive -> colors.destructive; item.accent -> colors.accent; else -> fg }, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            if (item.checked) { Spacer(Modifier.width(10.dp)); Icon(RunnelIcons.Check, "已选", tint = colors.accent, modifier = Modifier.size(18.dp)) }
                        }
                    }
                }
            }
        }
    }
}

class SheetAction(val label: String, val destructive: Boolean = false, val onClick: () -> Unit)

@Composable
fun ActionSheet(title: String?, actions: List<SheetAction>, onDismiss: () -> Unit) {
    val colors = Runnel.colors
    val visible = remember { MutableTransitionState(false).apply { targetState = true } }
    @Composable fun Btn(label: String, color: Color, bold: Boolean = false, onClick: () -> Unit) =
        Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).pressHighlight(onClick), contentAlignment = Alignment.Center) { Text(label, style = if (bold) Runnel.type.headline else Runnel.type.body, color = color) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)) {
            AnimatedVisibility(visibleState = visible, enter = slideInVertically(spring(dampingRatio = 1f, stiffness = 300f)) { it }, modifier = Modifier.align(Alignment.BottomCenter)) {
                Column(Modifier.navigationBarsPadding().padding(8.dp)) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.cell)) {
                        if (title != null) { Text(title, style = Runnel.type.footnote, color = colors.secondaryLabel, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)); RowDivider() }
                        actions.forEachIndexed { i, a -> if (i > 0) RowDivider(); Btn(a.label, if (a.destructive) colors.destructive else colors.accent) { onDismiss(); a.onClick() } }
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(colors.cell)) { Btn("取消", colors.accent, bold = true, onClick = onDismiss) }
                }
            }
        }
    }
}

@Immutable data class SwipeAction(val icon: ImageVector, val color: Color, val onTrigger: () -> Unit)

@Composable
fun SwipeRow(start: SwipeAction?, end: SwipeAction?, modifier: Modifier = Modifier, key: Any? = Unit, content: @Composable () -> Unit) {
    if (start == null && end == null) { Box(modifier) { content() }; return }
    val view = LocalView.current; val colors = Runnel.colors; val threshold = with(LocalDensity.current) { 76.dp.toPx() }
    val startAction = remember(key) { mutableStateOf(start) }.apply { value = start }
    val endAction = remember(key) { mutableStateOf(end) }.apply { value = end }
    val scope = rememberCoroutineScope(); val offset = remember(key) { mutableFloatStateOf(0f) }
    val armed = remember(key) { mutableStateOf(false) }; val settle = remember(key) { arrayOfNulls<Job>(1) }

    Box(modifier.pointerInput(key) {
        var finger = 0f
        fun finish(trigger: Boolean) {
            if (trigger && armed.value) (if (offset.floatValue > 0) startAction.value else endAction.value)?.onTrigger?.invoke()
            armed.value = false; settle[0] = scope.launch { animate(offset.floatValue, 0f, animationSpec = Motion.snappy) { v, _ -> offset.floatValue = v } }
        }
        detectHorizontalDragGestures(
            onDragStart = { settle[0]?.cancel(); finger = offset.floatValue }, onDragEnd = { finish(true) }, onDragCancel = { finish(false) },
            onHorizontalDrag = { change, dx ->
                finger += dx
                if ((finger > 0 && startAction.value == null) || (finger < 0 && endAction.value == null)) finger = 0f
                val a = abs(finger); val shown = if (a <= threshold) a else threshold + sqrt(a - threshold) * 9f
                offset.floatValue = shown * sign(finger); change.consume()
                val nowArmed = shown >= threshold
                if (nowArmed != armed.value) {
                    armed.value = nowArmed
                    view.performHapticFeedback(when {
                        nowArmed && Build.VERSION.SDK_INT >= 34 -> HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                        nowArmed -> HapticFeedbackConstants.CONTEXT_CLICK
                        Build.VERSION.SDK_INT >= 34 -> HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
                        else -> HapticFeedbackConstants.CLOCK_TICK
                    })
                }
            },
        )
    }) {
        Box(Modifier.matchParentSize().drawBehind {
            val x = offset.floatValue; if (x == 0f) return@drawBehind
            val action = (if (x > 0) startAction.value else endAction.value) ?: return@drawBehind
            drawRect(if (armed.value) action.color else lerp(if (colors.isDark) Color(0xFF3A3A3C) else Color(0xFFC7C7CC), action.color, 0.25f))
        })
        @Composable fun SwipeIcon(action: SwipeAction, dir: Float, align: Alignment, pad: PaddingValues) {
            Icon(action.icon, null, tint = Color.White, modifier = Modifier.align(align).padding(pad).size(26.dp).graphicsLayer {
                val p = (offset.floatValue * dir / threshold).coerceIn(0f, 1f); alpha = if (offset.floatValue * dir > 0) p else 0f
                val s = if (armed.value) 1.15f else 0.7f + 0.3f * p; scaleX = s; scaleY = s
            })
        }
        start?.let { SwipeIcon(it, 1f, Alignment.CenterStart, PaddingValues(start = 26.dp)) }
        end?.let { SwipeIcon(it, -1f, Alignment.CenterEnd, PaddingValues(end = 26.dp)) }
        Box(Modifier.offset { IntOffset(offset.floatValue.roundToInt(), 0) }.background(colors.background)) { content() }
    }
}

@Stable
class PullFromBottom internal constructor() {
    var armed by mutableStateOf(false); internal set
    var progress by mutableFloatStateOf(0f); internal set
    lateinit var connection: NestedScrollConnection; internal set
    var overscroll: OverscrollEffect? = null; internal set
    internal var sticky = false
}

@Composable
fun rememberPullFromBottom(listState: LazyListState, enabled: Boolean, threshold: Dp = 120.dp, onRelease: () -> Unit): PullFromBottom {
    val view = LocalView.current; val thresholdPx = with(LocalDensity.current) { threshold.toPx() }
    val isEnabled by rememberUpdatedState(enabled); val release by rememberUpdatedState(onRelease); val inner = rememberOverscrollEffect()
    return remember(listState, thresholdPx, inner) {
        PullFromBottom().apply {
            overscroll = inner?.let { base ->
                object : OverscrollEffect by base {
                    override fun applyToScroll(delta: Offset, source: NestedScrollSource, performScroll: (Offset) -> Offset): Offset {
                        if (source != NestedScrollSource.UserInput || delta.y >= 0f || listState.canScrollForward || !isEnabled) return base.applyToScroll(delta, source, performScroll)
                        sticky = true; return try { base.applyToScroll(delta * 0.5f, source, performScroll) / 0.5f } finally { sticky = false }
                    }
                }
            }
            connection = object : NestedScrollConnection {
                var pulled = 0f
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source != NestedScrollSource.UserInput) return Offset.Zero
                    if (!isEnabled || listState.canScrollForward) { pulled = 0f; armed = false; progress = 0f; return Offset.Zero }
                    pulled = (pulled - if (sticky) available.y / 0.5f else available.y).coerceAtLeast(0f)
                    progress = (pulled / thresholdPx).coerceAtMost(1f)
                    val now = pulled > thresholdPx
                    if (now != armed) { armed = now; view.performHapticFeedback(if (now) HapticFeedbackConstants.CONTEXT_CLICK else HapticFeedbackConstants.CLOCK_TICK) }
                    return Offset.Zero
                }
                override suspend fun onPreFling(available: Velocity): Velocity { val fire = armed; pulled = 0f; armed = false; progress = 0f; if (fire) release(); return Velocity.Zero }
            }
        }
    }
}

object RunnelIcons {
    private const val STAR = "M12 3.6 L14.55 8.85 L20.3 9.65 L16.1 13.6 L17.15 19.35 L12 16.6 L6.85 19.35 L7.9 13.6 L3.7 9.65 L9.45 8.85 Z"
    private const val CIRC = "M12 6.5 A5.5 5.5 0 1 1 11.99 6.5 Z"
    val Back = stroke("back", "M15 4.5 L7.5 12 L15 19.5", width = 2.4f)
    val ChevronRight = stroke("chevron-right", "M9.5 6 L15.5 12 L9.5 18", width = 2.2f); val ChevronDown = stroke("chevron-down", "M6 9.5 L12 15.5 L18 9.5", width = 2.2f)
    val PullChevron = stroke("pull-chevron", "M3.5 9 L12 15 L20.5 9", width = 1.5f); val PullChevronUp = stroke("pull-chevron-up", "M3.5 15 L12 9 L20.5 15", width = 1.5f)
    val StarOutline = stroke("star-o", STAR); val Star = fill("star", STAR)
    val CircleOutline = stroke("circle-o", CIRC); val Circle = fill("circle", CIRC)
    val CheckAll = stroke("check-all", "M2.5 12.5 L7 17 L15.5 7.5", "M11.5 16 L12.5 17 L21 7.5"); val Check = stroke("check", "M5 12.5 L10 17.5 L19 7")
    val Settings = stroke("settings", "M4 7 H20", "M4 17 H20", "M9 7 m-2.2 0 a2.2 2.2 0 1 0 4.4 0 a2.2 2.2 0 1 0 -4.4 0", "M15 17 m-2.2 0 a2.2 2.2 0 1 0 4.4 0 a2.2 2.2 0 1 0 -4.4 0")
    val Share = stroke("share", "M12 3.5 V14.5", "M8 7.5 L12 3.5 L16 7.5", "M8 10.5 H6.5 A1.5 1.5 0 0 0 5 12 V19 A1.5 1.5 0 0 0 6.5 20.5 H17.5 A1.5 1.5 0 0 0 19 19 V12 A1.5 1.5 0 0 0 17.5 10.5 H16")
    val Compass = stroke("compass", "M12 3 A9 9 0 1 1 11.99 3 Z", "M15.5 8.5 L13.4 13.4 L8.5 15.5 L10.6 10.6 Z")
    val FullText = stroke("full-text", "M5 5.5 H19", "M5 10 H19", "M5 14.5 H19", "M5 19 H13")
    val AlignLeft = stroke("align-left", "M5 6.5 H19", "M5 10.5 H14", "M5 14.5 H19", "M5 18.5 H14", width = 2f); val AlignCenter = stroke("align-center", "M5 6.5 H19", "M8.5 10.5 H15.5", "M5 14.5 H19", "M8.5 18.5 H15.5", width = 2f)
    val Server = stroke("server", "M5 4.5 H19 A1 1 0 0 1 20 5.5 V10 A1 1 0 0 1 19 11 H5 A1 1 0 0 1 4 10 V5.5 A1 1 0 0 1 5 4.5 Z", "M5 13 H19 A1 1 0 0 1 20 14 V18.5 A1 1 0 0 1 19 19.5 H5 A1 1 0 0 1 4 18.5 V14 A1 1 0 0 1 5 13 Z", "M7.5 7.75 H8", "M7.5 16.25 H8")
    val Device = stroke("device", "M8 3 H16 A1.5 1.5 0 0 1 17.5 4.5 V19.5 A1.5 1.5 0 0 1 16 21 H8 A1.5 1.5 0 0 1 6.5 19.5 V4.5 A1.5 1.5 0 0 1 8 3 Z", "M11 18 H13")
    val Sparkle = stroke("sparkle", "M12 3.5 L13.8 10.2 L20.5 12 L13.8 13.8 L12 20.5 L10.2 13.8 L3.5 12 L10.2 10.2 Z")
    val Plus = stroke("plus", "M12 5 V19", "M5 12 H19", width = 2.1f); val Close = stroke("close", "M6.5 6.5 L17.5 17.5", "M17.5 6.5 L6.5 17.5", width = 2.1f)
    val More = fill("more", "M5 12 m-1.6 0 a1.6 1.6 0 1 0 3.2 0 a1.6 1.6 0 1 0 -3.2 0", "M12 12 m-1.6 0 a1.6 1.6 0 1 0 3.2 0 a1.6 1.6 0 1 0 -3.2 0", "M19 12 m-1.6 0 a1.6 1.6 0 1 0 3.2 0 a1.6 1.6 0 1 0 -3.2 0")
    val Search = stroke("search", "M10.5 4 A6.5 6.5 0 1 1 10.49 4 Z", "M15.3 15.3 L20 20")
    val ArrowUp = stroke("arrow-up", "M12 19.5 V5", "M6 11 L12 5 L18 11"); val ArrowDown = stroke("arrow-down", "M12 4.5 V19", "M6 13 L12 19 L18 13")
    val Sort = stroke("sort", "M8 4.5 V19.5", "M4.5 8 L8 4.5 L11.5 8", "M16 19.5 V4.5", "M12.5 16 L16 19.5 L19.5 16")
    val List = stroke("list", "M9 6.5 H20", "M9 12 H20", "M9 17.5 H20", "M4.5 6.5 H5", "M4.5 12 H5", "M4.5 17.5 H5")

    private fun stroke(name: String, vararg paths: String, width: Float = 1.9f): ImageVector = build(name, paths, false, width)
    private fun fill(name: String, vararg paths: String): ImageVector = build(name, paths, true, 0f)
    private fun build(name: String, paths: Array<out String>, filled: Boolean, width: Float): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (d in paths) addPath(addPathNodes(d), fill = if (filled) SolidColor(Color.Black) else null, stroke = if (filled) null else SolidColor(Color.Black), strokeLineWidth = width, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round)
    }.build()
}
