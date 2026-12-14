package io.legado.app.model.xbsbridge

/**
 * `appS` 版：**不带** XBS 内核（源集里没有 `model/xbs`）。
 *
 * 返回 `null` 让 [XbsApi] 统一走「当前安装包不包含该能力」的降级路径，
 * 而不是在 UI 层散落 flavor 判断。
 */
internal object XbsBridgeFactory {
    fun create(): XbsBridge? = null
}
