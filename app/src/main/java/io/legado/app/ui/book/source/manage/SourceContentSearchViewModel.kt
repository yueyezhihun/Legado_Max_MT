package io.legado.app.ui.book.source.manage

import android.app.Application
import com.google.gson.JsonObject
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.model.xbs.isXbsSource
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.stackTraceStr
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.writeToOutputStream
import java.io.File
// 搜索来源内容逻辑
class SourceContentSearchViewModel(application: Application) : BaseViewModel(application) {

    fun loadSources(enabledOnly: Boolean, callback: (List<Triple<String, String, JsonObject>>) -> Unit) {
        execute {
            // XBS 源一条规则字段都没有：列进「规则内容搜索」只会把 xbsRaw 那一大坨密文
            // 卷进去，搜任何字符串都可能命中它。所以这里就不列出来。
            val sources = if (enabledOnly) {
                appDb.bookSourceDao.getAllSources().filter { it.enabled && !it.isXbsSource() }
            } else {
                appDb.bookSourceDao.getAllSources().filterNot { it.isXbsSource() }
            }
            sources.map { source ->
                Triple(
                    source.bookSourceName,
                    source.bookSourceUrl,
                    GSON.toJsonTree(source).asJsonObject
                )
            }
        }.onSuccess {
            callback(it ?: emptyList())
        }.onError {
            callback(emptyList())
        }
    }

    fun exportSources(sourceUrls: List<String>, success: (File) -> Unit) {
        execute {
            val sources = appDb.bookSourceDao.getAllSources().filter {
                it.bookSourceUrl in sourceUrls
            }.filterNot { it.isXbsSource() }
            val path = "${context.filesDir}/shareBookSource.json"
            FileUtils.delete(path)
            val file = FileUtils.createFileWithReplace(path)
            file.outputStream().buffered().use { out ->
                GSON.writeToOutputStream(out, sources)
            }
            file
        }.onSuccess {
            if (it != null) success(it)
        }.onError {
            context.toastOnUi(it.stackTraceStr)
        }
    }
}
