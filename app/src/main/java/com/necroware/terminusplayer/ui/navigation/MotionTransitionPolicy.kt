package com.necroware.terminusplayer.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Immutable
import com.necroware.terminusplayer.data.prefs.MotionPreference

/** Shared easing curves. Every motion surface should pick one of these instead of a local curve. */
internal object MotionEasing {
    /** Default for screen and overlay transitions. Same curve a bare `tween()` uses. */
    val Standard: Easing = FastOutSlowInEasing
    /** Calibrated iOS decelerate curve for fluid pushes, pops, and momentum. */
    val IosDecelerate: Easing = CubicBezierEasing(0.25f, 1.0f, 0.5f, 1.0f)
}

/** Resolved transition values keep the four user choices behaviorally distinct. */
@Immutable
internal data class MotionTransitionSpec(
    val durationMs: Int,
    val slideFraction: Float,
    val fade: Boolean,
    val easing: Easing = MotionEasing.Standard,
    val parallaxFraction: Float = 0.33f
) {
    /** True when state changes must apply immediately with no blend at all. */
    val isInstant: Boolean get() = durationMs == 0

    fun <T> tweenSpec(): FiniteAnimationSpec<T> = tween(durationMs, easing = easing)
}

/**
 * Settling behavior for the persistent player panel. When [animated] is false the
 * panel jumps straight to its target, which is what OFF and disabled system animations need.
 */
@Immutable
internal data class PanelMotionSpec(
    val animated: Boolean,
    val dampingRatio: Float,
    val stiffness: Float
) {
    /** Built once per spec so gesture code can reuse it without allocating on every release. */
    val floatSpec: AnimationSpec<Float> =
        if (animated) spring(dampingRatio = dampingRatio, stiffness = stiffness) else snap()
}

/** Every motion value one preference level resolves to. */
@Immutable
internal data class MotionTokens(
    val transition: MotionTransitionSpec,
    /** Duration for content swaps such as artwork or track metadata. 0 means swap immediately. */
    val crossfadeMs: Int,
    val panel: PanelMotionSpec,
    /** Play/pause glyph morph. 0 swaps the glyph immediately; OFF has no blend here at all. */
    val glyphMorphMs: Int = crossfadeMs
) {
    fun <T> crossfadeSpec(): FiniteAnimationSpec<T> = tween(crossfadeMs, easing = transition.easing)
}

internal fun motionTransitionSpec(
    preference: MotionPreference,
    systemAnimationsEnabled: Boolean
): MotionTransitionSpec = when (preference) {
    MotionPreference.FULL -> MotionTransitionSpec(
        durationMs = 350,
        slideFraction = 1f,
        fade = true,
        easing = MotionEasing.IosDecelerate,
        parallaxFraction = 0.33f
    )
    MotionPreference.MEDIUM -> MotionTransitionSpec(
        durationMs = 200,
        slideFraction = 0.30f,
        fade = true,
        easing = MotionEasing.Standard,
        parallaxFraction = 0.10f
    )
    // OFF remains immediate: no delay and no positional movement.
    MotionPreference.OFF -> MotionTransitionSpec(
        durationMs = 55,
        slideFraction = 0f,
        fade = true,
        parallaxFraction = 0f
    )
    MotionPreference.SYSTEM -> if (systemAnimationsEnabled) {
        MotionTransitionSpec(
            durationMs = 350,
            slideFraction = 1f,
            fade = true,
            easing = MotionEasing.IosDecelerate,
            parallaxFraction = 0.33f
        )
    } else {
        MotionTransitionSpec(
            durationMs = 0,
            slideFraction = 0f,
            fade = false,
            parallaxFraction = 0f
        )
    }
}

/**
 * Clean, fast opacity crossfade (160ms) for bottom-nav tab switches.
 * Matches standard iOS tab bar behavior without horizontal micro-sliding.
 */
