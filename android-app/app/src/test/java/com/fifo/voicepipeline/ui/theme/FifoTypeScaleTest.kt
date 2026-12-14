package com.fifo.voicepipeline.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnitType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prueba de verdad de la escala tipográfica (issue #18).
 *
 * Reglas que fija:
 * - el cuerpo de texto (bodyLarge/Medium/Small) nunca baja de 18sp;
 * - la escalera de cuerpo es estricta (large > medium > small);
 * - títulos/encabezados están por encima del cuerpo y labelLarge (botones)
 *   también es ≥18sp;
 * - todo rol usa `sp` (escala de fuente del sistema) y la fuente del sistema;
 * - el lineHeight nunca es menor que el fontSize.
 *
 * Si alguien baja bodySmall a 16sp o mete una fuente custom, esto se pone rojo.
 */
class FifoTypeScaleTest {

    private val allRoles: List<Pair<String, TextStyle>> = listOf(
        "displayLarge" to FifoTypography.displayLarge,
        "displayMedium" to FifoTypography.displayMedium,
        "displaySmall" to FifoTypography.displaySmall,
        "headlineLarge" to FifoTypography.headlineLarge,
        "headlineMedium" to FifoTypography.headlineMedium,
        "headlineSmall" to FifoTypography.headlineSmall,
        "titleLarge" to FifoTypography.titleLarge,
        "titleMedium" to FifoTypography.titleMedium,
        "titleSmall" to FifoTypography.titleSmall,
        "bodyLarge" to FifoTypography.bodyLarge,
        "bodyMedium" to FifoTypography.bodyMedium,
        "bodySmall" to FifoTypography.bodySmall,
        "labelLarge" to FifoTypography.labelLarge,
        "labelMedium" to FifoTypography.labelMedium,
        "labelSmall" to FifoTypography.labelSmall,
    )

    @Test
    fun bodyTextIsAtLeast18sp() {
        val bodyRoles = listOf(
            "bodyLarge" to FifoTypography.bodyLarge,
            "bodyMedium" to FifoTypography.bodyMedium,
            "bodySmall" to FifoTypography.bodySmall,
        )
        for ((name, style) in bodyRoles) {
            assertEquals("$name debe medir en sp", TextUnitType.Sp, style.fontSize.type)
            assertTrue(
                "$name = ${style.fontSize.value}sp; el cuerpo para adultos mayores nunca baja de 18sp",
                style.fontSize.value >= 18f,
            )
        }
    }

    @Test
    fun bodyLadderIsStrictlyOrdered() {
        assertTrue(
            "bodyLarge debe ser mayor que bodyMedium",
            FifoTypography.bodyLarge.fontSize.value > FifoTypography.bodyMedium.fontSize.value,
        )
        assertTrue(
            "bodyMedium debe ser mayor que bodySmall",
            FifoTypography.bodyMedium.fontSize.value > FifoTypography.bodySmall.fontSize.value,
        )
    }

    @Test
    fun titlesAndHeadlinesSitAboveBody() {
        val titles = listOf(
            "titleLarge" to FifoTypography.titleLarge,
            "titleMedium" to FifoTypography.titleMedium,
            "titleSmall" to FifoTypography.titleSmall,
        )
        for ((name, style) in titles) {
            assertTrue("$name = ${style.fontSize.value}sp < 18sp", style.fontSize.value >= 18f)
        }
        val headlines = listOf(
            "headlineLarge" to FifoTypography.headlineLarge,
            "headlineMedium" to FifoTypography.headlineMedium,
            "headlineSmall" to FifoTypography.headlineSmall,
        )
        for ((name, style) in headlines) {
            assertTrue("$name = ${style.fontSize.value}sp < 20sp", style.fontSize.value >= 20f)
        }
        assertTrue(
            "headlineSmall debe ser al menos tan grande como bodySmall",
            FifoTypography.headlineSmall.fontSize.value >= FifoTypography.bodySmall.fontSize.value,
        )
    }

    @Test
    fun buttonLabelsAreAtLeast18sp() {
        assertTrue(
            "labelLarge (texto de botones) = ${FifoTypography.labelLarge.fontSize.value}sp < 18sp",
            FifoTypography.labelLarge.fontSize.value >= 18f,
        )
    }

    @Test
    fun everyRoleUsesSpAndTheSystemFont() {
        assertEquals("deben estar los 15 roles Material", 15, allRoles.size)
        for ((name, style) in allRoles) {
            assertEquals("$name.fontSize debe ser sp", TextUnitType.Sp, style.fontSize.type)
            assertEquals("$name.lineHeight debe ser sp", TextUnitType.Sp, style.lineHeight.type)
            assertSame("$name debe usar la fuente del sistema", FontFamily.Default, style.fontFamily)
        }
    }

    @Test
    fun lineHeightIsAtLeastFontSize() {
        for ((name, style) in allRoles) {
            assertTrue(
                "$name: lineHeight ${style.lineHeight.value} < fontSize ${style.fontSize.value}",
                style.lineHeight.value >= style.fontSize.value,
            )
        }
    }
}
