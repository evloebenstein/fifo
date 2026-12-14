package com.fifo.voicepipeline.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Tema Material 3 de Fifo (issue #18, épica de rediseño UI).
 *
 * Un solo acento de marca (azul sky derivado de [FifoColors.BlueAccent] /
 * [FifoColors.BlueAccentDark]) + neutros slate/navy + semánticos de estado.
 * Tema claro cálido y de alto contraste como camino principal y tema oscuro
 * de primera clase (las pantallas de bienvenida/login ya son oscuras).
 *
 * Todos los roles de color están mapeados explícitamente desde la paleta
 * real de [FifoColors]; ningún rol queda con el default morado de Material.
 * Los pares texto/fondo cumplen WCAG AA (≥4.5:1); ver `FifoColorSchemeTest`.
 *
 * Sin color dinámico: la marca es estable para adultos mayores. El esquema
 * se elige con [isSystemInDarkTheme] y los esquemas son estáticos (fallback
 * claro/oscuro sin dependencias de Android 12+).
 */
val FifoLightColorScheme = lightColorScheme(
    primary = FifoColors.BluePrimary,
    onPrimary = FifoColors.LightSurface,
    primaryContainer = FifoColors.HeroBlueCard,
    onPrimaryContainer = FifoColors.NavyPrimary,
    inversePrimary = FifoColors.DarkButtonPrimary,
    secondary = FifoColors.LightTextSecondary,
    onSecondary = FifoColors.LightSurface,
    secondaryContainer = FifoColors.BlueSoftPill,
    onSecondaryContainer = FifoColors.BlueSoftText,
    tertiary = FifoColors.SlateStrong,
    onTertiary = FifoColors.LightSurface,
    tertiaryContainer = FifoColors.LightCardBorder,
    onTertiaryContainer = FifoColors.LightTextPrimary,
    background = FifoColors.LightBackground,
    onBackground = FifoColors.LightTextPrimary,
    surface = FifoColors.LightSurface,
    onSurface = FifoColors.LightTextPrimary,
    surfaceVariant = FifoColors.LightCardBorder,
    onSurfaceVariant = FifoColors.SlateStrong,
    surfaceTint = FifoColors.BluePrimary,
    inverseSurface = FifoColors.NavyPrimary,
    inverseOnSurface = FifoColors.TextPrimary,
    error = FifoColors.ErrorStrong,
    onError = FifoColors.LightSurface,
    errorContainer = FifoColors.ErrorContainerLight,
    onErrorContainer = FifoColors.ErrorInk,
    outline = FifoColors.LightTextSecondary,
    outlineVariant = FifoColors.LightCardBorder,
    scrim = Color.Black,
    surfaceBright = FifoColors.LightSurface,
    surfaceDim = FifoColors.SlateBorder,
    surfaceContainerLowest = FifoColors.LightSurface,
    surfaceContainerLow = FifoColors.LightBackground,
    surfaceContainer = FifoColors.SlateSurface,
    surfaceContainerHigh = FifoColors.LightCardBorder,
    surfaceContainerHighest = FifoColors.SlateBorder,
)

val FifoDarkColorScheme = darkColorScheme(
    primary = FifoColors.DarkButtonPrimary,
    onPrimary = FifoColors.DarkButtonText,
    primaryContainer = FifoColors.BlueContainerDark,
    onPrimaryContainer = FifoColors.DarkButtonPrimary,
    inversePrimary = FifoColors.BluePrimary,
    secondary = FifoColors.DarkBadgeText,
    onSecondary = FifoColors.DarkButtonText,
    secondaryContainer = FifoColors.DarkButtonSecondary,
    onSecondaryContainer = FifoColors.SlateSoftDark,
    tertiary = FifoColors.SlateSoftDark,
    onTertiary = FifoColors.DarkButtonText,
    tertiaryContainer = FifoColors.DarkInputBg,
    onTertiaryContainer = FifoColors.TextPrimary,
    background = FifoColors.DarkBackground,
    onBackground = FifoColors.TextPrimary,
    surface = FifoColors.DarkSurface,
    onSurface = FifoColors.TextPrimary,
    surfaceVariant = FifoColors.DarkInputBorder,
    onSurfaceVariant = FifoColors.SlateSoftDark,
    surfaceTint = FifoColors.DarkButtonPrimary,
    inverseSurface = FifoColors.TextPrimary,
    inverseOnSurface = FifoColors.LightTextPrimary,
    error = FifoColors.ErrorSoft,
    onError = FifoColors.ErrorDeep,
    errorContainer = FifoColors.ErrorInk,
    onErrorContainer = FifoColors.ErrorContainerLight,
    outline = FifoColors.DarkBadgeText,
    outlineVariant = FifoColors.DarkInputBorder,
    scrim = Color.Black,
    surfaceBright = FifoColors.DarkSurfaceBright,
    surfaceDim = FifoColors.DarkBackground,
    surfaceContainerLowest = FifoColors.DarkButtonText,
    surfaceContainerLow = FifoColors.DarkInputBg,
    surfaceContainer = FifoColors.DarkSurface,
    surfaceContainerHigh = FifoColors.DarkBadgeBg,
    surfaceContainerHighest = FifoColors.DarkInputBorder,
)

/**
 * Semánticos que Material 3 no trae de fábrica (éxito/escuchando).
 * Los estados del pipeline (listening/processing/speaking) siguen viviendo
 * en [FifoColors]; aquí solo se expone el cuarteto éxito con contraste AA
 * para texto en ambos temas.
 */
@Immutable
data class FifoSemanticColors(
    val success: Color,
    val onSuccess: Color,
    val successContainer: Color,
    val onSuccessContainer: Color,
)

val FifoLightSemanticColors = FifoSemanticColors(
    success = FifoColors.SuccessStrong,
    onSuccess = FifoColors.LightSurface,
    successContainer = FifoColors.SuccessContainerLight,
    onSuccessContainer = FifoColors.SuccessStrong,
)

val FifoDarkSemanticColors = FifoSemanticColors(
    success = FifoColors.SuccessSoft,
    onSuccess = FifoColors.SuccessInk,
    successContainer = FifoColors.SuccessContainerDark,
    onSuccessContainer = FifoColors.SuccessContainerLight,
)

val LocalFifoSemanticColors = staticCompositionLocalOf { FifoLightSemanticColors }

/**
 * Envuelve el contenido de la app en [MaterialTheme] con los tokens de Fifo.
 * Se aplica una sola vez en la raíz de composición (`MainActivity.setContent`).
 */
@Composable
fun FifoTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) FifoDarkColorScheme else FifoLightColorScheme
    val semanticColors = if (darkTheme) FifoDarkSemanticColors else FifoLightSemanticColors
    CompositionLocalProvider(LocalFifoSemanticColors provides semanticColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = FifoTypography,
            shapes = FifoShapes,
            content = content,
        )
    }
}

/** Accesores de tema al estilo `MaterialTheme.colorScheme`. */
object FifoTheme {
    /** Semánticos de éxito/escuchando con contraste AA según el tema activo. */
    val semantic: FifoSemanticColors
        @Composable
        @ReadOnlyComposable
        get() = LocalFifoSemanticColors.current
}
