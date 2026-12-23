package moe.shizuku.privileged.api.ui.nav

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

/**
 * Shared navigation transition specifications.
 *
 * Navigation direction model:
 * - Sub-screens (detail pages pushed from home): slide horizontally like Android's standard
 *   "push" — enter from right, exit to right on back, with a subtle depth scale so the
 *   incoming page feels like it is sliding over the previous one.
 * - Bottom-tab switches: cross-fade with subtle scale, no horizontal slide (tabs are peers).
 *
 * 时长统一乘 LinCore 自己的动效倍率（设置 → 动画设置），与系统动画缩放无关。
 */
object NavAnimations {

    private const val PUSH_DURATION = 300
    private const val TAB_DURATION = 240

    /**
     * Build a direction-aware transition spec for [AnimatedContent].
     *
     * @param isSubPush true when the target is a sub-screen push (horizontal slide),
     *                  false for peer tab switches (cross-fade + scale).
     * @param goingBack true when navigating backward (pop), false when forward (push).
     * @param scale     LinCore 动效倍率：0 = 关闭（瞬时），1 = 标准。
     */
    fun transitionSpec(
        isSubPush: Boolean,
        goingBack: Boolean,
        scale: Float = 1f
    ): AnimatedContentTransitionScope<Int>.() -> ContentTransform {
        val s = if (scale.isNaN()) 1f else scale.coerceIn(0f, 2f)
        val pushMs = dur(PUSH_DURATION, s)
        val tabMs = dur(TAB_DURATION, s)

        val pushFloat = tween<Float>(pushMs, easing = FastOutSlowInEasing)
        val pushSlide = tween<IntOffset>(pushMs, easing = FastOutSlowInEasing)
        val tabFloat = tween<Float>(tabMs, easing = FastOutSlowInEasing)

        val pushEnter: EnterTransition =
            slideInHorizontally(animationSpec = pushSlide) { it } +
                fadeIn(animationSpec = pushFloat) +
                scaleIn(initialScale = 0.98f, animationSpec = pushFloat)

        val popExit: ExitTransition =
            slideOutHorizontally(animationSpec = pushSlide) { it } +
                fadeOut(animationSpec = pushFloat) +
                scaleOut(targetScale = 0.98f, animationSpec = pushFloat)

        val pushExit: ExitTransition =
            slideOutHorizontally(animationSpec = pushSlide) { -it / 4 } +
                fadeOut(animationSpec = pushFloat)

        val popEnter: EnterTransition =
            slideInHorizontally(animationSpec = pushSlide) { -it / 4 } +
                fadeIn(animationSpec = pushFloat)

        val tabEnter: EnterTransition =
            fadeIn(animationSpec = tabFloat) +
                scaleIn(initialScale = 0.96f, animationSpec = tabFloat)

        val tabExit: ExitTransition =
            fadeOut(animationSpec = tabFloat) +
                scaleOut(targetScale = 0.96f, animationSpec = tabFloat)

        return {
            if (isSubPush) {
                if (goingBack) (popEnter togetherWith popExit) else (pushEnter togetherWith pushExit)
            } else {
                (tabEnter togetherWith tabExit)
            }
        }
    }

    private fun dur(base: Int, scale: Float): Int =
        if (scale <= 0.01f) 1 else (base * scale).roundToInt().coerceAtLeast(1)
}
