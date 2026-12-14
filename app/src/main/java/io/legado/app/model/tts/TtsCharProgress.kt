package io.legado.app.model.tts

/**
 * 朗读进度 → 段内字符偏移的纯函数插值（T11）。
 *
 * ## 为什么不能整段均摊
 *
 * 整段均摊假设「每个字占同样长的时间」，但真实 TTS 在每个句末标点后都会停顿：
 * 停顿越靠前，整段均摊把后面的字算得越早，长段落里会明显「跳格」。所以先按标点切句，
 * 每句在时间轴上占「字数 + 固定停顿当量」，再在句内按字数线性均摊；句末停顿期间
 * 停在该句最后一个字上，不提前跳到下一句首字。
 *
 * ## 坐标系
 *
 * 这里的「偏移」一律是 [paragraphText] 的 **UTF-16 字符下标**（与章内字符偏移同口径），
 * 不涉及行/页/像素，所以重排版不影响它。
 *
 * 纯 Kotlin、无 Android 依赖，可直接在纯 JVM 单测里验证（见 `TtsCharProgressTest`）。
 */
object TtsCharProgress {

    /** 句末标点：切句锚点（需求要求至少覆盖这些） */
    private const val SENTENCE_END_CHARS = "。！？；…—.!?;"

    /** 句末标点后面可能跟着的收尾符号，归上一句（避免把「。”」切到下一句开头） */
    private const val CLOSING_CHARS = "”’」』）】》〉\"'"

    /**
     * 每个句末停顿折算成多少个字的时长。
     *
     * 取值只需相对合理：它决定「句级」相对「整段均摊」修正多少，不影响单调性与端点。
     * 3 约等于中文 TTS 一个短句停顿（几百毫秒）相对单字发音时长的量级。
     */
    private const val SENTENCE_PAUSE_WEIGHT = 3

    /**
     * 把段落按句末标点切分成句子，标点与紧随其后的收尾引号/括号留在前一句。
     *
     * 返回的片段按顺序拼接严格等于原文（不丢字符、不补空格），
     * 这样 [offsetFor] 的句内偏移可以直接当作原文下标使用。
     */
    fun splitSentences(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val sentences = ArrayList<String>()
        var start = 0
        var index = 0
        while (index < text.length) {
            if (text[index] in SENTENCE_END_CHARS) {
                var end = index + 1
                while (end < text.length &&
                    (text[end] in SENTENCE_END_CHARS || text[end] in CLOSING_CHARS)
                ) {
                    end++
                }
                sentences.add(text.substring(start, end))
                start = end
                index = end
            } else {
                index++
            }
        }
        if (start < text.length) {
            sentences.add(text.substring(start))
        }
        return sentences
    }

    /**
     * 按 [positionMs] / [durationMs] 反算段内字符偏移。
     *
     * - 0ms → 0；到 [durationMs] → [paragraphText].length（段末，不含）；中间单调不减；
     * - 空文本、[durationMs] <= 0 → 0（调用方据此不进入逐字模式）；
     * - 句末停顿期间停在该句最后一个字上，不提前跳到下一句首字。
     *
     * @param positionMs 当前播放位置（毫秒），允许越界（会被夹到 `[0, durationMs]`）
     * @param durationMs 本段音频总时长（毫秒）
     * @param paragraphText 本段送去合成的文本
     */
    fun offsetFor(positionMs: Long, durationMs: Long, paragraphText: String): Int {
        if (paragraphText.isEmpty() || durationMs <= 0L) return 0
        if (positionMs <= 0L) return 0
        if (positionMs >= durationMs) return paragraphText.length
        val sentences = splitSentences(paragraphText)
        if (sentences.isEmpty()) return 0
        var totalUnits = 0L
        sentences.forEachIndexed { index, sentence ->
            totalUnits += sentence.length
            // 最后一句后面没有停顿：音频在这里结束，再留停顿会把整段进度往后推
            if (index < sentences.lastIndex) {
                totalUnits += SENTENCE_PAUSE_WEIGHT
            }
        }
        if (totalUnits <= 0L) return 0
        // 把播放位置换算到「字数 + 停顿」的时间轴上，再逐句定位
        val units = positionMs.toDouble() / durationMs * totalUnits
        var sentenceStart = 0.0
        var charBase = 0
        for (sentence in sentences) {
            val charUnits = sentence.length.toDouble()
            val sentenceEnd = sentenceStart + charUnits
            val pauseEnd = sentenceEnd + SENTENCE_PAUSE_WEIGHT
            if (units < pauseEnd) {
                // 句内按字数线性；越过句末（句末停顿）时夹在最后一个字上，
                // 不提前跳到下一句首字
                val offsetInSentence = (units - sentenceStart).toInt()
                    .coerceIn(0, sentence.length - 1)
                return (charBase + offsetInSentence).coerceIn(0, paragraphText.length - 1)
            }
            sentenceStart = pauseEnd
            charBase += sentence.length
        }
        return (paragraphText.length - 1).coerceAtLeast(0)
    }
}
