package io.legado.app.ui.association

import com.google.gson.JsonObject
import com.google.gson.JsonSyntaxException
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.data.entities.BookSource
import io.legado.app.exception.NoStackTraceException
import io.legado.app.model.xbs.XbsBookSourceMapper
import io.legado.app.model.xbs.XbsFeature
import io.legado.app.model.xbs.XbsCodec
import io.legado.app.model.xbs.XbsFormatException
import io.legado.app.model.jsSource.JsSourceConfig
import io.legado.app.model.jsSource.JsSourceUpsert
import io.legado.app.utils.GSON
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.Reader
import java.io.SequenceInputStream
import java.nio.charset.StandardCharsets

/**
 * 文件 / 网络 / 粘贴共用的书源导入解析。
 *
 * 关键约定：首字符不是 `[` / `{` 的一律当作**单文件 JS 书源**（这正是 `.js` 网址与本地 `.js` 文件
 * 能导入的原因）；JSON 一次只反序列化一条，绝不把整个合集变成字符串。
 *
 * `.xbs`（香色闺阁二进制源）走 [readBookSourceImportFromBytes]：必须先拿到字节试解，
 * 否则会被 `bufferedReader()` 按 UTF-8 解成乱码。本函数只处理已经确定是**文本**的内容。
 */
internal suspend fun readBookSourceImport(
    input: Reader,
    allowSourceUrls: Boolean,
    onSource: (BookSource) -> Unit,
    onSourceUrl: suspend (String) -> Unit,
): Int {
    val reader = input.buffered()
    var first: Int
    do {
        currentCoroutineContext().ensureActive()
        reader.mark(1)
        first = reader.read()
    } while (first != -1 && (first.toChar().isWhitespace() || first == 0xfeff))
    if (first == -1) throw NoStackTraceException("书源内容为空")
    reader.reset()
    if (first != '['.code && first != '{'.code) {
        val script = readBoundedSourceScript(reader)
        JsSourceUpsert.validatePayload(script)?.let {
            throw NoStackTraceException(
                if (it == JsSourceUpsert.PayloadIssue.EMPTY) {
                    "JS 书源内容为空"
                } else {
                    "JS 书源不能超过 1 MiB"
                },
            )
        }
        onSource(withTimeout(30_000L) { JsSourceConfig.extract(script, currentCoroutineContext()) })
        return 0
    }
    val json = JsonReader(reader).apply { strictness = Strictness.LENIENT }
    fun emit(source: BookSource?) {
        if (source == null) throw JsonSyntaxException("书源列表不能存在 null 元素")
        if (source.bookSourceUrl.isEmpty()) throw NoStackTraceException("不是书源")
        onSource(source)
    }
    if (json.peek() == JsonToken.BEGIN_ARRAY) {
        var accepted = 0
        var skipped = 0
        json.beginArray()
        while (json.hasNext()) {
            currentCoroutineContext().ensureActive()
            val source = GSON.fromJson<BookSource>(json, BookSource::class.java)
            // 合集中的空地址记录不影响其它书源；语法、类型和 null 错误仍正常抛出。
            if (source != null && source.bookSourceUrl.isEmpty()) {
                skipped++
            } else {
                emit(source)
                accepted++
            }
        }
        json.endArray()
        if (json.peek() != JsonToken.END_DOCUMENT) throw JsonSyntaxException("书源 JSON 尾部存在多余内容")
        if (accepted == 0 && skipped > 0) throw NoStackTraceException("不是书源：所有记录的书源地址均为空")
        return skipped
    } else if (allowSourceUrls) {
        // 此处最多一条源或一个链接包装对象，不构建整个书源数组的 JSON 树。
        val root = GSON.fromJson<JsonObject>(json, JsonObject::class.java)
        val urls = root.get("sourceUrls")
        if (urls?.isJsonArray == true) {
            for (url in urls.asJsonArray) {
                currentCoroutineContext().ensureActive()
                onSourceUrl(url.asString)
            }
        } else {
            emit(GSON.fromJson(root, BookSource::class.java))
        }
    } else {
        emit(GSON.fromJson<BookSource>(json, BookSource::class.java))
    }
    if (json.peek() != JsonToken.END_DOCUMENT) throw JsonSyntaxException("书源 JSON 尾部存在多余内容")
    return 0
}

/** 判定文本/二进制时一次读进内存的探测头部；[replayText] 会把这段接回原流，不丢字节。 */
private const val HEAD_PROBE_BYTES = 64 * 1024

/** 非文本通路（二进制）允许进内存的上限；JS 源另有自身 1 MiB 的限制。 */
private const val NON_TEXT_MAX_BYTES = 4 * 1024 * 1024

/** `.xbs` 解不开 / 形状不对时给用户的一句话错误。 */
private const val INVALID_XBS_MESSAGE = "不是有效的 XBS 书源文件"

