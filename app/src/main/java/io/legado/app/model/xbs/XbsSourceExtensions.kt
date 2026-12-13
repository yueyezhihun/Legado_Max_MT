package io.legado.app.model.xbs

import io.legado.app.data.entities.BookSource

/**
 * 判断一个书源是否为香色闺阁（XBS）书源。
 *
 * `book_sources` 表刻意不存「格式」列：`xbsRaw` 非空本身就是「这就是 XBS 源」的充分条件，
 * 少一列就少一处可能与 `xbsRaw` 不一致的地方。凡是要区分 XBS 与普通规则源的地方都走这里，
 * 不要各处自己写 `xbsRaw != null`。
 */
fun BookSource.isXbsSource(): Boolean = !xbsRaw.isNullOrBlank()

/**
 * XBS 源在 P1「只入库、不执行」期间，凡是要真正抓取的地方都抛这一句。
 *
 * 统一常量而不是各处写字符串：这段话会出现在搜索、发现、详情、目录、正文、体检等
 * 六七个入口的错误提示里，措辞必须一致，否则用户会以为是不同的故障。
 */
const val XBS_NEEDS_KERNEL_MESSAGE = "该源是香色闺阁 XBS 源，需要执行内核，当前版本暂不支持"
