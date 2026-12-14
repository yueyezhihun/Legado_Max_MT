package io.legado.app.model.tts

import java.util.concurrent.ConcurrentHashMap

/**
 * 「下一段音频什么时候开始预取」的纯逻辑（T12 边下边播）。
 *
 * ## 为什么需要它
 *
 * 在线朗读按段落合成音频，顺序下载器在同一条协程里逐段请求。服务商慢的时候，
 * 当前段快播完了、下一段还在合成，播放器就停在「上一段已结束、下一段还没进列表」的空档里。
 * 这里把「当前段播放到八成」当成预取信号：单独为下一段发一次请求，让它提前合成；
 * 预取失败不打断朗读——顺序下载器随后仍会把它补上（回退顺序加载）。
 *
 * ## 只做判定
 *
 * 这里不碰播放器、不碰文件：只回答「此刻该不该预取」并记住「已经为哪一段预取过」，
 * 所以能直接在纯 JVM 单测里验证（见 `TtsAudioPrefetchTest`）。
 *
 * 判定（主线程）与失败回报（IO 线程）会并发访问状态：可见性用 `@Volatile`，
 * 失败集合用并发集合，避免「已经失败过的段又被预取一次」这种重复扣费。
 */
class TtsAudioPrefetch(private val triggerPercent: Int = DEFAULT_TRIGGER_PERCENT) {

    /** 已经触发过预取的播放段下标（[NO_INDEX] = 还没触发过） */
    @Volatile
    private var triggeredFor: Int = NO_INDEX

    /** 预取失败过的目标段：不再重试，交给顺序下载兜底 */
    private val failedTargets: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /**
     * 纯判定：此刻是否该为 `playIndex + 1` 段发起预取。
     *
     * 条件：本段总时长已知（流式/无声音频拿不到时长时为 `<= 0`）、播放位置已过
     * `triggerPercent` 比例、目标段在本次朗读列表范围内、本段还没触发过、目标段没失败过。
     *
     * 比例用整数百分比比较（`position * 100 >= duration * percent`），避免浮点在
     * 「正好 80%」这一点上因为 0.8f 的二进制误差判成没到。
     *
     * 本方法**不**改变状态：调用方确认要发请求后再调 [markTriggered]，
     * 否则「刚好这一瞬拿不到 httpTTS」之类的提前返回会把本段永久锁死在不预取的状态。
     *
     * @param playIndex 当前正在播放的段下标
     * @param positionMs 当前播放位置（毫秒）
     * @param durationMs 本段音频总时长（毫秒）
     * @param lastIndex 本次朗读列表的最后一段下标
     */
    fun shouldPrefetch(
        playIndex: Int,
        positionMs: Long,
        durationMs: Long,
        lastIndex: Int,
    ): Boolean {
        if (playIndex < 0) return false
        val target = playIndex + 1
        if (target > lastIndex) return false
        if (durationMs <= 0L || positionMs <= 0L) return false
        if (triggeredFor == playIndex) return false
        if (target in failedTargets) return false
        return positionMs * 100L >= durationMs * triggerPercent
    }

    /** 记下「这一段的预取已经发出去了」，同一段不再重复触发 */
    fun markTriggered(playIndex: Int) {
        triggeredFor = playIndex
    }

    /** 记下某段预取失败，之后不再为它单独请求（顺序下载仍会加载它） */
    fun markFailed(targetIndex: Int) {
        failedTargets.add(targetIndex)
    }

    /** 换书、换章、变速后重置：新一批音频要重新允许预取 */
    fun reset() {
        triggeredFor = NO_INDEX
        failedTargets.clear()
    }

    companion object {
        /** 当前段播到八成时开始预取下一段：留两成时间给服务商返回 */
        const val DEFAULT_TRIGGER_PERCENT = 80

        private const val NO_INDEX = Int.MIN_VALUE
    }
}
