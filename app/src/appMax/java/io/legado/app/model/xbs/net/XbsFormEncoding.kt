package io.legado.app.model.xbs.net

import java.nio.charset.Charset

/** `a=1&b=2` 里的一对字段。 */
typealias XbsFormField = Pair<String, String>

/**
 * 请求参数与表单的百分号编码（对位 iOS `XBSPercentEncoding` + `XBSFormEncoding`，
 * `Core/XBSKernel/Request/XBSRequest.swift:372-436`）。
 *
 * 两套字符集，别混用：
 * - `%@keyWord` / `%@filter` 占位符、以及表单字段在配了 `requestParamsEncode` 时，按
 *   「只剩 ASCII 字母数字与 `-._~` 原样」的严格集合转义；
 * - 没配字符集时，AFNetworking 的 `URLQueryAllowed` 再去掉 `:#[]@!$&'()*+,;=`，
 *   等价于「字母数字 + `-._~/` + `?`」原样，其余全部 `%XX`。
 */
object XbsFormEncoding {

    /**
     * 严格转义：`UNRESERVED` 之外全部按该字符集的字节写 `%XX`。
     *
     * @return `null` 表示该字符集表示不了这段文本（原生 CF 函数此时也返回 nil）。
     */
    fun escapeStrict(text: String, charset: Charset): String? {
        if (!charset.newEncoder().canEncode(text)) return null
        return escapeBytes(text.toByteArray(charset), ::isUnreserved)
    }

    /** 按 AFNetworking 的 `URLQueryAllowed` 去掉保留字符后转义，用于没配字符集的普通请求。 */
    fun escapeQuery(text: String): String =
        escapeBytes(text.toByteArray(Charsets.UTF_8), ::isQueryAllowed)

    /**
     * 把 [fields] 编成 `a=1&b=2`。
     *
     * @param charset 请求参数字符集；GBK 站点靠它把中文关键词送对。
     */
    fun query(fields: List<XbsFormField>, charset: Charset? = null): String =
        fields.joinToString("&") { (name, value) ->
            escapeField(name, charset) + "=" + escapeField(value, charset)
        }

    private fun escapeField(text: String, charset: Charset?): String {
        if (charset == null || charset == Charsets.UTF_8) return escapeQuery(text)
        return escapeStrict(text, charset) ?: escapeQuery(text)
    }

    /**
     * AFNetworking 的表单展开：每层字典按键排序，嵌套字典写成 `a[b]`，数组写成 `a[]`。
     *
     * 顺序必须稳定：原生用同一份展开结果既当请求体又当缓存键（`XBSRequest.swift:219-220`），
     * 顺序飘了缓存键就每次都不同。
     */
    fun flatten(params: Map<String, Any?>): List<XbsFormField> {
        val result = ArrayList<XbsFormField>()
        visit("", params, result)
        return result
    }

    private fun visit(prefix: String, value: Any?, out: MutableList<XbsFormField>) {
        when (value) {
            is Map<*, *> -> {
                val entries = value.entries
                    .map { (it.key?.toString() ?: "") to it.value }
                    .sortedBy { it.first }
                for ((key, subValue) in entries) {
                    val name = if (prefix.isEmpty()) key else "$prefix[$key]"
                    visit(name, subValue, out)
                }
            }

            is Iterable<*> -> for (item in value) out.add(keyFor(prefix) to valueOf(item))

            is Array<*> -> for (item in value) out.add(keyFor(prefix) to valueOf(item))

            null -> out.add(prefix to "")
            else -> out.add(prefix to value.toString())
        }
    }

    /** 数组元素一律写成 `a[]`（无下标的父键，如顶层直接是数组时退回 `[]`）。 */
    private fun keyFor(prefix: String): String = if (prefix.isEmpty()) "[]" else "$prefix[]"

    private fun valueOf(value: Any?): String = value?.toString() ?: ""

    private fun escapeBytes(bytes: ByteArray, keep: (Int) -> Boolean): String {
        val builder = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            if (keep(value)) {
                builder.append(value.toChar())
            } else {
                builder.append('%')
                builder.append(HEX[value shr 4])
                builder.append(HEX[value and 0x0F])
            }
        }
        return builder.toString()
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    private fun isUnreserved(byte: Int): Boolean =
        byte in 'a'.code..'z'.code || byte in 'A'.code..'Z'.code || byte in '0'.code..'9'.code ||
            byte == '-'.code || byte == '.'.code || byte == '_'.code || byte == '~'.code

    private fun isQueryAllowed(byte: Int): Boolean =
        isUnreserved(byte) || byte == '/'.code || byte == '?'.code
}
