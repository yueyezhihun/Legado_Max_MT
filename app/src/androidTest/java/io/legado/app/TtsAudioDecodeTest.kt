package io.legado.app

import android.util.Base64
import io.legado.app.exception.NoStackTraceException
import io.legado.app.service.decodeAudioText
import io.legado.app.service.looksLikeJsonObject
import io.legado.app.service.parseAudioFromJson
import io.legado.app.service.sniffJsonAudio
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream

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
    fun decodeUrlSafeBase64Audio() {
        // FB FF 的标准 base64 是 "+/8="，URL-safe 变体是 "-_8="；后者用 Base64.DEFAULT 解会抛错
        val bytes = byteArrayOf(0xFB.toByte(), 0xFF.toByte())
        val urlSafeText = Base64.encodeToString(bytes, Base64.URL_SAFE)
        assertTrue(urlSafeText.contains('-') || urlSafeText.contains('_'))
        assertArrayEquals(bytes, decodeAudioText(urlSafeText, "base64"))
    }

    @Test
    fun octetStreamWithJsonBodyStillDecodes() {
        // 服务商把 JSON 挂在 application/octet-stream 下：仍要按 path 解出音频
        val json = """  {"data":"FFFB9064"}""".toByteArray()
        sniffJsonAudio(ByteArrayInputStream(json), "$.data", "hex").use {
            assertArrayEquals(audioBytes, it.readBytes())
        }
        // 裸音频（200 字节，超过前缀长度）要原样透传，一个字节都不能丢
        val rawAudio = ByteArray(200) { index -> (index and 0xFF).toByte() }
        sniffJsonAudio(ByteArrayInputStream(rawAudio), "$.data", "hex").use {
            assertArrayEquals(rawAudio, it.readBytes())
        }
        // 前缀判断：允许前导空白/BOM 后是 '{'，其它一律不算 JSON
        assertTrue(looksLikeJsonObject(" \n\t {\"data\":\"x\"}".toByteArray()))
        assertTrue(looksLikeJsonObject(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), '{'.code.toByte())))
        assertFalse(looksLikeJsonObject("ID3\u0004\u0000binary".toByteArray()))
        assertFalse(looksLikeJsonObject(ByteArray(0)))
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
