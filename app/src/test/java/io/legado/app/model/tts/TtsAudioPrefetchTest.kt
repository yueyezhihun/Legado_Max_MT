package io.legado.app.model.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读「下一段预取」触发判定的纯 JVM 测试。
 *
 * 只测 [TtsAudioPrefetch] 这个纯逻辑：决定什么时候为下一段提前发请求。
 * 真正的请求、落盘与播放由 `HttpReadAloudService` 负责，属于 Android 依赖，由真机验证。
 */
class TtsAudioPrefetchTest {

    private val lastIndex = 9

    @Test
    fun `播到八成才触发`() {
        val prefetch = TtsAudioPrefetch()
        assertFalse("799/1000 不到八成，不该触发", prefetch.shouldPrefetch(0, 799L, 1000L, lastIndex))
        assertTrue("正好八成应该触发", prefetch.shouldPrefetch(0, 800L, 1000L, lastIndex))
    }

    @Test
    fun `同一段只触发一次`() {
        val prefetch = TtsAudioPrefetch()
        assertTrue(prefetch.shouldPrefetch(3, 900L, 1000L, lastIndex))
        prefetch.markTriggered(3)
        assertFalse(prefetch.shouldPrefetch(3, 950L, 1000L, lastIndex))
        assertFalse(prefetch.shouldPrefetch(3, 999L, 1000L, lastIndex))
    }

    @Test
    fun `判定本身不消费触发状态`() {
        val prefetch = TtsAudioPrefetch()
        // 只判定、不 markTriggered：下一轮还能再判定（调用方可能因为拿不到 httpTTS 提前返回）
        assertTrue(prefetch.shouldPrefetch(0, 900L, 1000L, lastIndex))
        assertTrue(prefetch.shouldPrefetch(0, 900L, 1000L, lastIndex))
    }

    @Test
    fun `换段后重新允许预取`() {
        val prefetch = TtsAudioPrefetch()
        assertTrue(prefetch.shouldPrefetch(3, 900L, 1000L, lastIndex))
        prefetch.markTriggered(3)
        assertTrue(prefetch.shouldPrefetch(4, 900L, 1000L, lastIndex))
    }

    @Test
    fun `最后一段没有下一段可预取`() {
        val prefetch = TtsAudioPrefetch()
        assertFalse(prefetch.shouldPrefetch(lastIndex, 1000L, 1000L, lastIndex))
    }

    @Test
    fun `时长未知时不触发`() {
        val prefetch = TtsAudioPrefetch()
        assertFalse(prefetch.shouldPrefetch(0, 500L, 0L, lastIndex))
        assertFalse(prefetch.shouldPrefetch(0, 500L, -1L, lastIndex))
    }

    @Test
    fun `起点与越界位置不触发`() {
        val prefetch = TtsAudioPrefetch()
        assertFalse(prefetch.shouldPrefetch(0, 0L, 1000L, lastIndex))
        assertFalse(prefetch.shouldPrefetch(-1, 900L, 1000L, lastIndex))
    }

    @Test
    fun `失败过的目标段不再重试`() {
        val prefetch = TtsAudioPrefetch()
        prefetch.markFailed(1)
        assertFalse(prefetch.shouldPrefetch(0, 900L, 1000L, lastIndex))
        // 别的一段不受影响
        assertTrue(prefetch.shouldPrefetch(4, 900L, 1000L, lastIndex))
    }

    @Test
    fun `重置后允许重新预取`() {
        val prefetch = TtsAudioPrefetch()
        prefetch.markFailed(1)
        prefetch.markTriggered(0)
        assertFalse(prefetch.shouldPrefetch(0, 900L, 1000L, lastIndex))
        prefetch.reset()
        assertTrue(prefetch.shouldPrefetch(0, 900L, 1000L, lastIndex))
    }
}
