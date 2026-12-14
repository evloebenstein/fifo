package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.audio.TextSanitizer
import com.fifo.voicepipeline.data.model.ProactiveIdeaCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Momentos que el dueño del feature eligió para hablar: despertar e inicio de ruta. */
enum class ProactiveMoment { WAKE, ROUTE_START }

/**
 * Entrega la idea del día por la única salida de voz que ya existe (issue #23).
 *
 * Copia la disciplina de `NavigationNoticeDispatcher`, dueño del camino de los
 * avisos: el hecho se encola (coalescencia: mientras hay un drenaje, la oferta
 * nueva lo alimenta y no arranca un segundo), se espera a que el pipeline esté
 * libre **sin plazo**, y recién entonces se reclama y se locuta. Nunca redacta ni
 * improvisa: si en ese instante no hay una idea fresca, cierta y no hablada hoy,
 * el resultado es silencio — un fallback de cortesía sería justo la frase enlatada
 * que la regla 1 prohíbe.
 *
 * No conoce Android ni TTS: [awaitIdle], [isFresh] y [speak] son costuras, y [speak]
 * es el mismo selector de motor que ya elige el facade según el camino activo. Por
 * eso la idea nunca abre un segundo canal de audio ni compite con un turno: espera.
 */
internal class ProactiveIdeaDispatcher(
    private val scope: CoroutineScope,
    private val awaitIdle: suspend () -> Unit,
    private val store: ProactiveIdeaStore,
    private val isFresh: (ProactiveIdeaCandidate) -> Boolean,
    private val isSilenced: () -> Boolean = { false },
    private val speak: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {}
) {

    private val lock = Any()

    /** Última oferta sin drenar: si llegan varias, gana la más reciente. */
    private var pending: ProactiveMoment? = null
    private var draining = false

    /**
     * Registra un momento de entrega. Es barato y sincrónico: comprueba las
     * precondiciones evidentes y deja que el drenaje decida con el estado fresco.
     */
    fun offer(moment: ProactiveMoment) {
        if (!store.hasConsent()) return
        if (store.lastSpokenDay() == ProactiveIdeationPolicy.dayKeyOf(clock())) return
        if (isSilenced()) {
            log("ideación: $moment silenciado (pausa consciente)")
            return
        }
        if (store.pendingIdea() == null) return

        val startDrain = synchronized(lock) {
            pending = moment
            if (draining) false else { draining = true; true }
        }
        if (!startDrain) return

        scope.launch {
            try {
                drain()
            } finally {
                synchronized(lock) { draining = false }
            }
        }
    }

    private suspend fun drain() {
        while (true) {
            val moment = synchronized(lock) {
                val next = pending
                pending = null
                next
            } ?: return

            try {
                awaitIdle()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                log("ideación: la espera de turno falló (${failure.message}); silencio")
                continue
            }
            deliver(moment)
        }
    }

    /**
     * Decide y locuta con el estado del instante: la ventana de espera pudo durar
     * lo que dura una respuesta larga y, mientras tanto, el usuario pudo completar
     * el recordatorio o cerrar la ruta que daban sentido a la idea.
     */
    private fun deliver(moment: ProactiveMoment) {
        if (!store.hasConsent()) {
            store.clearPendingIdea()
            log("ideación: consentimiento retirado; idea descartada")
            return
        }
        val now = clock()
        val day = ProactiveIdeationPolicy.dayKeyOf(now)
        val idea = store.pendingIdea() ?: return
        if (ProactiveIdeationPolicy.isExpired(idea, now) || store.lastSpokenDay() == day) {
            store.clearPendingIdea()
            log("ideación ($moment): idea caducada o ya hablada hoy; silencio")
            return
        }
        val fresh = idea.candidates.filter(isFresh)
        if (fresh.isEmpty()) {
            store.clearPendingIdea()
            log("ideación ($moment): todo el candidato afirmaba algo falso; silencio")
            return
        }

        // Reclamo antes de hablar: si el proceso muere a mitad de la frase, la
        // idea ya no vuelve a sonar mañana.
        store.claimForSpeech(idea.id, day) ?: return

        val speech = TextSanitizer.cleanForSpeech(fresh.first().text)
        if (speech.isBlank()) {
            log("ideación ($moment): texto vacío tras sanear; silencio")
            return
        }
        log("ideación ($moment): locutando la idea del día")
        try {
            speak(speech)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            log("ideación ($moment): no se pudo locutar (${failure.message})")
        }
    }
}
