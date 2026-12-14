package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.ProactiveIdea

/**
 * Costura de persistencia del paso diario (issue #23).
 *
 * Dueño único de tres hechos: el consentimiento, la marca de la última pasada y
 * la idea pendiente. Vive detrás de una interfaz porque el almacén real son
 * `SharedPreferences` de Android y el harness de pruebas necesita el mismo
 * contrato en JVM sin emulador (regla de costuras inyectables).
 *
 * [claimForSpeech] es la única forma de consumir una idea: marca y entrega en un
 * solo paso, de modo que un cierre del proceso a mitad de la locución no pueda
 * reproducir la idea mañana.
 */
interface ProactiveIdeaStore {

    fun hasConsent(): Boolean

    fun setConsent(granted: Boolean)

    /** Día local (yyyy-MM-dd) de la última pasada ya consumida del presupuesto. */
    fun lastPassDay(): String?

    fun setLastPassDay(day: String)

    /** Intentos de llamada al modelo hechos hoy (el techo de cuota diario). */
    fun attemptCount(day: String): Int

    fun recordAttempt(day: String)

    fun pendingIdea(): ProactiveIdea?

    fun savePendingIdea(idea: ProactiveIdea)

    fun clearPendingIdea()

    fun lastSpokenDay(): String?

    /**
     * Reclamo atómico: devuelve la idea pendiente solo si es [ideaId] y [day] no
     * está consumida todavía; en ese mismo paso la borra del estado pendiente y
     * marca el día como hablado. Cualquier otro caso devuelve `null` sin tocar
     * nada.
     */
    fun claimForSpeech(ideaId: String, day: String): ProactiveIdea?
}
