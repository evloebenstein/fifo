package com.fifo.voicepipeline.skills

/**
 * Hechos de orientación de una ruta o un local, en el vocabulario que ve el modelo.
 *
 * El rumbo es un número, no una oración: `RelativeTurnInfo.instruction` («gire a su
 * derecha») es la frase de respaldo offline y no viaja en el payload. El modelo compone
 * con [turnDegrees] y [cardinalDirection]; antes `differenceDegrees` se calculaba y no lo
 * leía nadie en el árbol (ADR-0067, #46 5h).
 *
 * [turnDegrees] es el giro en sentido horario desde donde apunta el teléfono hasta el
 * destino: 0 = de frente, 90 = a su derecha, 180 = a sus espaldas, 270 = a su izquierda.
 */
internal fun orientationFacts(
    cardinalDirection: String,
    turnDegrees: Int,
    isFacingTarget: Boolean
): Map<String, Any?> = mapOf(
    "cardinal_direction" to cardinalDirection,
    "turn_degrees" to turnDegrees,
    "facing_target" to isFacingTarget
)
