package io.legado.app.model.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读逐字插值的纯 JVM 测试。
 *
 * 这里验证两件事：
 * 1. [TtsCharProgress.splitSentences] 的切句边界（标点、收尾引号、连写标点）且拼接严格等于原文；
 * 2. [TtsCharProgress.offsetFor] 是「时间轴 → 字符偏移」的逆运算：端点、单调性、越界夹取，
 *    以及在「每句后带停顿」的真实节奏下比整段均摊更贴近真实位置。
 *
 * 不依赖 Android，可直接跑。
 */
class TtsCharProgressTest {

    // ---- splitSentences ----

    @Test
    fun `中文标点切句且收尾引号归上一句`() {
        val text = "他说：“走吧。”我点头。"
        assertEquals(
            listOf("他说：“走吧。”", "我点头。"),
            TtsCharProgress.splitSentences(text)
        )
    }

    @Test
    fun `英文标点切句`() {
        val text = "Hello. World! Really?"
        val sentences = TtsCharProgress.splitSentences(text)
        assertEquals(3, sentences.size)
        assertEquals(text, sentences.joinToString(""))
    }

    @Test
    fun `连写标点算一句不切碎`() {
        assertEquals(listOf("……"), TtsCharProgress.splitSentences("……"))
        assertEquals(listOf("a。！？", "b"), TtsCharProgress.splitSentences("a。！？b"))
    }

    @Test
    fun `没有标点时整段一句`() {
        assertEquals(listOf("abc"), TtsCharProgress.splitSentences("abc"))
    }

    @Test
    fun `空文本没有句子`() {
        assertTrue(TtsCharProgress.splitSentences("").isEmpty())
    }

    @Test
    fun `切句拼接严格等于原文`() {
        val text = "第一句。第二句！第三句？他说：“好。”最后一句……完"
        val sentences = TtsCharProgress.splitSentences(text)
        assertEquals(text, sentences.joinToString(""))
        assertTrue(sentences.size >= 5)
    }

    // ---- offsetFor 端点与夹取 ----

    @Test
    fun `端点与越界`() {
        val text = "一二三。四五。"
        assertEquals(0, TtsCharProgress.offsetFor(0, 1000, text))
        assertEquals(text.length, TtsCharProgress.offsetFor(1000, 1000, text))
        assertEquals(text.length, TtsCharProgress.offsetFor(2000, 1000, text))
        assertEquals(0, TtsCharProgress.offsetFor(-50, 1000, text))
    }

    @Test
    fun `空文本或无效时长退化为 0`() {
        assertEquals(0, TtsCharProgress.offsetFor(500, 1000, ""))
        assertEquals(0, TtsCharProgress.offsetFor(500, 0, "一二三。"))
        assertEquals(0, TtsCharProgress.offsetFor(500, -1000, "一二三。"))
    }

    @Test
    fun `句末停顿停在该句最后一个字`() {
        val text = "一二三。四五。"
        // 句子长度 [4,3]，总计 4+3+停顿3=10，pos/fraction 落在第一句停顿区 [4,7)
        assertEquals(3, TtsCharProgress.offsetFor(500, 1000, text))
        assertEquals(3, TtsCharProgress.offsetFor(699, 1000, text))
        // 刚跨到第二句首字
        assertEquals(4, TtsCharProgress.offsetFor(700, 1000, text))
        // 段末是最后一个字
        assertEquals(text.length - 1, TtsCharProgress.offsetFor(999, 1000, text))
    }

    @Test
    fun `进度单调不减且始终在文本范围内`() {
        val text = "第一句。第二句！第三句？他说：“好。”最后一句……完"
        var last = -1
        var pos = 0L
        while (pos <= 1200) {
            val offset = TtsCharProgress.offsetFor(pos, 1000, text)
            assertTrue("pos=$pos offset=$offset", offset >= last)
            assertTrue(offset in 0..text.length)
            last = offset
            pos += 25
        }
    }

    @Test
    fun `超长无标点段落`() {
        val text = "字".repeat(5000)
        var last = -1
        var pos = 0L
        while (pos <= 1000) {
            val offset = TtsCharProgress.offsetFor(pos, 1000, text)
            assertTrue(offset >= last)
            assertTrue(offset in 0..text.length)
            last = offset
            pos += 10
        }
    }

    @Test
    fun `纯标点开头不产生负偏移`() {
        val text = "……然后呢？"
        var pos = 0L
        while (pos <= 1000) {
            assertTrue(TtsCharProgress.offsetFor(pos, 1000, text) >= 0)
            pos += 10
        }
    }

    // ---- 句级插值 vs 整段均摊 ----

    @Test
    fun `句级插值比整段均摊更贴近真实朗读位置`() {
        // 句子长度 [13,5,19,6]，与 splitSentences 切出来的完全一致
        val text = "甲".repeat(12) + "。" + "乙".repeat(4) + "。" +
            "丙".repeat(18) + "。" + "丁".repeat(5) + "。"
        val lengths = TtsCharProgress.splitSentences(text).map { it.length }.toIntArray()
        assertEquals(listOf(13, 5, 19, 6), lengths.toList())

        val duration = 1000L
        var sentenceError = 0
        var averageError = 0
        for (percent in 10..90 step 10) {
            val position = duration * percent / 100
            // 真实位置：每句内每字 1 单位，句后停顿 3 单位（测试侧独立正向模拟，不复用 offsetFor）
            val truth = simulateRhythm(position, duration, lengths, pauseWeight = 3)
            val actual = TtsCharProgress.offsetFor(position, duration, text)
            val average = (position.toDouble() / duration * text.length).toInt()
            assertTrue(
                "percent=$percent truth=$truth actual=$actual",
                kotlin.math.abs(actual - truth) <= 1
            )
            sentenceError += kotlin.math.abs(actual - truth)
            averageError += kotlin.math.abs(average - truth)
        }
        assertTrue(
            "sentenceError=$sentenceError averageError=$averageError",
            sentenceError < averageError
        )
    }

    /**
     * 正向模拟真实朗读节奏，返回该时刻读到的字符偏移。
     *
     * 故意不复用 [TtsCharProgress.offsetFor]：一边是「按节奏推进」，一边是「按位置反推」，
     * 两边独立实现才能发现逆运算里的 off-by-one。
     */
    private fun simulateRhythm(
        positionMs: Long,
        durationMs: Long,
        lengths: IntArray,
        pauseWeight: Int,
    ): Int {
        val totalUnits = lengths.sum() + pauseWeight * (lengths.size - 1)
        if (totalUnits <= 0) return 0
        val units = positionMs.toDouble() / durationMs * totalUnits
        var start = 0.0
        var base = 0
        for (i in lengths.indices) {
            val length = lengths[i]
            val pause = if (i == lengths.lastIndex) 0 else pauseWeight
            val sentenceEnd = start + length
            val pauseEnd = sentenceEnd + pause
            if (units < pauseEnd) {
                val offset = (units - start).toInt().coerceIn(0, length - 1)
                return base + offset
            }
            start = pauseEnd
            base += length
        }
        return base - 1
    }
}
