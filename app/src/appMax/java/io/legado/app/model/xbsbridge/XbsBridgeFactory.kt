package io.legado.app.model.xbsbridge

/** `appMax` 版：真的带内核。 */
internal object XbsBridgeFactory {
    fun create(): XbsBridge? = XbsBridgeImpl()
}
