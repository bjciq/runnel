package io.github.xccxcxxc.runnel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import io.github.xccxcxxc.runnel.data.Settings
import io.github.xccxcxxc.runnel.sync.SyncEngine
import io.github.xccxcxxc.runnel.sync.SyncProgress
import io.github.xccxcxxc.runnel.sync.greader.GReaderBackend
import io.github.xccxcxxc.runnel.ui.components.SyncStatusStrip
import io.github.xccxcxxc.runnel.ui.theme.RunnelTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** 同步实时进度：单调合并、GReader 分块大小、顶部进度条实时更新。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@Config(sdk = [35])
class SyncProgressTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun mergeProgressIsMonotonicWithinStage() {
        val p1 = SyncProgress("下载文章", 42, 300)
        val stale = SyncProgress("下载文章", 41, 300)
        val forward = SyncProgress("下载文章", 43, 300)
        val nextStage = SyncProgress("整理")

        assertEquals(p1, SyncEngine.mergeProgress(p1, stale))
        assertEquals(forward, SyncEngine.mergeProgress(p1, forward))
        assertEquals(nextStage, SyncEngine.mergeProgress(p1, nextStage))
        assertEquals("下载文章 43/300", forward.label)
        assertNull(nextStage.fraction)
    }

    @Test
    fun greaderChunkSizesKeepProgressResponsive() {
        assertEquals(10, GReaderBackend.chunkSizeFor(25))
        assertEquals(20, GReaderBackend.chunkSizeFor(300))
        assertEquals(40, GReaderBackend.chunkSizeFor(1000))
    }

    @Test
    fun syncStatusStripTracksLiveCount() {
        var progress by mutableStateOf<SyncProgress?>(SyncProgress("更新订阅列表"))
        rule.setContent {
            RunnelTheme(Settings()) {
                SyncStatusStrip(progress = progress)
            }
        }
        rule.onNodeWithTag("sync_progress_bar").assertExists()
        rule.onNodeWithText("更新订阅列表").assertExists()
        rule.onNodeWithTag("sync_progress_count").assertDoesNotExist()

        progress = SyncProgress("下载文章", 0, 300)
        rule.waitForIdle()
        rule.onNodeWithTag("sync_progress_count").assertTextEquals("0/300")

        progress = SyncProgress("下载文章", 150, 300)
        rule.waitForIdle()
        rule.onNodeWithTag("sync_progress_count").assertTextEquals("150/300")

        progress = SyncProgress("下载文章", 300, 300)
        rule.waitForIdle()
        rule.onNodeWithTag("sync_progress_count").assertTextEquals("300/300")

        progress = null
        rule.waitForIdle()
        rule.onNodeWithTag("sync_progress_bar").assertDoesNotExist()
    }
}
