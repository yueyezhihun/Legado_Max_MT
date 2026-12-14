package io.legado.app.model.xbsbridge

import android.content.Context
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.SearchBook
import io.legado.app.model.xbs.XbsBookSourceMapper
import io.legado.app.model.xbs.XbsCodec
import io.legado.app.model.xbs.XbsFeature
import io.legado.app.model.xbs.XbsSourceMaintenance
import io.legado.app.model.xbs.action.XbsKernelProvider
import io.legado.app.model.xbs.action.XbsWebBook

/**
 * `appMax` 版桥接实现：只是把主源集的接口**原样转调**到内核。
 *
 * 这里刻意不做任何业务判断（重命名、空结果、报告转错误都在 [XbsWebBook] 里），
 * 否则同一套语义会在两个地方各写一份，只会在某个包上表现不同。
 */
internal class XbsBridgeImpl : XbsBridge {

    override suspend fun search(
        source: BookSource,
        key: String,
        page: Int?,
        filter: ((name: String, author: String, kind: String?) -> Boolean)?,
    ): ArrayList<SearchBook> = XbsWebBook.searchAwait(source, key, page, filter)

    override suspend fun explore(
        source: BookSource,
        url: String,
        page: Int?,
    ): ArrayList<SearchBook> = XbsWebBook.exploreAwait(source, url, page)

    override suspend fun bookInfo(
        source: BookSource,
        book: Book,
        canReName: Boolean,
    ): Book = XbsWebBook.getBookInfoAwait(source, book, canReName)

    override suspend fun chapterList(
        source: BookSource,
        book: Book,
    ): Result<List<BookChapter>> = XbsWebBook.getChapterListAwait(source, book)

    override suspend fun chapterContent(
        source: BookSource,
        book: Book,
        chapter: BookChapter,
        needSave: Boolean,
    ): String = XbsWebBook.getContentAwait(source, book, chapter, needSave)

    override fun bindJsFallback(context: Context) {
        XbsKernelProvider.bindJsFallback(context)
    }

    override suspend fun refreshExploreMetadata() {
        XbsSourceMaintenance.refreshExploreMetadata()
    }

    override fun looksLikeXbs(bytes: ByteArray): Boolean = XbsCodec.looksLikeXbs(bytes)

    override fun importSources(bytes: ByteArray): List<BookSource> {
        // 总开关关闭时**不要**解包：解出来也是不能用的源，导入成功等于给了用户一个假象。
        XbsFeature.requireEnabled()
        return XbsBookSourceMapper.mapAll(XbsCodec.decodeToString(bytes))
    }
}
