package io.legado.app.model.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读高亮「字符区间 × 页面区间」相交判定的纯 JVM 测试。
 *
 * 只测 [ReadAloudHighlight.intersects] 这个纯函数：它决定当前页要不要进入逐列标记流程。
 * 注意 [ReadAloudHighlight.update] / [ReadAloudHighlight.rangeFor] 会读 SharedPreferences，
 * 属于 Android 依赖，不在 JVM 单测覆盖范围内（由真机验证）。
 */
class ReadAloudHighlightTest {

    @Test
    fun `没有区间时不命中`() {
        assertFalse(ReadAloudHighlight.intersects(null, 0, 100))
    }

    @Test
    fun `空页不命中`() {
        assertFalse(ReadAloudHighlight.intersects(10 until 20, 50, 50))
        assertFalse(ReadAloudHighlight.intersects(10 until 20, 60, 50))
    }

    @Test
    fun `页与区间相离不命中`() {
        assertFalse(ReadAloudHighlight.intersects(10 until 20, 0, 10))
        assertFalse(ReadAloudHighlight.intersects(10 until 20, 20, 30))
    }

    @Test
    fun `页与区间相交即命中`() {
        // 区间跨页首
        assertTrue(ReadAloudHighlight.intersects(10 until 20, 0, 15))
        // 区间跨页尾
        assertTrue(ReadAloudHighlight.intersects(10 until 20, 15, 30))
        // 页完全被区间覆盖
        assertTrue(ReadAloudHighlight.intersects(0 until 1000, 100, 200))
        // 页比区间小、落在区间中间
        assertTrue(ReadAloudHighlight.intersects(10 until 30, 19, 21))
    }

    @Test
    fun `单字符区间命中判定不越界`() {
        assertTrue(ReadAloudHighlight.intersects(10 until 11, 0, 11))
        assertFalse(ReadAloudHighlight.intersects(10 until 11, 11, 20))
        assertFalse(ReadAloudHighlight.intersects(10 until 11, 0, 10))
    }
}
