package com.fifo.voicepipeline.network

/**
 * Lo que el modelo recibe del resultado de una herramienta (#46 5d/5e).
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
 * valga la pena narrar.
 */
internal object ToolPayloadFilter {

    val PUBLISHED_KEYS: Set<String> = setOf(
        "destination", "distance_meters", "walking_minutes",
        "driving_minutes", "cardinalDirection", "title",
        "summary", "heading", "screen_opened", "success",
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
        "street", "road", "turn", "blocks", "app_used",
        "needs_destination", "purpose_type", "route_active",
        "destination_address", "relative_instruction", "cardinal_direction",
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
}