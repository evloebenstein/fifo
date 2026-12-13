package com.fifo.voicepipeline.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prueba de verdad de los esquemas de color Material 3 (issue #18).
 *
 * Fija tres cosas:
 * 1. Los esquemas claro y oscuro definen TODOS los roles de ColorScheme
 *    (ninguno queda en Unspecified ni con el default morado de Material).
 * 2. Los roles de marca salen de la paleta real de FifoColors.
 * 3. El contraste WCAG 2.x de cada par texto/fondo es ≥4.5:1 en AMBOS
 *    esquemas (y ≥3:1 para outline, que es componente no-texto).
 *
 * La fórmula de luminancia relativa se implementa aquí mismo y se valida
 * contra valores de referencia conocidos (negro/blanco = 21:1, gris AA
 * #767676 sobre blanco ≈ 4.54:1): si la fórmula se rompe, la prueba se pone
 * roja aunque los colores "parezcan" bien.
 */
class FifoColorSchemeTest {

    // ──Enumeración completa de roles (material3 1.2.0: 36 roles) ──────────
    private fun roles(scheme: ColorScheme): List<Pair<String, Color>> = listOf(
        "primary" to scheme.primary,
        "onPrimary" to scheme.onPrimary,
        "primaryContainer" to scheme.primaryContainer,
        "onPrimaryContainer" to scheme.onPrimaryContainer,
        "inversePrimary" to scheme.inversePrimary,
        "secondary" to scheme.secondary,
        "onSecondary" to scheme.onSecondary,
        "secondaryContainer" to scheme.secondaryContainer,
        "onSecondaryContainer" to scheme.onSecondaryContainer,
        "tertiary" to scheme.tertiary,
        "onTertiary" to scheme.onTertiary,
        "tertiaryContainer" to scheme.tertiaryContainer,
        "onTertiaryContainer" to scheme.onTertiaryContainer,
        "background" to scheme.background,
        "onBackground" to scheme.onBackground,
        "surface" to scheme.surface,
        "onSurface" to scheme.onSurface,
        "surfaceVariant" to scheme.surfaceVariant,
        "onSurfaceVariant" to scheme.onSurfaceVariant,
        "surfaceTint" to scheme.surfaceTint,
        "inverseSurface" to scheme.inverseSurface,
        "inverseOnSurface" to scheme.inverseOnSurface,
        "error" to scheme.error,
        "onError" to scheme.onError,
        "errorContainer" to scheme.errorContainer,
        "onErrorContainer" to scheme.onErrorContainer,
        "outline" to scheme.outline,
        "outlineVariant" to scheme.outlineVariant,
        "scrim" to scheme.scrim,
        "surfaceBright" to scheme.surfaceBright,
        "surfaceDim" to scheme.surfaceDim,
        "surfaceContainerLowest" to scheme.surfaceContainerLowest,
        "surfaceContainerLow" to scheme.surfaceContainerLow,
        "surfaceContainer" to scheme.surfaceContainer,
        "surfaceContainerHigh" to scheme.surfaceContainerHigh,
        "surfaceContainerHighest" to scheme.surfaceContainerHighest,
    )

    @Test
    fun lightAndDarkDefineEveryMaterialRole() {
        val schemes = listOf(
            "light" to FifoLightColorScheme,
            "dark" to FifoDarkColorScheme,
        )
        for ((schemeName, scheme) in schemes) {
            val all = roles(scheme)
            assertEquals("faltan roles en la enumeración de $schemeName", 36, all.size)
            for ((roleName, color) in all) {
                assertNotEquals(
                    "$schemeName.$roleName quedó sin definir (Unspecified)",
                    Color.Unspecified,
                    color,
                )
            }
        }
    }

    @Test
    fun brandRolesComeFromTheRealPalette() {
        // Claro
        assertEquals(FifoColors.BluePrimary, FifoLightColorScheme.primary)
        assertEquals(FifoColors.HeroBlueCard, FifoLightColorScheme.primaryContainer)
        assertEquals(FifoColors.LightBackground, FifoLightColorScheme.background)
        assertEquals(FifoColors.LightSurface, FifoLightColorScheme.surface)
        assertEquals(FifoColors.LightTextPrimary, FifoLightColorScheme.onSurface)
        assertEquals(FifoColors.ErrorStrong, FifoLightColorScheme.error)
        // Oscuro
        assertEquals(FifoColors.DarkButtonPrimary, FifoDarkColorScheme.primary)
        assertEquals(FifoColors.DarkButtonText, FifoDarkColorScheme.onPrimary)
        assertEquals(FifoColors.DarkBackground, FifoDarkColorScheme.background)
        assertEquals(FifoColors.DarkSurface, FifoDarkColorScheme.surface)
        assertEquals(FifoColors.TextPrimary, FifoDarkColorScheme.onSurface)
        assertEquals(FifoColors.ErrorSoft, FifoDarkColorScheme.error)
    }

    @Test
    fun schemesAreNotTheMaterialBaseline() {
        val baselineLight = lightColorScheme()
        val baselineDark = darkColorScheme()
        // La marca se expresa vía theming: los roles clave NO son el default morado.
        assertNotEquals(baselineLight.primary, FifoLightColorScheme.primary)
        assertNotEquals(baselineLight.secondary, FifoLightColorScheme.secondary)
        assertNotEquals(baselineLight.background, FifoLightColorScheme.background)
        assertNotEquals(baselineLight.surface, FifoLightColorScheme.surface)
        assertNotEquals(baselineLight.error, FifoLightColorScheme.error)
        assertNotEquals(baselineLight.outline, FifoLightColorScheme.outline)
        assertNotEquals(baselineDark.primary, FifoDarkColorScheme.primary)
        assertNotEquals(baselineDark.secondary, FifoDarkColorScheme.secondary)
        assertNotEquals(baselineDark.background, FifoDarkColorScheme.background)
        assertNotEquals(baselineDark.surface, FifoDarkColorScheme.surface)
        assertNotEquals(baselineDark.error, FifoDarkColorScheme.error)
        assertNotEquals(baselineDark.outline, FifoDarkColorScheme.outline)
    }

    // ── Contraste WCAG 2.x (luminancia relativa sobre sRGB codificado) ────
    // Color(0xFF…) guarda componentes sRGB codificados (gamma); .red/.green/
    // .blue los devuelven en 0..1, que es exactamente lo que pide la fórmula.
    private fun relativeLuminance(color: Color): Double {
        fun channel(value: Float): Double {
            val c = value.toDouble()
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(color.red) +
            0.7152 * channel(color.green) +
            0.0722 * channel(color.blue)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    @Test
    fun contrastFormulaMatchesWcagReferenceValues() {
        assertEquals(21.0, contrastRatio(Color.Black, Color.White), 1e-9)
        assertEquals(1.0, contrastRatio(FifoColors.NavyPrimary, FifoColors.NavyPrimary), 1e-9)
        // #767676 sobre blanco es el gris AA canónico: ≈4.54:1.
        assertEquals(4.54, contrastRatio(Color(0xFF767676), Color.White), 0.01)
    }

    @Test
    fun onSurfaceContrastIsAtLeast4p5InBothSchemes() {
        val light = contrastRatio(FifoLightColorScheme.onSurface, FifoLightColorScheme.surface)
        val dark = contrastRatio(FifoDarkColorScheme.onSurface, FifoDarkColorScheme.surface)
        println("WCAG onSurface/surface → light=${"%.3f".format(light)} dark=${"%.3f".format(dark)}")
        assertTrue("light onSurface/surface = $light < 4.5:1", light >= 4.5)
        assertTrue("dark onSurface/surface = $dark < 4.5:1", dark >= 4.5)
    }

    @Test
    fun everyTextRolePairMeetsAAInBothSchemes() {
        val schemes = listOf(
            "light" to FifoLightColorScheme,
            "dark" to FifoDarkColorScheme,
        )
        for ((schemeName, scheme) in schemes) {
            val pairs = listOf(
                "onSurface/surface" to (scheme.onSurface to scheme.surface),
                "onBackground/background" to (scheme.onBackground to scheme.background),
                "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
                "onPrimaryContainer/primaryContainer" to
                    (scheme.onPrimaryContainer to scheme.primaryContainer),
                "onSecondary/secondary" to (scheme.onSecondary to scheme.secondary),
                "onSecondaryContainer/secondaryContainer" to
                    (scheme.onSecondaryContainer to scheme.secondaryContainer),
                "onTertiary/tertiary" to (scheme.onTertiary to scheme.tertiary),
                "onTertiaryContainer/tertiaryContainer" to
                    (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                "onError/error" to (scheme.onError to scheme.error),
                "onErrorContainer/errorContainer" to
                    (scheme.onErrorContainer to scheme.errorContainer),
                "onSurfaceVariant/surfaceVariant" to
                    (scheme.onSurfaceVariant to scheme.surfaceVariant),
                "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
                "inverseOnSurface/inverseSurface" to
                    (scheme.inverseOnSurface to scheme.inverseSurface),
            )
            for ((pairName, ab) in pairs) {
                val ratio = contrastRatio(ab.first, ab.second)
                assertTrue(
                    "$schemeName $pairName = ${"%.3f".format(ratio)} < 4.5:1 (WCAG AA)",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun outlineMeetsNonText3to1InBothSchemes() {
        val light = contrastRatio(FifoLightColorScheme.outline, FifoLightColorScheme.surface)
        val dark = contrastRatio(FifoDarkColorScheme.outline, FifoDarkColorScheme.surface)
        assertTrue("light outline/surface = $light < 3:1", light >= 3.0)
        assertTrue("dark outline/surface = $dark < 3:1", dark >= 3.0)
    }

    @Test
    fun semanticSuccessMeetsAAInBothThemes() {
        val cases = listOf(
            Triple("light", FifoLightSemanticColors, FifoLightColorScheme),
            Triple("dark", FifoDarkSemanticColors, FifoDarkColorScheme),
        )
        for ((name, semantic, scheme) in cases) {
            val onSurface = contrastRatio(semantic.success, scheme.surface)
            val onColor = contrastRatio(semantic.onSuccess, semantic.success)
            val container = contrastRatio(semantic.onSuccessContainer, semantic.successContainer)
            assertTrue("$name success/surface = $onSurface < 4.5:1", onSurface >= 4.5)
            assertTrue("$name onSuccess/success = $onColor < 4.5:1", onColor >= 4.5)
            assertTrue("$name onSuccessContainer/successContainer = $container < 4.5:1", container >= 4.5)
        }
    }
}
