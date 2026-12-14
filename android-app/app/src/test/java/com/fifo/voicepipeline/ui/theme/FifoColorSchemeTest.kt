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
 * 2. Los 36 roles de AMBOS esquemas están fijados al valor exacto de la
 *    paleta real de FifoColors: borrar o cambiar cualquier mapeo de
 *    Theme.kt pone la prueba en roja (los defaults de Material no bastan).
 * 3. El contraste WCAG 2.x es ≥4.5:1 en AMBOS esquemas para cada par
 *    on-role/container y para `onSurface`/`onSurfaceVariant` contra toda la
 *    escalera de superficies (los pares de texto sobre tarjeta que usan las
 *    pantallas), y ≥3:1 para outline (componente no-texto). No afirma AA para
 *    acentos semánticos sobre toda la escalera tonal: ver README, regla 2.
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
    fun everyRoleIsPinnedToTheRealPalette() {
        // Fija los 36 roles de AMBOS esquemas al valor exacto de la paleta.
        // lightColorScheme()/darkColorScheme() rellenan defaults de Material:
        // basta con != Unspecified para quedar verde aunque se borre un
        // mapeo en Theme.kt. Esta tabla convierte cualquier borrado o cambio
        // de mapeo en rojo (probado por mutación).
        val lightExpected = mapOf(
            "primary" to FifoColors.BluePrimary,
            "onPrimary" to FifoColors.LightSurface,
            "primaryContainer" to FifoColors.HeroBlueCard,
            "onPrimaryContainer" to FifoColors.NavyPrimary,
            "inversePrimary" to FifoColors.DarkButtonPrimary,
            "secondary" to FifoColors.LightTextSecondary,
            "onSecondary" to FifoColors.LightSurface,
            "secondaryContainer" to FifoColors.BlueSoftPill,
            "onSecondaryContainer" to FifoColors.BlueSoftText,
            "tertiary" to FifoColors.SlateStrong,
            "onTertiary" to FifoColors.LightSurface,
            "tertiaryContainer" to FifoColors.LightCardBorder,
            "onTertiaryContainer" to FifoColors.LightTextPrimary,
            "background" to FifoColors.LightBackground,
            "onBackground" to FifoColors.LightTextPrimary,
            "surface" to FifoColors.LightSurface,
            "onSurface" to FifoColors.LightTextPrimary,
            "surfaceVariant" to FifoColors.LightCardBorder,
            "onSurfaceVariant" to FifoColors.SlateStrong,
            "surfaceTint" to FifoColors.BluePrimary,
            "inverseSurface" to FifoColors.NavyPrimary,
            "inverseOnSurface" to FifoColors.TextPrimary,
            "error" to FifoColors.ErrorStrong,
            "onError" to FifoColors.LightSurface,
            "errorContainer" to FifoColors.ErrorContainerLight,
            "onErrorContainer" to FifoColors.ErrorInk,
            "outline" to FifoColors.LightTextSecondary,
            "outlineVariant" to FifoColors.LightCardBorder,
            "scrim" to Color.Black,
            "surfaceBright" to FifoColors.LightSurface,
            "surfaceDim" to FifoColors.SlateBorder,
            "surfaceContainerLowest" to FifoColors.LightSurface,
            "surfaceContainerLow" to FifoColors.LightBackground,
            "surfaceContainer" to FifoColors.SlateSurface,
            "surfaceContainerHigh" to FifoColors.LightCardBorder,
            "surfaceContainerHighest" to FifoColors.SlateBorder,
        )
        val darkExpected = mapOf(
            "primary" to FifoColors.DarkButtonPrimary,
            "onPrimary" to FifoColors.DarkButtonText,
            "primaryContainer" to FifoColors.BlueContainerDark,
            "onPrimaryContainer" to FifoColors.DarkButtonPrimary,
            "inversePrimary" to FifoColors.BluePrimary,
            "secondary" to FifoColors.DarkBadgeText,
            "onSecondary" to FifoColors.DarkButtonText,
            "secondaryContainer" to FifoColors.DarkButtonSecondary,
            "onSecondaryContainer" to FifoColors.SlateSoftDark,
            "tertiary" to FifoColors.SlateSoftDark,
            "onTertiary" to FifoColors.DarkButtonText,
            "tertiaryContainer" to FifoColors.DarkInputBg,
            "onTertiaryContainer" to FifoColors.TextPrimary,
            "background" to FifoColors.DarkBackground,
            "onBackground" to FifoColors.TextPrimary,
            "surface" to FifoColors.DarkSurface,
            "onSurface" to FifoColors.TextPrimary,
            "surfaceVariant" to FifoColors.DarkInputBorder,
            "onSurfaceVariant" to FifoColors.SlateSoftDark,
            "surfaceTint" to FifoColors.DarkButtonPrimary,
            "inverseSurface" to FifoColors.TextPrimary,
            "inverseOnSurface" to FifoColors.LightTextPrimary,
            "error" to FifoColors.ErrorSoft,
            "onError" to FifoColors.ErrorDeep,
            "errorContainer" to FifoColors.ErrorInk,
            "onErrorContainer" to FifoColors.ErrorContainerLight,
            "outline" to FifoColors.DarkBadgeText,
            "outlineVariant" to FifoColors.DarkInputBorder,
            "scrim" to Color.Black,
            "surfaceBright" to FifoColors.DarkSurfaceBright,
            "surfaceDim" to FifoColors.DarkBackground,
            "surfaceContainerLowest" to FifoColors.DarkButtonText,
            "surfaceContainerLow" to FifoColors.DarkInputBg,
            "surfaceContainer" to FifoColors.DarkSurface,
            "surfaceContainerHigh" to FifoColors.DarkBadgeBg,
            "surfaceContainerHighest" to FifoColors.DarkInputBorder,
        )
        val cases = listOf(
            Triple("light", FifoLightColorScheme, lightExpected),
            Triple("dark", FifoDarkColorScheme, darkExpected),
        )
        for ((schemeName, scheme, expected) in cases) {
            val actual = roles(scheme)
            assertEquals("$schemeName: la enumeración debe tener 36 roles", 36, actual.size)
            assertEquals("$schemeName: el mapa esperado debe cubrir 36 roles", 36, expected.size)
            assertEquals(
                "$schemeName: nombres de rol esperados ≠ reales (faltan o sobran)",
                actual.map { it.first }.toSet(),
                expected.keys,
            )
            for ((roleName, color) in actual) {
                assertEquals(
                    "$schemeName.$roleName no está fijado al valor exacto de la paleta",
                    expected[roleName],
                    color,
                )
            }
        }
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
    fun onSurfaceAndVariantMeetAAAgainstEverySurfaceRoleInBothSchemes() {
        // Los pares de texto sobre tarjeta que usan las pantallas: onSurface y
        // onSurfaceVariant contra TODA la escalera tonal de superficies, en
        // ambos esquemas. Calculado con la fórmula WCAG de arriba (no hardcoded).
        // Los pares semánticos on-container (onSuccessContainer/successContainer
        // y onErrorContainer/errorContainer) ya se fijan en ambos esquemas en
        // semanticSuccessMeetsAAInBothThemes y everyTextRolePairMeetsAAInBothSchemes.
        val schemes = listOf(
            "light" to FifoLightColorScheme,
            "dark" to FifoDarkColorScheme,
        )
        for ((schemeName, scheme) in schemes) {
            val surfaces = listOf(
                "surface" to scheme.surface,
                "surfaceVariant" to scheme.surfaceVariant,
                "surfaceBright" to scheme.surfaceBright,
                "surfaceDim" to scheme.surfaceDim,
                "surfaceContainerLowest" to scheme.surfaceContainerLowest,
                "surfaceContainerLow" to scheme.surfaceContainerLow,
                "surfaceContainer" to scheme.surfaceContainer,
                "surfaceContainerHigh" to scheme.surfaceContainerHigh,
                "surfaceContainerHighest" to scheme.surfaceContainerHighest,
            )
            val textRoles = listOf(
                "onSurface" to scheme.onSurface,
                "onSurfaceVariant" to scheme.onSurfaceVariant,
            )
            for ((textName, textColor) in textRoles) {
                for ((surfaceName, surfaceColor) in surfaces) {
                    val ratio = contrastRatio(textColor, surfaceColor)
                    assertTrue(
                        "$schemeName $textName/$surfaceName = ${"%.3f".format(ratio)} < 4.5:1 (WCAG AA)",
                        ratio >= 4.5,
                    )
                }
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
