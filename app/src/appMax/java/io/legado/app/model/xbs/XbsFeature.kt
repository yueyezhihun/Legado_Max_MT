package io.legado.app.model.xbs

import io.legado.app.BuildConfig
import io.legado.app.constant.PreferKey
import io.legado.app.exception.NoStackTraceException
import io.legado.app.utils.getPrefBoolean
import splitties.init.appCtx

/**
 * XBS（香色闺阁）能力的**门禁**：flavor 白名单 + 运行时总开关。
 *
 * ## 为什么要收这两道
 *
 * 这份内核（8.4k 行主代码 + 6.8k 行单测）实现的是**对方客户端专用的私有格式**：
 * 源打包成二进制、协议与签名内嵌在脚本里，用户改不了、我们也改不了。它的成本特征很明确：
 *
 * - 每遇到一个强反爬站点就要逆向一次（番茄读完这一跳被服务端静默拒绝就是这样）；
 * - 缺陷极其隐蔽 —— `params.nativeTool` 的方法名被 R8 改掉时，debug、单测、CI 全绿，
 *   只有签名包装机才复现；
 * - 收益与「阅读版」源高度重叠：多数站点社区本来就有维护中的阅读版源。
 *
 * 所以策略是**冻结 + 隔离**（决策记录见 `analysis/15-m4-corpus-defects.md §11`）：
 * 只在 [SUPPORTED_FLAVORS] 里暴露，且用户可在设置里一键关掉；不再为单个站点做协议逆向。
 */
object XbsFeature {

    /**
     * 允许暴露 XBS 的 flavor（当前只有 `appMax`）。
     *
     * 其它 flavor 里 XBS 仍然被编译进去（构建期 source set 拆分留作后续），但**功能不可用**，
     * 这样「换一个包试试」不会变成「同一份代码在不同包里行为不同」这种更难查的问题。
     */
    private val SUPPORTED_FLAVORS = setOf("appMax")

    /** 当前安装包是否属于支持 XBS 的 flavor。 */
    fun isSupportedFlavor(): Boolean = BuildConfig.FLAVOR in SUPPORTED_FLAVORS

    /**
     * 全局是否可用：flavor 支持 **且** 用户没在设置里关掉。
     *
     * 读偏好时吞掉异常：纯 JVM 单测里没有 `appCtx` 初始化，这里若抛异常，会把
     * 「跟开关无关的用例」也一起弄红（而且报错点在测试的远端，很难看出是开关引起的）。
     * 读不到偏好时按**开**处理 —— 真机上偏好一定读得到，单测里也不该因此改变内核行为。
     */
    fun isEnabled(): Boolean = isSupportedFlavor() && runCatching {
        appCtx.getPrefBoolean(PreferKey.xbsExperimental, true)
    }.getOrDefault(true)

    /**
     * 功能关闭时抛一条**可读**的业务错误。
     *
     * 刻意不用静默返回空列表：用户点了导入/搜索却什么都没发生，比看到一句
     * 「XBS 实验功能已关闭（设置 → 其它）」更难排查。
     */
    fun requireEnabled() {
        if (isEnabled()) return
        throw NoStackTraceException(
            if (isSupportedFlavor()) {
                "XBS 实验功能已在「设置 → 其它 → XBS 实验功能」中关闭"
            } else {
                "当前安装包不包含 XBS（香色闺阁）实验能力"
            }
        )
    }
}
