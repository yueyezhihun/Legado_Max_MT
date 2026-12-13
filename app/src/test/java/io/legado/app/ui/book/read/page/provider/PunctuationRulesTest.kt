package io.legado.app.ui.book.read.page.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标点禁则字符分类的单元测试。
 *
 * [PunctuationRules] 是中文精排的语义边界：`ZhLayout` 在常规模式下依据它决定是否把字符
 * 下移（避头/避尾），在 `ignorePunctRules` 模式下则整体跳过这些判定。分类错一个字符，
 * 排版就会在该避头/避尾的位置漏判，而这类错误在真机上很难一眼看出来。
 */
class PunctuationRulesTest {

    @Test
    fun `全角收尾标点都能避头`() {
        listOf(
            "，", "。", "、", "．",              // 句读（含全角句点）
            "：", "；", "？", "！",              // 只避头、不参与挤压
            "…", "—", "·", "・",                // 省略号/破折号/间隔号：只避头
            "」", "』", "）", "》", "〉", "】", "〕", "〗", "］", "｝", // 收尾括号族
            "”", "’",                            // 收尾引号
        ).forEach { punct ->
            assertTrue("「$punct」应被识别为收尾标点", PunctuationRules.isPostPunctuation(punct))
        }
    }

    @Test
    fun `全角起首标点都能避尾`() {
        listOf(
            "「", "『", "（", "《", "〈", "【", "〔", "〖", "［", "｛", // 可压起首
            "“", "‘",                                          // 开引号：只避尾
        ).forEach { punct ->
            assertTrue("「$punct」应被识别为起首标点", PunctuationRules.isPrePunctuation(punct))
        }
    }

    @Test
    fun `半角标点默认仍参与禁则`() {
        assertTrue(PunctuationRules.LATIN_IN_CJK_RULES, "默认值必须为 true，否则既有书断行会突变")
        listOf(",", ".", "?", "!", ":", ";", ")", "]", "}", ">").forEach { punct ->
            assertTrue("「$punct」默认应参与避头", PunctuationRules.isNoLineStart(punct))
        }
        listOf("(", "<", "[", "{").forEach { punct ->
            assertTrue("「$punct」默认应参与避尾", PunctuationRules.isNoLineEnd(punct))
        }
    }

    @Test
    fun `关闭半角开关后只认全角标点`() {
        // 中文避头尾不受开关影响
        assertTrue(PunctuationRules.isNoLineStart("，", latinInCjkRules = false))
        assertTrue(PunctuationRules.isNoLineEnd("“", latinInCjkRules = false))
        // 半角标点在关掉开关后不再参与禁则
        listOf(",", ".", "?", "!", ":", ";", ")", "]", "}", ">").forEach { punct ->
            assertFalse("「$punct」关掉开关后不应避头", PunctuationRules.isNoLineStart(punct, false))
        }
        listOf("(", "<", "[", "{").forEach { punct ->
            assertFalse("「$punct」关掉开关后不应避尾", PunctuationRules.isNoLineEnd(punct, false))
        }
    }

    @Test
    fun `可压集合按 mtsk 分类且不含只避头标点`() {
        assertEquals(
            "可压收尾集合应与 mtsk closeSet 一致",
            setOf("，", "。", "、", "．", "」", "』", "）", "》", "〉", "】", "〕", "〗", "］", "｝"),
            PunctuationRules.COMPRESSIBLE_CLOSE,
        )
        assertEquals(
            "可压起首集合应与 mtsk openSet 一致",
            setOf("「", "『", "（", "《", "〈", "【", "〔", "〖", "［", "｛"),
            PunctuationRules.COMPRESSIBLE_OPEN,
        )
        // 只避头、不参与挤压的标点不能混进可压集合
        listOf("：", "；", "？", "！", "…", "—", "·", "・").forEach { punct ->
            assertTrue("「$punct」应避头", PunctuationRules.isNoLineStart(punct))
            assertFalse("「$punct」不应参与挤压", PunctuationRules.isCompressibleClose(punct))
        }
        // 开引号 `“ ‘` 只避尾，不算可压起首
        listOf("“", "‘").forEach { punct ->
            assertTrue("「$punct」应避尾", PunctuationRules.isNoLineEnd(punct))
            assertFalse("「$punct」不应参与挤压", PunctuationRules.isCompressibleOpen(punct))
        }
    }

    @Test
    fun `普通汉字与字母不参与禁则判定`() {
        listOf("春", "风", "a", "Z", "1", " ", "\n").forEach { ch ->
            assertFalse("「$ch」不应是收尾标点", PunctuationRules.isPostPunctuation(ch))
            assertFalse("「$ch」不应是起首标点", PunctuationRules.isPrePunctuation(ch))
        }
    }

    @Test
    fun `收尾与起首集合互不重叠`() {
        val overlap = PunctuationRules.NO_LINE_START intersect PunctuationRules.NO_LINE_END
        assertTrue("两个集合不应有交集，实际为：$overlap", overlap.isEmpty())
    }

    @Test
    fun `避头避尾集合包含各自的可压子集`() {
        assertTrue(
            "避头集合应包含可压收尾集合",
            PunctuationRules.NO_LINE_START.containsAll(PunctuationRules.COMPRESSIBLE_CLOSE),
        )
        assertTrue(
            "避尾集合应包含可压起首集合",
            PunctuationRules.NO_LINE_END.containsAll(PunctuationRules.COMPRESSIBLE_OPEN),
        )
    }

    @Test
    fun `禁则判定对多字符输入不误判`() {
        // ZhLayout 传入的是单个字符簇（见 measureTextSplit），但语义上是"集合命中"，
        // 多字符串不应命中，否则会把整段误判成标点。
        assertFalse(PunctuationRules.isPostPunctuation("，，"))
        assertFalse(PunctuationRules.isPrePunctuation("““"))
        assertFalse(PunctuationRules.isPostPunctuation("春。"))
        assertFalse(PunctuationRules.isPrePunctuation("春“"))
        assertFalse(PunctuationRules.isPostPunctuation(""))
        assertFalse(PunctuationRules.isPostPunctuation("……"))
        assertFalse(PunctuationRules.isPostPunctuation("——"))
    }
}
