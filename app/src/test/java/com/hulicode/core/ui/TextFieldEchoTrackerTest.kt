package com.hulicode.core.ui

import com.hulicode.core.ui.TextFieldEchoTracker.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/** 输入框回声判定：滞后回声不覆盖、回声碰撞不吞外部改写、挂起同步。 */
class TextFieldEchoTrackerTest {

    @Test
    fun laggingEchoesDuringComposingAreNotExternalRewrites() {
        val tracker = TextFieldEchoTracker("")
        tracker.onEmit("你")
        tracker.onEmit("你好")
        tracker.onEmit("你好吗")
        // 父级滞后回写旧值：回声，不覆盖本地 composing 文本。
        assertEquals(Decision.ECHO, tracker.onExternalValue("你", composing = true))
        assertEquals(Decision.ECHO, tracker.onExternalValue("你好", composing = true))
        assertEquals(Decision.ECHO, tracker.onExternalValue("你好吗", composing = true))
    }

    @Test
    fun echoCollision_acknowledgedOldTextRewrittenExternallySyncs() {
        val tracker = TextFieldEchoTracker("")
        tracker.onEmit("你")
        tracker.onEmit("你好")
        // 父级已确认到最终值，旧文本集合应已清空。
        assertEquals(Decision.ECHO, tracker.onExternalValue("你好", composing = false))
        // 外部程序后来把值改写成旧字符串「你」（碰撞）：真外部改写，必须同步，
        // 此前用 composing 发出集合判定会被误判回声永久吞掉。
        assertEquals(Decision.SYNC_EXTERNAL, tracker.onExternalValue("你", composing = false))
        // 清空同理。
        assertEquals(Decision.SYNC_EXTERNAL, tracker.onExternalValue("", composing = false))
    }

    @Test
    fun externalRewriteDuringComposingDeferredThenSynced() {
        val tracker = TextFieldEchoTracker("草稿")
        tracker.onEmit("草稿中")
        // composing 期间真外部改写（切会话）：挂起，不打断 composition。
        assertEquals(Decision.DEFER_EXTERNAL, tracker.onExternalValue("新会话草稿", composing = true))
        // composition 结束、父级仍是该值：同步。
        assertEquals(Decision.SYNC_EXTERNAL, tracker.onExternalValue("新会话草稿", composing = false))
    }

    @Test
    fun localTypingAfterDeferredRewriteWins() {
        val tracker = TextFieldEchoTracker("")
        tracker.onEmit("a")
        assertEquals(Decision.DEFER_EXTERNAL, tracker.onExternalValue("外部", composing = true))
        // 本地继续输入：挂起作废，父级回发本地值是回声。
        tracker.onEmit("ab")
        assertEquals(Decision.ECHO, tracker.onExternalValue("ab", composing = false))
    }

    @Test
    fun fastTypingLaggingEchoAfterComposingEndsStillEcho() {
        val tracker = TextFieldEchoTracker("")
        tracker.onEmit("h")
        tracker.onEmit("he")
        tracker.onEmit("hel")
        // 非 composing 快速输入时父级滞后回写也不能把本地文本打回去。
        assertEquals(Decision.ECHO, tracker.onExternalValue("h", composing = false))
        assertEquals(Decision.ECHO, tracker.onExternalValue("hel", composing = false))
        // 已确认后外部改回 "he" 是真改写。
        assertEquals(Decision.SYNC_EXTERNAL, tracker.onExternalValue("he", composing = false))
    }
}
