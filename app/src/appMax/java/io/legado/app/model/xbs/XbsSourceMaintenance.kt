package io.legado.app.model.xbs

import io.legado.app.constant.AppLog
import io.legado.app.help.book.isXbsSource
import io.legado.app.data.appDb
import io.legado.app.model.xbs.action.XbsExploreSynthesizer
import io.legado.app.model.xbs.contract.XbsSourceConfig
import io.legado.app.utils.printOnDebug

/**
 * 已入库 XBS 源的**元数据补正**。
 *
 * 为什么需要它：`exploreUrl` / `enabledExplore` 是「发现页」这一层新加的东西，
 * 而 XBS 源是按 `xbsRaw` 整包入库的——升级前导进来的源，`xbsRaw` 里明明有 `bookWorld`，
 * 但 `exploreUrl` 还是空的，发现页上就永远看不到它。用户不会为此重新导入一遍源，
 * 所以启动时按 `xbsRaw` 重算一次，把缺的补上。
 *
 * 只补**空的**，不覆盖非空的：`exploreUrl` 为空是本项目自己合成的结果，一旦用户或
 * 后续版本改过它，就以库里那份为准（重算只该发生在「从来没有过」的情况下）。
 * 这里也不碰 `rule*` 系列字段——XBS 源永远不映射规则，红线。
 */
object XbsSourceMaintenance {

    /**
     * 补齐所有 XBS 源的发现页元数据。
     *
     * 在启动的 IO 协程里跑，整段包 `runCatching`：这条维护失败不影响任何正常功能，
     * 下次启动还会再试。
     */
    suspend fun refreshExploreMetadata() {
        runCatching {
            val sources = appDb.bookSourceDao.all
            var repaired = 0
            sources.forEach { source ->
                if (!source.isXbsSource()) return@forEach
                if (!source.exploreUrl.isNullOrBlank() && source.enabledExplore) return@forEach
                val raw = source.xbsRaw ?: return@forEach
                val json = runCatching {
                    XbsExploreSynthesizer.exploreUrlJson(XbsSourceConfig.fromRaw(raw))
                }.getOrNull() ?: return@forEach
                source.exploreUrl = json
                source.enabledExplore = true
                appDb.bookSourceDao.update(source)
                repaired++
            }
            if (repaired > 0) {
                AppLog.put("XBS 发现页：补正 $repaired 个源的分类入口")
            }
        }.onFailure {
            it.printOnDebug()
            AppLog.put("XBS 发现页补正失败：${it.localizedMessage}", it)
        }
    }
}
