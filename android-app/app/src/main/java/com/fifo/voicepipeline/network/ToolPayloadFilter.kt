package com.fifo.voicepipeline.network

import com.fifo.voicepipeline.skills.SkillResult

/**
 * Lo que el modelo recibe del resultado de una herramienta (#46 5d/5e/5f).
 *
 * El filtro vivía como una lista inline dentro de `GroqDialogClient`, así que el
 * contrato de qué claves sobreviven solo se podía leer del fuente, no ejecutar. Con
 * un dueño se puede correr el filtro real sobre el payload real, que es la única
 * prueba de que el hecho llega al modelo.
 *
 * Una clave que no está acá no es información: es un hueco que el modelo rellena solo.
 *
 * **Los tres caminos que serializan un resultado para el modelo pasan por acá**
 * (#46 5e): la primera ronda de herramientas, la segunda (encadenada) y la narración
 * del hecho que ya resolvió el fast-path. Dos de ellos mandaban `data` crudo, así que
 * el mismo payload llegaba distinto según el camino: el contrato dependía de por dónde
 * entraba la persona.
 *
 * Se publica una clave si el modelo la necesita para **componer la respuesta** o para
 * **ejercer un parámetro que el catálogo ya publica**. No se publica una bandera de
 * control que solo lee el pipeline: `keep_listening` la consumen `VoiceSession` y
 * `VoicePipelineManager` para abrir la ventana de seguimiento, y no es un hecho que
 * valga la pena narrar. Tampoco un duplicado de algo que ya viaja (`success`) ni un
 * dato de presentación de la UI (`icon`).
 *
 * Siguen fuera, con su razón (#46 5f): `rssi` es un dBm crudo y ninguna parte del árbol
 * publica qué significa, así que el modelo tendría que inventar si la señal es buena;
 * `hour`/`minute`/`period` son la misma hora que ya viaja en `time_formatted` y `date`;
 * `destination_lat`/`destination_lon` no las acepta ningún esquema del catálogo como
 * parámetro. `id` no está en la lista y sí llega: viaja anidado dentro de `reminders`,
 * y el filtro decide sobre las claves de primer nivel.
 *
 * Cuatro claves de rumbo se borraron por no tener productor (#46 5h): `cardinalDirection`,
 * `turn` y `heading` no aparecen en ningún archivo de `src/main` fuera de esta lista, y
 * `relative_instruction` perdió su único productor cuando la sesión de ruta pasó a mandar
 * el número. Una clave que nadie produce no es información: es la invitación a que un
 * productor futuro elija la grafía equivocada.
 */
internal object ToolPayloadFilter {

