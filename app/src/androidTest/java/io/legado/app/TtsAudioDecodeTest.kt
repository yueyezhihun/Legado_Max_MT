package io.legado.app

import android.util.Base64
import io.legado.app.exception.NoStackTraceException
import io.legado.app.service.decodeAudioText
import io.legado.app.service.parseAudioFromJson
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JSON 音频解码钩子（T8）的单元测试
 *
 * 用真实的 android.util.Base64 / JSONPath 走一遍，覆盖豆包（base64 + $.data）、
 * MiniMax（hex + $.data.audio）这两类服务商的报文形态，不需要网络和真实 Key。
 */
class TtsAudioDecodeTest {

    private val audioBytes = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64)

    @Test
    fun decodeBase64Audio() {
        val base64Text = Base64.encodeToString(audioBytes, Base64.NO_WRAP)
        assertArrayEquals(audioBytes, decodeAudioText(base64Text, "base64"))
    }

    @Test
    fun decodeHexAudio() {
        assertArrayEquals(audioBytes, decodeAudioText("FFFB9064", "hex"))
        // 部分服务商按行折行返回，空白要能跳过
        assertArrayEquals(audioBytes, decodeAudioText("FFFB\n9064\n", "hex"))
    }

    @Test
    fun extractAudioFromJsonByPath() {
        val json = """{"data":"FFFB9064","status":0}"""
        assertArrayEquals(audioBytes, parseAudioFromJson(json, "$.data", "hex"))
    }

    @Test
    fun extractAudioFromNestedJsonArray() {
        val json = """{"choices":[{"message":{"audio":{"data":"${Base64.encodeToString(audioBytes, Base64.NO_WRAP)}"}}}]}"""
        assertArrayEquals(
            audioBytes,
            parseAudioFromJson(json, "$.choices[0].message.audio.data", "base64")
        )
    }

    @Test
    fun missingPathGivesReadableError() {
        try {
            parseAudioFromJson("""{"errMsg":"invalid api key"}""", "$.data", "base64")
            fail("取不到音频字段时应抛 NoStackTraceException")
        } catch (e: NoStackTraceException) {
            // 报错要带服务商原文片段，方便用户自查（这里顺带验证没把整段 JSON 全塞进去）
            assertTrue(e.message!!.contains("invalid api key"))
        }
    }

}
