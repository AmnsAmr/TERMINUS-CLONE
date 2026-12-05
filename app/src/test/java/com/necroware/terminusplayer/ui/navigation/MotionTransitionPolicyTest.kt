package com.necroware.terminusplayer.ui.navigation

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.Spring
import com.necroware.terminusplayer.data.prefs.MotionPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionTransitionPolicyTest {
    @Test
    fun offIsShortOpacityOnlyAndHasNoSpatialMovement() {
        val spec = motionTransitionSpec(MotionPreference.OFF, systemAnimationsEnabled = true)
        assertEquals(55, spec.durationMs)
        assertEquals(0f, spec.slideFraction, 0f)
        assertEquals(true, spec.fade)
    }

    @Test
    fun mediumIsDistinctFromFullAndOff() {
        val full = motionTransitionSpec(MotionPreference.FULL, true)
        val medium = motionTransitionSpec(MotionPreference.MEDIUM, true)
        val off = motionTransitionSpec(MotionPreference.OFF, true)

        assertEquals(200, medium.durationMs)
        assertNotEquals(full, medium)
        assertNotEquals(off, medium)
    }

    @Test
    fun systemFollowsAndroidAnimatorAvailabilityAndHasItsOwnEnabledProfile() {
        val enabled = motionTransitionSpec(MotionPreference.SYSTEM, systemAnimationsEnabled = true)
        val disabled = motionTransitionSpec(MotionPreference.SYSTEM, systemAnimationsEnabled = false)

        assertEquals(350, enabled.durationMs)
        assertEquals(1f, enabled.slideFraction, 0f)
        assertEquals(MotionEasing.IosDecelerate, enabled.easing)
        assertEquals(0, disabled.durationMs)
        assertEquals(false, disabled.fade)
    }

    @Test
    fun transitionsUseCalibratedEasings() {
        assertSame(MotionEasing.IosDecelerate, motionTransitionSpec(MotionPreference.FULL, true).easing)
        assertSame(MotionEasing.IosDecelerate, motionTransitionSpec(MotionPreference.SYSTEM, true).easing)
        assertSame(MotionEasing.Standard, motionTransitionSpec(MotionPreference.MEDIUM, true).easing)
        assertSame(MotionEasing.Standard, motionTransitionSpec(MotionPreference.OFF, true).easing)
    }

    @Test
    fun tabTransitionsAreCleanCrossfadesWithoutSlide() {
        val fullTab = tabTransitionSpec(MotionPreference.FULL, true)
        assertEquals(160, fullTab.durationMs)
        assertEquals(0f, fullTab.slideFraction, 0f)
        assertTrue(fullTab.fade)

        val mediumTab = tabTransitionSpec(MotionPreference.MEDIUM, true)
        assertEquals(120, mediumTab.durationMs)
        assertEquals(0f, mediumTab.slideFraction, 0f)
        assertTrue(mediumTab.fade)
    }

    @Test
    fun tokensCarryTheSameTransitionSpecAsThePolicy() {
        MotionPreference.entries.forEach { preference ->
            listOf(true, false).forEach { system ->
                assertEquals(
                    motionTransitionSpec(preference, system),
                    motionTokens(preference, system).transition
                )
            }
        }
    }

    @Test
    fun allFourLevelsResolveToDistinctTokens() {
        val tokens = MotionPreference.entries.map { motionTokens(it, systemAnimationsEnabled = true) }
        assertEquals(tokens.size, tokens.toSet().size)
    }

    @Test
    fun offSnapsThePanelAndKeepsOnlyTheShortOpacityBlend() {
        val off = motionTokens(MotionPreference.OFF, systemAnimationsEnabled = true)
        assertFalse(off.panel.animated)
        assertTrue(off.panel.floatSpec is SnapSpec<*>)
        assertEquals(55, off.crossfadeMs)
        assertEquals(0, off.glyphMorphMs)
    }

    @Test
    fun disabledSystemAnimationsApplyEverythingImmediately() {
        val tokens = motionTokens(MotionPreference.SYSTEM, systemAnimationsEnabled = false)
        assertTrue(tokens.transition.isInstant)
        assertEquals(0, tokens.crossfadeMs)
        assertEquals(0, tokens.glyphMorphMs)
        assertTrue(tokens.panel.floatSpec is SnapSpec<*>)
    }

    @Test
    fun reducedLevelsSettleFasterAndCrossfadeShorterThanFull() {
        val full = motionTokens(MotionPreference.FULL, true)
        val system = motionTokens(MotionPreference.SYSTEM, true)
        val medium = motionTokens(MotionPreference.MEDIUM, true)

        listOf(full, system, medium).forEach {
            assertTrue(it.panel.animated)
            val spring = it.panel.floatSpec as SpringSpec<*>
            assertEquals(Spring.DampingRatioNoBouncy, spring.dampingRatio, 0f)
        }
        // Higher stiffness settles sooner; the ordering mirrors the transition durations.
        assertTrue(full.panel.stiffness < system.panel.stiffness)
        assertTrue(system.panel.stiffness < medium.panel.stiffness)
        assertTrue(full.crossfadeMs > system.crossfadeMs)
        assertTrue(system.crossfadeMs > medium.crossfadeMs)
        assertTrue(full.glyphMorphMs > system.glyphMorphMs)
        assertTrue(system.glyphMorphMs > medium.glyphMorphMs)
        assertTrue(medium.glyphMorphMs > 0)
    }

    @Test
    fun playlistExpandTransitionSpecHonorsMotionPreferences() {
        val full = playlistExpandTransitionSpec(MotionPreference.FULL, true)
        val medium = playlistExpandTransitionSpec(MotionPreference.MEDIUM, true)
        val off = playlistExpandTransitionSpec(MotionPreference.OFF, true)
        val systemDisabled = playlistExpandTransitionSpec(MotionPreference.SYSTEM, false)

        assertTrue(full.fade)
        assertEquals(350, full.durationMs)
        assertEquals(MotionEasing.IosDecelerate, full.easing)
        assertTrue(medium.fade)
        assertEquals(200, medium.durationMs)
        assertTrue(off.fade)
        assertEquals(55, off.durationMs)
        assertEquals(0f, off.slideFraction, 0f)
        assertFalse(systemDisabled.fade)
        assertTrue(systemDisabled.isInstant)

        assertEquals(androidx.compose.animation.EnterTransition.None, off.slideInHorizontallyOrNone())
        assertEquals(androidx.compose.animation.ExitTransition.None, off.slideOutHorizontallyOrNone())
        assertNotEquals(androidx.compose.animation.EnterTransition.None, full.slideInHorizontallyOrNone())
        assertNotEquals(androidx.compose.animation.ExitTransition.None, full.slideOutHorizontallyOrNone())
    }
}
