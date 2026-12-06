package io.github.xccxcxxc.runnel.ui.nav

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import io.github.xccxcxxc.runnel.data.*
import io.github.xccxcxxc.runnel.perf.PerfMonitor
import io.github.xccxcxxc.runnel.ui.theme.Motion
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import kotlin.math.abs

sealed interface Route {
    val fullScreenBack: Boolean get() = this is Reader || this is Search
    val waitsForContent: Boolean get() = this is Articles || this is Reader
    val accountId: String? get() = null

    data object AddAccount : Route
    data class Login(val type: AccountType) : Route
    data object Accounts : Route
    data class Home(override val accountId: String) : Route
    data class Articles(override val accountId: String, val source: ArticleSource, val filter: FilterMode, val sequence: SourceSequence? = null) : Route
    data class Reader(override val accountId: String, val session: ReaderSession) : Route
    data class Search(override val accountId: String) : Route

    val perfName: String get() = when (this) {
        AddAccount, is Login -> "Login"; Accounts -> "Accounts"; is Home -> "Home"
        is Articles -> "Articles"; is Reader -> "Reader"; is Search -> "Search"
    }
}

@Stable
class ReaderSession(ids: List<Long>, startIndex: Int, source: ArticleSource = ArticleSource.All, val filter: FilterMode = FilterMode.ALL, val sequence: SourceSequence? = null) {
    var ids by mutableStateOf(ids)
    var currentIndex by mutableIntStateOf(startIndex)
    var source by mutableStateOf(source)
}

class NavEntry(val route: Route, val id: Int) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var enterFromBottom by mutableStateOf(false); internal set
    internal val contentReady = CompletableDeferred<Unit>()
    internal var swipeBackBlockers by mutableIntStateOf(0)
    private val retained = HashMap<String, Any>()

    fun markContentReady() { contentReady.complete(Unit) }
    @Suppress("UNCHECKED_CAST") fun <T : Any> retain(key: String, factory: () -> T): T = retained.getOrPut(key, factory) as T
    internal fun dispose() = scope.cancel()
}

val LocalNavEntry = compositionLocalOf<NavEntry> { error("no NavEntry") }
val LocalNavigator = compositionLocalOf<Navigator?> { null }

object SwipeBackGuard {
    private var claimed: PointerId? = null
    fun claim(id: PointerId) { claimed = id }
    fun release(id: PointerId) { if (claimed == id) claimed = null }
    fun isClaimed(id: PointerId) = claimed == id
}

@Composable
fun BlockSwipeBack(block: Boolean) {
    if (!block) return
    val entry = LocalNavEntry.current
    DisposableEffect(entry) { entry.swipeBackBlockers++; onDispose { entry.swipeBackBlockers-- } }
}

@Stable
class Navigator(start: List<Route>, private val scope: CoroutineScope) {
    val sessionId: String = UUID.randomUUID().toString()
    private var nextId = 0
    val stack = mutableStateListOf<NavEntry>().apply { start.forEach { add(NavEntry(it, nextId++)) } }
    var progress by mutableFloatStateOf(1f); private set
    var transitioning by mutableStateOf(false); private set
    var widthPx = 1f
    val canPop by derivedStateOf { stack.size > 1 }
    internal var onEntryRemoved: (NavEntry) -> Unit = {}
    private var job: Job? = null
    private var kind: String? = null
    val top: NavEntry get() = stack.last()

    private fun transition(k: String?) { kind = k; transitioning = k != null; PerfMonitor.setTransition(k) }

    fun push(route: Route) {
        if (transitioning) return
        transition("推入"); PerfMonitor.setScreen(route.perfName); progress = 0f
        val entry = NavEntry(route, nextId++)
        stack += entry
        job = scope.launch {
            awaitOffscreenReady(entry)
            animate(0f, 1f, animationSpec = Motion.navigation) { v, _ -> progress = v }
            progress = 1f; transition(null)
        }
    }

