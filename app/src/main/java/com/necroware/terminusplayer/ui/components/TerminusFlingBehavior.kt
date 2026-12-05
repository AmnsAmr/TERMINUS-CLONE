package com.necroware.terminusplayer.ui.components

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.DecayAnimationSpec
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlin.math.abs

/**
 * Calibrated smooth glide fling behavior for Terminus scrollable lists.
 * Provides a fluid, momentum-preserving deceleration while correctly handling
 * boundary clamping, animation cancellation, and returning residual velocity for overscroll.
 */
@Composable
fun rememberSmoothFlingBehavior(): FlingBehavior {
    val splineDecay = rememberSplineBasedDecay<Float>()
    return remember(splineDecay) {
        SmoothGlideFlingBehavior(splineDecay)
    }
}

class SmoothGlideFlingBehavior(
    private val decaySpec: DecayAnimationSpec<Float>
) : FlingBehavior {
    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        if (abs(initialVelocity) < 1f) return initialVelocity

        var lastValue = 0f
        var velocityLeft = initialVelocity

        AnimationState(
            initialValue = 0f,
            initialVelocity = initialVelocity
        ).animateDecay(decaySpec) {
            val delta = value - lastValue
            val consumed = scrollBy(delta)
            lastValue = value
            velocityLeft = velocity

            // If the scroll container could not consume the delta (hit edges/boundaries),
            // cancel animation and return remaining velocity to drive edge/overscroll effects.
            if (abs(delta - consumed) > 0.5f) {
                cancelAnimation()
            }
        }
        return velocityLeft
    }
}
