package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.ProactiveIdea
import com.fifo.voicepipeline.data.model.ProactiveIdeaCandidate

/**
 * Dobles del harness de ideación (issue #23). Viven aparte para que cada
 * pantalla de garantía —runner, dispatcher, almacén— juzgue el mismo contrato.
 */

internal class FakeProactiveIdeaStore(consent: Boolean = false) : ProactiveIdeaStore {

    /**
     * Se llama `consentGranted`, no `consent`: una propiedad con ese nombre
     * generaría en JVM `setConsent(Z)`, que choca con el método de la interfaz.
     */
    var consentGranted: Boolean = consent

    var lastPass: String? = null
    var pending: ProactiveIdea? = null
    var spokenDay: String? = null
    private val attempts = mutableMapOf<String, Int>()

    /** Contador de reclamos: prueba que la entrega pasa por el paso atómico. */
    var claimCalls = 0

    override fun hasConsent(): Boolean = consentGranted
    override fun setConsent(granted: Boolean) { consentGranted = granted }
    override fun lastPassDay(): String? = lastPass
    override fun setLastPassDay(day: String) { lastPass = day }
    override fun attemptCount(day: String): Int = attempts[day] ?: 0
    override fun recordAttempt(day: String) { attempts[day] = attemptCount(day) + 1 }
    override fun pendingIdea(): ProactiveIdea? = pending
    override fun savePendingIdea(idea: ProactiveIdea) { pending = idea }
    override fun clearPendingIdea() { pending = null }
    override fun lastSpokenDay(): String? = spokenDay

    /** Mismo contrato de atomicidad que [PrefsProactiveIdeaStore]: un solo paso. */
    override fun claimForSpeech(ideaId: String, day: String): ProactiveIdea? {
        claimCalls++
        if (spokenDay == day) return null
        val current = pending ?: return null
        if (current.id != ideaId) return null
        pending = null
        spokenDay = day
        return current
    }
}

internal class RecordingProactiveIdeaPort(
    var response: String? = null,
    var failure: Throwable? = null
) : ProactiveIdeaPort {

    val inputs = mutableListOf<String>()

    override suspend fun proposeIdeaCandidates(cappedContext: String): String? {
        inputs += cappedContext
        failure?.let { throw it }
        return response
    }
}

/**
 * Constructor de la idea pendiente. El día va primero y el `id` al final: así los
 * casos que solo cambian candidatos se leen de izquierda a derecha y Kotlin
 * permite la forma posicional del vararg (named + positioned mezclados no se
 * pueden compilar).
 */
internal fun idea(
    generatedAtMillis: Long,
    vararg candidates: ProactiveIdeaCandidate,
    id: String = "idea_1"
) = ProactiveIdea(id = id, candidates = candidates.toList(), generatedAtMillis = generatedAtMillis)

internal fun candidate(
    text: String,
    kind: String = ProactiveIdeationPolicy.KIND_GENERAL,
    ref: String = ""
) = ProactiveIdeaCandidate(text = text, kind = kind, ref = ref)