internal fun tabTransitionSpec(
    preference: MotionPreference,
    systemAnimationsEnabled: Boolean
): MotionTransitionSpec = when (preference) {
    MotionPreference.FULL -> MotionTransitionSpec(durationMs = 160, slideFraction = 0f, fade = true)
    MotionPreference.MEDIUM -> MotionTransitionSpec(durationMs = 120, slideFraction = 0f, fade = true)
    MotionPreference.OFF -> MotionTransitionSpec(durationMs = 55, slideFraction = 0f, fade = true)
    MotionPreference.SYSTEM -> if (systemAnimationsEnabled) {
        MotionTransitionSpec(durationMs = 160, slideFraction = 0f, fade = true)
    } else {
        MotionTransitionSpec(durationMs = 0, slideFraction = 0f, fade = false)
    }
}

/**
 * Coordinated hierarchical transition spec for playlists and detail screens.
 * Replaces jarring scale transforms with coordinated iOS parallax push/pop.
 */
internal fun playlistExpandTransitionSpec(
    preference: MotionPreference,
    systemAnimationsEnabled: Boolean
): MotionTransitionSpec = motionTransitionSpec(preference, systemAnimationsEnabled)

private val SnapPanel = PanelMotionSpec(animated = false, dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh)

internal fun motionTokens(
    preference: MotionPreference,
    systemAnimationsEnabled: Boolean
): MotionTokens {
    val transition = motionTransitionSpec(preference, systemAnimationsEnabled)
    return when (preference) {
        MotionPreference.FULL -> MotionTokens(
            transition = transition,
            crossfadeMs = 220,
            panel = PanelMotionSpec(animated = true, dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
        )
        MotionPreference.MEDIUM -> MotionTokens(
            transition = transition,
            crossfadeMs = 120,
            panel = PanelMotionSpec(animated = true, dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
        )
        // Opacity may still blend briefly, matching the OFF screen transition; the panel never travels.
        MotionPreference.OFF -> MotionTokens(transition = transition, crossfadeMs = 55, panel = SnapPanel, glyphMorphMs = 0)
        MotionPreference.SYSTEM -> if (systemAnimationsEnabled) {
            MotionTokens(
                transition = transition,
                crossfadeMs = 160,
                panel = PanelMotionSpec(animated = true, dampingRatio = Spring.DampingRatioNoBouncy, stiffness = SystemPanelStiffness)
            )
        } else {
            MotionTokens(transition = transition, crossfadeMs = 0, panel = SnapPanel)
        }
    }
}

/** Between StiffnessMediumLow (FULL) and StiffnessMedium (MEDIUM), mirroring the duration ordering. */
internal const val SystemPanelStiffness = 800f

// Transition builders. Each returns None when the spec has nothing to animate, so callers
// can combine them with `+` without re-checking the preference.

internal fun MotionTransitionSpec.fadeInOrNone(): EnterTransition =
    if (isInstant || !fade) EnterTransition.None else fadeIn(tweenSpec())

internal fun MotionTransitionSpec.fadeOutOrNone(): ExitTransition =
    if (isInstant || !fade) ExitTransition.None else fadeOut(tweenSpec())

internal fun MotionTransitionSpec.scaleInOrNone(initialScale: Float = 0.88f): EnterTransition =
    if (isInstant) EnterTransition.None else scaleIn(tweenSpec(), initialScale = initialScale)

internal fun MotionTransitionSpec.scaleOutOrNone(targetScale: Float = 1.06f): ExitTransition =
    if (isInstant) ExitTransition.None else scaleOut(tweenSpec(), targetScale = targetScale)

/** [direction] is +1 to enter from the end edge, -1 from the start edge. */
internal fun MotionTransitionSpec.slideInHorizontallyOrNone(
    direction: Int = 1,
    fraction: Float = slideFraction
): EnterTransition =
    if (isInstant || fraction == 0f) EnterTransition.None
    else slideInHorizontally(tweenSpec()) { width -> (direction * width * fraction).toInt() }

/** [direction] is +1 to leave toward the end edge, -1 toward the start edge. */
internal fun MotionTransitionSpec.slideOutHorizontallyOrNone(
    direction: Int = 1,
    fraction: Float = slideFraction
): ExitTransition =
    if (isInstant || fraction == 0f) ExitTransition.None
    else slideOutHorizontally(tweenSpec()) { width -> (direction * width * fraction).toInt() }
