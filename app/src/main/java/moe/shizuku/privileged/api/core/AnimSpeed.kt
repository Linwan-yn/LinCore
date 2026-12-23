package moe.shizuku.privileged.api.core

/**
 * LinCore 自身动效倍率。
 *
 * 只管我们自己的动画（页面切换转场、底部导航胶囊位移），
 * 不碰系统的 animator_duration_scale，也不影响别的应用。
 *
 * 0 = 关闭（时长压到 1ms，等价瞬时），1 = 标准。
 */
object AnimSpeed {

    fun scale(): Float = runCatching { Prefs.animSpeed.coerceIn(0f, 2f) }.getOrDefault(1f)

    /** 按倍率换算时长；倍率为 0 时给 1ms，让过渡「瞬间完成」而不是走 0 这种非法值。 */
    fun duration(baseMs: Int, scale: Float = scale()): Int =
        if (scale <= 0.01f) 1 else (baseMs * scale).toInt().coerceAtLeast(1)
}