/**
 * 文件 / 网络共用的**字节**入口：先判 `.xbs`，再按文本交给 [readBookSourceImport]。
 *
 * 为什么必须走字节：`.xbs` 是 XXTEA 二进制容器，改动前的 `bufferedReader()` 会按 UTF-8
 * 把字节解成乱码，数据在导入瞬间就永久损坏，且**没有任何报错**——只是「书源里没有规则」。
 *
 * 为什么不能一律读成 ByteArray 再解析：现有的 JSON 合集是流式反序列化的（一次只解一条），
 * 整包进内存会让大合集文件的内存占用从常数级变成全文件级。所以这里按头部判定分支：
 *
 * 1. 头部就读完了整个内容（`< 64 KiB`，`.xbs` 都是这个量级）→ 直接试解，命中即 XBS；
 * 2. 头部是合法 UTF-8（JSON 源 / JSON 合集 / JS 单文件源）→ 头部接回流后面**原样流式**
 *    交给老解析器，三个老入口的行为与改动前完全一致；
 * 3. 头部含 U+FFFD（真二进制）→ 读完剩余内容再试解；解不开就是「不是有效的 XBS 书源文件」。
 *
 * 判定顺序固定为 **XBS → JSON → JS**：老解析器「首字符不是 `[`/`{` 就当 JS 源」的分支只有
 * 在确认不是 XBS 之后才会到达，`.xbs` 不会再掉进 JS 分支被报「内容为空 / 超 1 MiB」。
 */
internal suspend fun readBookSourceImportFromBytes(
    input: InputStream,
    allowSourceUrls: Boolean,
    onSource: (BookSource) -> Unit,
    onSourceUrl: suspend (String) -> Unit,
): Int {
    val head = readHead(input, HEAD_PROBE_BYTES)
    if (head.size < HEAD_PROBE_BYTES && XbsCodec.looksLikeXbs(head)) {
        // 功能关掉时**不要**解包：解出来也是不能用的源，导入成功等于给了用户一个假象。
        XbsFeature.requireEnabled()
        return readXbsImport(head, onSource)
    }
    if (!String(head, StandardCharsets.UTF_8).contains('\uFFFD')) {
        return replayText(head, input).use {
            readBookSourceImport(it, allowSourceUrls, onSource, onSourceUrl)
        }
    }
    val bytes = head + input.readBounded(NON_TEXT_MAX_BYTES)
    // 头部已确认不是 UTF-8 文本，解不开 XBS 就是别的二进制文件，不要掉进 JS 分支
    if (!XbsCodec.looksLikeXbs(bytes)) {
        throw NoStackTraceException(INVALID_XBS_MESSAGE)
    }
    return readXbsImport(bytes, onSource)
}

/**
 * `.xbs` 字节 → 若干书源。解不开统一给中文错误，绝不返回半截数据
 * （[XbsCodec.decode] 内部已用尾部长度字段做完整性校验）。
 */
private suspend fun readXbsImport(bytes: ByteArray, onSource: (BookSource) -> Unit): Int {
    val sources = try {
        XbsBookSourceMapper.mapAll(XbsCodec.decodeToString(bytes))
    } catch (_: XbsFormatException) {
        throw NoStackTraceException(INVALID_XBS_MESSAGE)
    }
    for (source in sources) {
        currentCoroutineContext().ensureActive()
        onSource(source)
    }
    return 0
}

/** 读满 [limit] 字节；不足说明已到结尾，返回实际读到的部分。 */
private fun readHead(input: InputStream, limit: Int): ByteArray {
    val buffer = ByteArray(limit)
    var size = 0
    while (size < limit) {
        val count = input.read(buffer, size, limit - size)
        if (count < 0) break
        size += count
    }
    return if (size == limit) buffer else buffer.copyOf(size)
}

/** 把已读出的头部接回原流，交给文本解析器继续流式读取。 */
private fun replayText(head: ByteArray, rest: InputStream?): Reader {
    val merged = if (rest == null) {
        ByteArrayInputStream(head)
    } else {
        SequenceInputStream(ByteArrayInputStream(head), rest)
    }
    return merged.reader().buffered()
}

/** 读完剩余字节，超过 [limit] 立即失败，避免一份超大二进制把内存吃光。 */
private fun InputStream.readBounded(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        total += count
        if (total > limit) throw NoStackTraceException("书源文件不能超过 ${limit / 1024 / 1024} MiB")
        out.write(buffer, 0, count)
    }
    return out.toByteArray()
}

/** 保留原先 trim 后的 JS 大小规则；超长尾部空白不占据无限缓冲。 */
private suspend fun readBoundedSourceScript(reader: Reader): String {
    val limit = JsSourceUpsert.MAX_SOURCE_BYTES
    val text = StringBuilder()
    val buffer = CharArray(8192)
    var position = 0L
    var end = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = reader.read(buffer)
        if (count == -1) break
        for (index in 0 until count) {
            val char = buffer[index]
            if (position < limit) text.append(char)
            if (!char.isWhitespace()) {
                if (position >= limit) throw NoStackTraceException("JS 书源不能超过 1 MiB")
                end = text.length
            }
            position++
        }
    }
    return text.substring(0, end)
}
