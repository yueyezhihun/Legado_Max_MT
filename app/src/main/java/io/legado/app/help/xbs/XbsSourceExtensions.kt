package io.legado.app.help.xbs

import io.legado.app.data.entities.BookSource

/**
 * 判断一个书源是否为香色闺阁（XBS）书源。
 *
 * `book_sources` 表刻意不存「格式」列：`xbsRaw` 非空本身就是「这就是 XBS 源」的充分条件，
 * 少一列就少一处可能与 `xbsRaw` 不一致的地方。凡是要区分 XBS 与普通规则源的地方都走这里，
 * 不要各处自己写 `xbsRaw != null`。
 */
fun BookSource.isXbsSource(): Boolean = !xbsRaw.isNullOrBlank()