    val PUBLISHED_KEYS: Set<String> = setOf(
        "destination", "distance_meters", "walking_minutes",
        "driving_minutes", "title",
        "summary", "screen_opened", "success",
        "is_plural", "nearby_places",
        // Contexto de ubicación y conciencia espacial
        "address", "city", "gps_active", "latitude", "longitude",
        // Contexto de telefonía y relaciones
        "action", "status", "caller", "caller_name", "phone",
        "relationship", "recent_context", "suggested_followup", "notes",
        // A quién le salió el SMS: sin el nombre y el número el modelo no puede decir
        // a quién le mandó el mensaje, ni a quién no encontró. Misma clase de dato que
        // `phone` en telefonía (#46 5d).
        "destination_name", "destination_number",
        // Contexto de hardware
        "feature", "state", "battery_level", "is_charging", "time_formatted", "volumePercent",
        // El hecho del fallo (#46 5a): sin estas tres el modelo recibe
        // `success = false` sin nada que narrar y rellena el hueco solo.
        "skill", "error", "detail",
        // Contexto y necesidad de navegación
        "street", "road", "blocks", "app_used",
        "needs_destination", "purpose_type", "route_active",
        "destination_address", "cardinal_direction",
        // El rumbo es un número, no una oración (#46 5h): `turn_degrees` es el giro
        // horario desde donde apunta el teléfono hasta el destino (0 = de frente,
        // 90 = a su derecha, 180 = a sus espaldas, 270 = a su izquierda) y
        // `facing_target` dice si ya apunta hacia allá. La oración armada («gire a su
        // derecha») es el respaldo offline y no viaja: con el número delante, lo más
        // barato para el modelo era repetirla.
        "turn_degrees", "facing_target",
        "planned_stops", "added_stop", "completed_stops",
        "paused", "pause_reason", "pause_minutes", "resumed",
        "corrected_route", "last_correction",
        "contextual_notes", "contextual_recommendations",
        // Hechos de las ramas del router que no tienen herramienta que los redacte
        // (#46 4d/5e): `spokenFeedback` vacío, así que quien habla es el modelo con
        // este dato delante. No tienen otro consumidor en `src/main`: existen para
        // narrarse, y sin publicarlos el modelo recibiría el encargo sin el hecho.
        "continuous_listening", "navigation_started", "navigation_cancelled",
        // Dónde se vio al robot por última vez (#46 5e). La rama sin coordenadas de
        // `FindFifoDeviceSkill` devuelve `success` calculado y `spokenFeedback` vacío,
        // así que llega a la narración del hecho: sin estas dos claves el modelo no
        // puede decir ni cuándo ni dónde se vio.
        "last_address", "last_seen_time",
        // `manage_reminders` publica `reminder_id` como parámetro y lo lee para
        // completar o borrar, pero el listado era el único sitio donde un id aparece
        // y estaba entero fuera del filtro: el modelo no podía obtener uno nunca y
        // la rama por id era inalcanzable (#46 5e, misma clase que `has_explicit_consent`
        // en 3c). `reminders` lleva los id, títulos y horas de los pendientes.
        "reminder_id", "reminders",
        // Clima y web (#46 5f): el número, la condición y la fuente son el hecho. Sin
        // ellos el modelo solo tenía la frase que la skill armó y la repetía.
        "temperature_celsius", "apparent_celsius", "condition", "wind_kmh",
        "articles_count", "results_count", "sources", "source",
        // El contenido que la skill deja en `additionalData` para el modelo (#46 5f):
        // titulares, extracto y snippets. El campo existía documentado como contexto
        // para el LLM y no lo leía nadie: el modelo veía solo el primer titular.
        "news_summary", "article_extract", "web_snippets",
        // Contactos (#46 5f): quién, qué relación, el número como se dice, cercanía y
        // memoria contextual; y para listar, cuántos y cuáles.
        "name", "role", "formatted_phone", "closeness", "memory",
        "relational_contacts", "count", "sample",
        // Agenda, perfil y mapa (#46 5f): cuándo es el evento, qué se guardó y desde
        // dónde sale la ruta. `icon` no entra: es presentación de la UI, no un hecho.
        "date", "time", "subtitle", "tags", "current_address",
        // Recordatorios (#46 5f): cuántos quedan y qué acción corrió. El payload de
        // completar y borrar no lleva `action`, así que el veredicto es el hecho.
        "completed", "deleted", "routine_linked",
        // El localizador y el estado de llamada (#46 5f): `room` es dónde está el robot y
        // `ringing` es el único hecho de la rama «no hay ninguna llamada sonando» —sin él
        // el modelo recibe `success = true` con `data` vacío y solo la frase enlatada.
        "room", "ringing",
        // Memoria profunda (recall_past_context)
        "context_status", "query", "synthesized_context", "excerpts",
        "found_entities", "conversations_searched",
        // Veredicto del contrato #22: sin estas claves el
        // respaldo filtra el estado honesto y el modelo ve
        // solo material sin origen.
        "synthesis_engine", "correlations", "information_gaps",
        "truncated"
    )

    fun compact(data: Map<String, Any?>): Map<String, Any?> = data.filterKeys { it in PUBLISHED_KEYS }

    /**
     * Los hechos de un resultado, vengan de `data` o de `additionalData` (#46 5f).
     *
     * `additionalData` está declarado en `SkillResult` como «datos adicionales de contexto
     * para que el LLM use en su respuesta» y **no lo leía nadie en todo `src`**: los
     * titulares completos, el extracto de Wikipedia y los snippets web morían en la skill
     * y el modelo solo veía el primer titular dentro de la frase enlatada.
     *
     * La mezcla vive acá y no en cada camino: dos sumas escritas a mano son la receta para
     * que un payload llegue distinto según por dónde entró la persona, que es el defecto
     * que 5e cerró con el filtro.
     */
    fun facts(result: SkillResult): Map<String, Any?> = compact(result.data + result.additionalData)

    /**
     * El sobre que recibe el modelo por una herramienta (#46 5f).
     *
     * La frase de la skill viaja como `fallback_phrase`, no como `spoken_feedback`: es
     * el respaldo para cuando el modelo no responde, no la respuesta. Con el nombre
     * anterior y sin instrucción, el modelo recibía una oración lista y ningún hecho,
     * y lo más barato era repetirla.
     */
    fun toolPayload(result: SkillResult): Map<String, Any?> = mapOf(
        "success" to result.success,
        "fallback_phrase" to result.spokenFeedback,
        "data" to facts(result)
    )
}