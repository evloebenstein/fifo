package com.fifo.voicepipeline.data.model

/**
 * Candidato de idea proactive generado por el LLM (issue #23).
 *
 * Es payload, no locución: la frase llega ya redactada por el modelo, pero el
 * pipeline solo la hablará si sigue siendo cierta al momento de entregarla.
 * [kind] y [ref] existen para que la frescura sea verificable: un recordatorio
 * completado o una ruta terminada invalidan su idea.
 */
data class ProactiveIdeaCandidate(
    val text: String,
    /** "reminder", "route" o "general" (constantes de `ProactiveIdeationPolicy`). */
    val kind: String = "",
    /** Título o id del recordatorio, o nombre de la ruta; vacío si es general. */
    val ref: String = ""
)

/**
 * Idea del día persistida por el worker (issue #23).
 *
 * Modelo puro: no conoce Android ni WorkManager. [generatedAtMillis] es la única
 * base para caducar; la marca de "ya hablada hoy" vive en el almacén para que el
 * reclamo y el borrado sean una sola transacción.
 */
data class ProactiveIdea(
    val id: String,
    val candidates: List<ProactiveIdeaCandidate>,
    val generatedAtMillis: Long
)
