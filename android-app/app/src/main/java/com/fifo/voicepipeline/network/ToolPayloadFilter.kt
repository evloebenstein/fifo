package com.fifo.voicepipeline.network

/**
 * Lo que el modelo recibe del resultado de una herramienta (#46 5d).
 *
 * El filtro vivía como una lista inline dentro de `GroqDialogClient`, así que el
 * contrato de qué claves sobreviven solo se podía leer del fuente, no ejecutar. Con
 * un dueño se puede correr el filtro real sobre el payload real, que es la única
 * prueba de que el hecho llega al modelo.
 *
 * Una clave que no está acá no es información: es un hueco que el modelo rellena solo.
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