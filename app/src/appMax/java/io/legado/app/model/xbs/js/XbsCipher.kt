package io.legado.app.model.xbs.js

import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 对称解密（`nativeTool` 的 AES 四个入口 + `Base64DecodeToString` 共用）。
 *
 * ## key / iv 的补齐规则照抄 iOS
 *
 * `XBSNativeTool.swift:233-238` → `CryptoBridge.swift:511-531`，不是「key 必须正好 16 字节」：
 *
 * - key：AES 取 `[16,24,32]` 里第一个 **≥ key 字节数** 的长度，再**截断或补 0** 到该长度
 *   （`String(repeating:"0")` 意义上的 0 字节）。所以脚本传 `"1234567890123456"` 可用，
 *   传 `"key"` 也可用（补 13 个 0）—— 这是香色源里大量「短 key」能跑通的原因。
 * - iv：CBC 下同样补/截到块长（AES=16），**空 iv 等于全 0 的 16 字节**。
 *   iOS 的原话是 `normalizedSymmetricIV`，行为完全一致。别改成 `IvParameterSpec` 直接抛异常。
 *
 * ## transformation 的宽松解释
 *
 * 脚本写的是 Java 名（`"AES/CBC/PKCS5Padding"`），但也有源写 `PKCS7Padding`。
 * Android 的 BC provider 认 `PKCS5Padding`，`PKCS7Padding` 在 AES/DES 上与之等价，
 * 这里统一改写；缺失的段按 `CBC` / `PKCS5Padding` 补。非法名字一律 `null`，**不抛异常**
 * （契约 `XbsNativeToolApi.kt:99` 的要求：一条规则不该因为加密参数写错就打断整条管道）。
 */
internal object XbsCipher {

    const val DEFAULT_TRANSFORMATION = "AES/CBC/PKCS5Padding"

    private const val AES_BLOCK = 16
    private const val DES_BLOCK = 8
    private const val AES_GCM_TAG_BITS = 128

    /**
     * @return 明文；任何失败（算法名非法、key 缺、解密异常、填充错）都返回 `null`
     */
    fun decrypt(
        data: ByteArray?,
        key: String?,
        iv: String?,
        transformation: String? = DEFAULT_TRANSFORMATION,
    ): ByteArray? {
        if (data == null || data.isEmpty()) return null
        val keyBytes = key?.toByteArray(Charsets.UTF_8) ?: return null
        val parts = (transformation?.trim().takeUnless { it.isNullOrEmpty() } ?: DEFAULT_TRANSFORMATION)
            .uppercase(Locale.ROOT)
            .split("/")
        val algorithm = parts[0]
        val mode = parts.getOrNull(1) ?: "CBC"
        val padding = normalizePadding(parts.getOrNull(2), algorithm)
        val blockSize = when {
            algorithm.startsWith("AES") -> AES_BLOCK
            algorithm.startsWith("DES") -> DES_BLOCK
            else -> AES_BLOCK
        }
        return try {
            val javaTransformation = if (parts.size <= 1) algorithm else "$algorithm/$mode/$padding"
            val cipher = Cipher.getInstance(javaTransformation)
            val secret = SecretKeySpec(normalizeKey(keyBytes, algorithm), algorithm)
            val ivBytes = iv?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            when {
                mode == "ECB" -> cipher.init(Cipher.DECRYPT_MODE, secret)
                mode == "GCM" -> {
                    // GCM 的 nonce 长度不是块长，按原样用（iOS 也是 AES.GCM.Nonce(data: iv)）
                    if (ivBytes.isEmpty()) return null
                    cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(AES_GCM_TAG_BITS, ivBytes))
                }

                else -> cipher.init(
                    Cipher.DECRYPT_MODE,
                    secret,
                    IvParameterSpec(padOrTruncate(ivBytes, blockSize)),
                )
            }
            cipher.doFinal(data)
        } catch (e: Exception) {
            null
        }
    }

    /** `PKCS7Padding` / `PKCS5Padding` 统一成 Android 认的那个；缺失补默认。 */
    private fun normalizePadding(raw: String?, algorithm: String): String = when {
        raw.isNullOrEmpty() -> "PKCS5Padding"
        raw.contains("PKCS7") || raw.contains("PKCS5") -> "PKCS5Padding"
        raw.contains("NOPADDING") || raw.contains("NO_PADDING") -> "NoPadding"
        // GCM 只接受 NoPadding；脚本若写别的就直接让其失败（getInstance 会抛，被外层吃掉）
        algorithm.startsWith("AES") && raw == "NONE" -> "NoPadding"
        else -> raw
    }

    private fun normalizeKey(keyBytes: ByteArray, algorithm: String): ByteArray = when {
        algorithm == "DES" -> padOrTruncate(keyBytes, DES_BLOCK)
        algorithm == "DESEDE" || algorithm == "3DES" || algorithm == "TRIPLEDES" ->
            when (keyBytes.size) {
                8 -> keyBytes + keyBytes + keyBytes
                16 -> keyBytes + keyBytes.copyOf(8)
                else -> padOrTruncate(keyBytes, 24)
            }

        algorithm.startsWith("AES") -> {
            val length = listOf(16, 24, 32).firstOrNull { keyBytes.size <= it } ?: 32
            padOrTruncate(keyBytes, length)
        }

        else -> keyBytes
    }

    /** 截断或补 0 到 [length]（iOS `normalizedSymmetricKey` / `normalizedSymmetricIV` 同义）。 */
    private fun padOrTruncate(bytes: ByteArray, length: Int): ByteArray = when {
        bytes.size == length -> bytes
        bytes.size > length -> bytes.copyOf(length)
        else -> bytes + ByteArray(length - bytes.size)
    }
}