    fun replaceTop(route: Route) {
        if (transitioning) return
        val old = stack.last()
        transition("下一个订阅源"); PerfMonitor.setScreen(route.perfName); progress = 0f
        val entry = NavEntry(route, nextId++).also { it.enterFromBottom = true }
        stack += entry
        job = scope.launch {
            awaitOffscreenReady(entry)
            animate(0f, 1f, animationSpec = Motion.navigation) { v, _ -> progress = v }
            progress = 1f; entry.enterFromBottom = false
            if (stack.remove(old)) { old.dispose(); onEntryRemoved(old) }
            transition(null)
        }
    }

    private suspend fun awaitOffscreenReady(entry: NavEntry) {
        withFrameNanos { }
        if (entry.route.waitsForContent && !entry.contentReady.isCompleted) {
            withTimeoutOrNull(120L) { entry.contentReady.await() }
            if (entry.route is Route.Articles) withFrameNanos { }
        }
    }

    fun pop() {
        if (stack.size <= 1 || (transitioning && kind != "推入")) return
        job?.cancel(); transition("返回")
        job = scope.launch { animate(progress, 0f, animationSpec = Motion.navigation) { v, _ -> progress = v }; removeTop() }
    }

    fun replaceAll(vararg routes: Route) {
        job?.cancel()
        stack.toList().forEach { it.dispose(); onEntryRemoved(it) }
        stack.clear()
        routes.forEach { stack += NavEntry(it, nextId++) }
        progress = 1f; transition(null); PerfMonitor.setScreen(routes.last().perfName)
    }

    suspend fun handleBackGesture(events: Flow<BackEventCompat>) {
        if (stack.size <= 1 || transitioning) return
        val target = top
        transition("返回")
        val tracker = VelocityTracker1D(isDataDifferential = false)
        var startX = Float.NaN
        try {
            events.collect { e ->
                if (startX.isNaN()) startX = e.touchX
                val p = 1f - (abs(e.touchX - startX) / widthPx).coerceIn(0f, 1f)
                progress = p
                tracker.addDataPoint(System.nanoTime() / 1_000_000, p)
            }
        } catch (e: CancellationException) {
            if (stack.lastOrNull() === target) job = scope.launch { animate(progress, 1f, animationSpec = Motion.navigationRelease) { v, _ -> progress = v }; progress = 1f; transition(null) }
            throw e
        }
        val velocity = runCatching { tracker.calculateVelocity() }.getOrDefault(0f).coerceAtMost(0f)
        job = scope.launch {
            animate(progress, 0f, initialVelocity = velocity, animationSpec = Motion.navigationRelease) { v, _ -> progress = v }
            if (stack.lastOrNull() === target && stack.size > 1) removeTop()
        }
    }

    fun beginDragBack(): Boolean {
        if (stack.size <= 1 || transitioning) return false
        job?.cancel(); transition("返回"); return true
    }

    fun dragBack(fraction: Float) { progress = 1f - fraction.coerceIn(0f, 1f) }

    fun endDragBack(velocity: Float) {
        val commit = velocity > 0.8f || (progress < 0.55f && velocity > -0.3f)
        job = scope.launch {
            if (commit) { animate(progress, 0f, initialVelocity = -velocity.coerceAtLeast(0f), animationSpec = Motion.navigationRelease) { v, _ -> progress = v }; removeTop() }
            else { animate(progress, 1f, animationSpec = Motion.navigationRelease) { v, _ -> progress = v }; progress = 1f; transition(null) }
        }
    }

    private fun removeTop() {
        val entry = stack.removeAt(stack.lastIndex)
        PerfMonitor.setScreen(stack.last().route.perfName)
        progress = 1f; transition(null); entry.dispose(); onEntryRemoved(entry)
    }
}

