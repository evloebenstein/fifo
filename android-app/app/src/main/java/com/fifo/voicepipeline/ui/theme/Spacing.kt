package com.fifo.voicepipeline.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Tokens de espaciado y objetivos táctiles (issue #18).
 *
 * Escala única de whitespace para reemplazar los Spacer ad-hoc:
 * xs 4 · sm 8 · md 16 · lg 24 · xl 32 · xxl 48 (dp).
 *
 * Audiencia adulto mayor: todo objetivo táctil ≥48dp y separación entre
 * objetivos ≥8dp. El padding horizontal de pantalla recomendado es `md`
 * (16dp) o `lg` (24dp) según densidad; nunca menos.
 */
object FifoSpacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 16.dp
    val lg = 24.dp
    val xl = 32.dp
    val xxl = 48.dp

    /** Objetivo táctil mínimo (Material + accesibilidad adulto mayor). */
    val minTouchTarget = 48.dp

    /** Separación mínima entre objetivos táctiles adyacentes. */
    val touchTargetGap = 8.dp
}
