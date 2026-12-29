package com.fifo.voicepipeline.skills

/**
 * El hecho de abrir una app de mapas (#46 5g).
 *
 * `screen_opened` era lo que se **pidió**, no lo que pasó: `NavigationDirectionsSkill` lo
 * escribía `true` a mano al lado de un `success` calculado del puerto, y `MapsSkill`
 * publicaba el parámetro `open_screen_map`. Con el mapa sin abrir, el modelo recibía el
 * encargo de informar con un hecho falso delante y la frase de respaldo anunciaba una
 * ruta abierta que no existía.
 *
 * El segundo slot del puerto no es un nombre de app cuando falla: es una oración
 * («Error al abrir la aplicación de mapas», `FifoLocationHelper.startNavigation`).
 * Publicarla como `app_used` era meter una frase en un campo de hechos, así que el nombre
 * solo viaja cuando la app sí abrió; el fallo viaja como `error` y `detail`, que es el
 * vocabulario que la regla 10 del system prompt ya encarga narrar.
 *
 * Un solo dueño para los dos consumidores: dos vocabularios escritos a mano son el
 * defecto que 5e cerró con el filtro de claves, un nivel más abajo.
 */
internal fun mapLaunchFacts(
    opened: Boolean,
    destination: String,
    appUsed: String? = null
): Map<String, Any?> {
    if (!opened) {
        return mapOf(
            "screen_opened" to false,
            "error" to "map_app_unavailable",
            "detail" to "no se abrió ninguna app de mapas para $destination"
        )
    }
    return if (appUsed == null) mapOf("screen_opened" to true)
    else mapOf("screen_opened" to true, "app_used" to appUsed)
}
