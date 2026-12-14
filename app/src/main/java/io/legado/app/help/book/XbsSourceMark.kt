package io.legado.app.help.book

import io.legado.app.data.entities.BookSource

/**
 * 这条书源是不是香色闺阁（XBS）格式。
 *
 * 判据**只有** `xbsRaw` 列有没有内容：那是导入时保存的原始 JSON（无损），
 * 与「当前安装包是否带内核」无关 —— 不带内核的 flavor 里这个判断照样要能成立，
 * 否则这类源会掉进声明式规则那条路，变成「规则全空、静默搜不到」。
 *
 * 放在主源集，是因为内核已按 flavor 拆到 `src/appMax`，而所有 flavor 都要用这条判据。
 */
fun BookSource.isXbsSource(): Boolean = !xbsRaw.isNullOrBlank()

/**
 * 「这个源需要 XBS 执行内核」的统一文案。
 *
 * 出现在搜索、发现、详情、目录、正文、体检等六七个入口里，措辞必须一致，
 * 否则用户会以为是不同的故障。文案本身不依赖内核，所以放在主源集。
 */
const val XBS_NEEDS_KERNEL_MESSAGE = "该源是香色闺阁 XBS 源，需要执行内核，当前版本暂不支持"
