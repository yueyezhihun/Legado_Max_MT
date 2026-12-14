package io.legado.app.model.tts

import io.legado.app.constant.PreferKey
import io.legado.app.utils.getPrefBoolean
import splitties.init.appCtx

/**
 * 朗读中「正在读的那一段」的**字符区间**。
 *
 * ## 为什么只存偏移，不存行号/页号
 *
 * 这是本功能唯一的正确性支点：阅读界面会因字号、行距、字体、精排档变化而**整章重排**，
 * 行与页的编号会全部作废，只有「第 N 个字符」是不变量。mtsk 花大量代码换来的正是这一点，
 * 我们直接按偏移存储，重排后重新映射即可，不需要任何像素/行号缓存。
 *
 * ## 谁写谁读
 *
 * - 写：[io.legado.app.service.BaseReadAloudService] 在朗读推进时更新；暂停/停止/换书时清空。
 * - 读：正文章节排版（`TextChapterLayout` 的逐字循环）按 [hit] 判断是否落在朗读段内。
 *
 * 线程：服务在 IO 线程写、布局在排版线程读，所以字段全部 `@Volatile`，
 * 并且只暴露「快照式」读取——不要在这里做跨字段的原子性假设（错一帧无害）。
 */
object ReadAloudHighlight {

    @Volatile
    private var bookUrl: String? = null

    @Volatile
    private var chapterIndex: Int = -1

    @Volatile
    private var start: Int = -1

    @Volatile
    private var end: Int = -1

    /** 段级高亮是否启用（设置项，默认开）。关掉时 [hit] 恒 false，零额外开销。 */
    fun enabled(): Boolean = runCatching {
        appCtx.getPrefBoolean(PreferKey.readAloudHighlight, true)
    }.getOrDefault(true)

    /**
     * 更新当前朗读段。
     *
     * @param start 段首在**章内**的字符偏移
     * @param end 段尾（不含），必须 `> start`
     */
    fun update(url: String, index: Int, start: Int, end: Int) {
        if (!enabled() || start < 0 || end <= start) return
        bookUrl = url
        chapterIndex = index
        this.start = start
        this.end = end
    }

    /** 停止/暂停/换书时清空，避免高亮残留在旧章节上。 */
    fun clear() {
        bookUrl = null
        chapterIndex = -1
        start = -1
        end = -1
    }

    /** 该章该字符是否正在被朗读。章节号不符直接 false（换书/换章不误命中）。 */
    fun hit(index: Int, charIndex: Int): Boolean {
        if (!enabled()) return false
        if (index != chapterIndex) return false
        val s = start
        val e = end
        return s >= 0 && charIndex in s until e
    }

    /**
     * 书 + 章都匹配时返回当前朗读区间；否则 `null`。
     *
     * 排版期（逐行挂底色）与运行期（重绘当前页）共用这一个入口，
     * 保证两处判定口径一致；返回值就是**章内字符偏移**，不夹带任何行/页信息。
     */
    fun rangeFor(url: String, index: Int): IntRange? {
        if (!enabled()) return null
        if (index != chapterIndex) return null
        val book = bookUrl ?: return null
        if (book != url) return null
        val s = start
        val e = end
        return if (s >= 0 && e > s) s until e else null
    }

    /** 当前朗读区间（调试/测试用）；没有时返回 `null`。 */
    fun range(): IntRange? {
        val s = start
        val e = end
        return if (chapterIndex >= 0 && s >= 0 && e > s) s until e else null
    }

    /**
     * 纯函数：字符区间是否与页 `[pageStart, pageEnd)` 相交。
     *
     * 不读偏好、不碰任何状态，专供「偏移 → 当前页是否命中」的纯 JVM 单测。
     */
    fun intersects(range: IntRange?, pageStart: Int, pageEnd: Int): Boolean {
        if (range == null || pageEnd <= pageStart) return false
        return range.first < pageEnd && range.last >= pageStart
    }
}
