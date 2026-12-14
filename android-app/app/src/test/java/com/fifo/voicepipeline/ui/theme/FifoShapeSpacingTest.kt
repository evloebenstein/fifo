package com.fifo.voicepipeline.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prueba de verdad de formas y espaciado (issue #18).
 *
 * Fija la escalera única de radios (8/12/16/24/28dp), la escala de
 * whitespace (4/8/16/24/32/48dp) y los mínimos táctiles para adulto mayor:
 * objetivo ≥48dp y separación ≥8dp.
 */
class FifoShapeSpacingTest {

    @Test
    fun radiiFormAStrictCoherentLadder() {
        assertEquals(8.dp, FifoRadii.extraSmall)
        assertEquals(12.dp, FifoRadii.small)
        assertEquals(16.dp, FifoRadii.medium)
        assertEquals(24.dp, FifoRadii.large)
        assertEquals(28.dp, FifoRadii.extraLarge)
        assertTrue(FifoRadii.extraSmall < FifoRadii.small)
        assertTrue(FifoRadii.small < FifoRadii.medium)
        assertTrue(FifoRadii.medium < FifoRadii.large)
        assertTrue(FifoRadii.large < FifoRadii.extraLarge)
    }

    @Test
    fun materialShapesUseTheRadiiLadder() {
        assertEquals(RoundedCornerShape(FifoRadii.extraSmall), FifoShapes.extraSmall)
        assertEquals(RoundedCornerShape(FifoRadii.small), FifoShapes.small)
        assertEquals(RoundedCornerShape(FifoRadii.medium), FifoShapes.medium)
        assertEquals(RoundedCornerShape(FifoRadii.large), FifoShapes.large)
        assertEquals(RoundedCornerShape(FifoRadii.extraLarge), FifoShapes.extraLarge)
    }

    @Test
    fun spacingIsASingleStrictLadder() {
        assertEquals(4.dp, FifoSpacing.xs)
        assertEquals(8.dp, FifoSpacing.sm)
        assertEquals(16.dp, FifoSpacing.md)
        assertEquals(24.dp, FifoSpacing.lg)
        assertEquals(32.dp, FifoSpacing.xl)
        assertEquals(48.dp, FifoSpacing.xxl)
        assertTrue(FifoSpacing.xs < FifoSpacing.sm)
        assertTrue(FifoSpacing.sm < FifoSpacing.md)
        assertTrue(FifoSpacing.md < FifoSpacing.lg)
        assertTrue(FifoSpacing.lg < FifoSpacing.xl)
        assertTrue(FifoSpacing.xl < FifoSpacing.xxl)
    }

    @Test
    fun touchTargetsMeetOlderAdultMinimums() {
        assertEquals(48.dp, FifoSpacing.minTouchTarget)
        assertTrue(
            "la separación entre objetivos táctiles debe ser ≥8dp",
            FifoSpacing.touchTargetGap >= 8.dp,
        )
    }
}
