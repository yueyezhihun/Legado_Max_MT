package io.legado.app.constant

import androidx.annotation.IntDef

@Suppress("ConstPropertyName")
object PageAnim {

    const val coverPageAnim = 0

    const val slidePageAnim = 1

    const val simulationPageAnim = 2

    const val scrollPageAnim = 3

    const val noAnim = 4

    /** 光扫：渐变遮罩横扫，露出下一页（见 LightWipePageDelegate） */
    const val lightWipePageAnim = 5

    /** 水波：同心环涟漪扩散，露出下一页（见 WaterRipplePageDelegate） */
    const val waterRipplePageAnim = 6

    @Target(AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.SOURCE)
    @IntDef(
        coverPageAnim, slidePageAnim, simulationPageAnim, scrollPageAnim, noAnim,
        lightWipePageAnim, waterRipplePageAnim
    )
    annotation class Anim

}