@Composable
fun NavHost(navigator: Navigator, content: @Composable (NavEntry) -> Unit) {
    val holder = rememberSessionStateHolder(navigator)
    SideEffect { navigator.onEntryRemoved = { holder.removeState("${navigator.sessionId}:${it.id}") } }
    DisposableEffect(navigator) { onDispose { navigator.stack.forEach { it.dispose() } } }
    PredictiveBackHandler(enabled = navigator.canPop) { events -> navigator.handleBackGesture(events) }

    Box(
        Modifier.fillMaxSize().onSizeChanged { navigator.widthPx = it.width.toFloat().coerceAtLeast(1f) }
            .horizontalSwipeBack(
                key = navigator,
                canStart = { navigator.canPop && navigator.top.route.fullScreenBack && navigator.top.swipeBackBlockers == 0 && navigator.beginDragBack() },
                onDrag = { totalDx, _, width -> navigator.dragBack(totalDx / width) },
                onEnd = { vx, width -> navigator.endDragBack(vx / width) },
            ),
    ) {
    val stack = navigator.stack; val top = stack.last(); val under = stack.getOrNull(stack.size - 2); val vertical = top.enterFromBottom
        for (entry in stack.takeLast(3)) {
            val stateKey = "${navigator.sessionId}:${entry.id}"
            key(stateKey) {
                val isTop = entry === top; val isUnder = entry === under
                val container = when {
                    isTop -> Modifier.graphicsLayer { if (vertical) translationY = (1f - navigator.progress) * size.height else translationX = (1f - navigator.progress) * size.width }.pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                    !isUnder -> Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics {}.blockTouches()
                    else -> Modifier.graphicsLayer {
                        val p = navigator.progress
                        if (vertical) translationY = -p * size.height else translationX = -0.3f * p * size.width
                        alpha = if (p >= 0.999f && !navigator.transitioning) 0f else 1f
                    }.blockTouches()
                }
                Box(Modifier.fillMaxSize().then(container)) {
                    holder.SaveableStateProvider(stateKey) { CompositionLocalProvider(LocalNavEntry provides entry, LocalNavigator provides navigator) { content(entry) } }
                    if (isTop && !vertical) Box(Modifier.align(Alignment.CenterStart).offset(x = (-10).dp).width(10.dp).fillMaxHeight().graphicsLayer { alpha = if (navigator.progress < 1f) 1f else 0f }.background(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.10f)))))
                    else if (isUnder) Box(Modifier.matchParentSize().graphicsLayer { alpha = 0.12f * navigator.progress }.background(Color.Black))
                }
            }
        }
    }
}

@Composable
private fun rememberSessionStateHolder(navigator: Navigator): SaveableStateHolder {
    lateinit var holder: SaveableStateHolder
    key(navigator.sessionId) { CompositionLocalProvider(LocalSaveableStateRegistry provides null) { holder = rememberSaveableStateHolder() } }
    return holder
}

private fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}

internal fun Modifier.horizontalSwipeBack(
    key: Any,
    canStart: () -> Boolean,
    onDrag: (totalAfterSlopPx: Float, deltaPx: Float, widthPx: Int) -> Unit,
    onEnd: (velocityXPxPerSec: Float, widthPx: Int) -> Unit,
): Modifier = pointerInput(key) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val tracker = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
        var dx = 0f; var dy = 0f; var dragging = false; var ended = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) break
                val delta = change.positionChange()
                tracker.addPosition(change.uptimeMillis, Offset(change.position.x, down.position.y))
                if (!dragging) {
                    if (SwipeBackGuard.isClaimed(down.id)) return@awaitEachGesture
                    dx += delta.x; dy += delta.y
                    if ((abs(dy) > slop && abs(dy) > abs(dx)) || dx < -slop) return@awaitEachGesture
                    if (dx > slop && dx > abs(dy) * 1.3f && canStart()) dragging = true else continue
                }
                event.changes.forEach { it.consume() }
                onDrag(change.position.x - down.position.x - slop, delta.x, size.width.coerceAtLeast(1))
            }
            if (dragging) { ended = true; onEnd(tracker.calculateVelocity().x, size.width.coerceAtLeast(1)) }
        } finally {
            if (dragging && !ended) onEnd(0f, size.width.coerceAtLeast(1))
        }
    }
}
