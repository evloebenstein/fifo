package com.fifo.voicepipeline.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Escala de formas Material 3 (issue #18).
 *
 * Una sola escalera de radios coherente (8 → 12 → 16 → 24 → 28dp) que
 * sustituye progresivamente los 13 radios ad-hoc del código actual.
 * Elevación tonal con roles de superficie, no sombras decorativas.
 */
object FifoRadii {
    val extraSmall = 8.dp   // chips, pills, campos pequeños
    val small = 12.dp       // botones, inputs
    val medium = 16.dp      // tarjetas y contenedores
    val large = 24.dp       // hojas, diálogos
    val extraLarge = 28.dp  // superficies destacadas (hero, sheet de voz)
}

val FifoShapes = Shapes(
    extraSmall = RoundedCornerShape(FifoRadii.extraSmall),
    small = RoundedCornerShape(FifoRadii.small),
    medium = RoundedCornerShape(FifoRadii.medium),
    large = RoundedCornerShape(FifoRadii.large),
    extraLarge = RoundedCornerShape(FifoRadii.extraLarge),
)
