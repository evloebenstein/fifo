package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.ProactiveIdea
import kotlinx.coroutines.CancellationException

/**
 * Pasada diaria de ideación (issue #23): pide al modelo 1–3 temas con el contexto
 * del grafo y persiste solo lo que sigue siendo honesto decir.
 *
 * Es un módulo puro de JVM: recibe el almacén, el puerto, el reloj y la señal de
 * red como costuras. El worker de WorkManager es la única línea de unión con
 * Android, así que todas las garantías (consentimiento, techo de una pasada por
 * día, techo de intentos, caducidad del input, silencio ante el fallo) se prueban
 * sin emulador ni red.
 */
class ProactiveIdeationRunner(
    private val store: ProactiveIdeaStore,
    private val port: ProactiveIdeaPort,
    private val contextWindow: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val isOnline: () -> Boolean = { true },
    private val log: (String) -> Unit = {}
) {

    /**
     * Reglas del presupuesto diario:
     * 1. sin consentimiento, no se toca ni el puerto;
     * 2. un día, una pasada consumida (clave local `yyyy-MM-dd`, robusta a Doze y
     *    reinicios porque vive en disco, no en el temporizador de WorkManager);
     * 3. un día, **a lo sumo una llamada al modelo** ([ProactiveIdeationPolicy.MAX_ATTEMPTS_PER_DAY]).
     *    El intento se persiste antes de usar el puerto, así que ni un fallo ni un
     *    arranque repetido del worker pueden convertir el feature en un consumidor
     *    de cuota: la puerta es código, no convención del programador;
     * 4. sin red no se gasta nada: el día queda libre para cuando vuelva.
     *
     * Un fallo del modelo **no** persiste idea: la promesa de "nada enlatado por
     * las dudas" se cumple aquí, en el único punto que escribe la pendiente.
     */
    suspend fun runDailyPass(): IdeationOutcome {
        if (!store.hasConsent()) {
            log("ideación: consentimiento apagado; ninguna pasada")
            return IdeationOutcome.NO_CONSENT
        }
        val now = clock()
        val day = ProactiveIdeationPolicy.dayKeyOf(now)
        if (store.lastPassDay() == day) {
            log("ideación: el día $day ya consumió su pasada")
            return IdeationOutcome.ALREADY_RAN
        }
        if (store.attemptCount(day) >= ProactiveIdeationPolicy.MAX_ATTEMPTS_PER_DAY) {
            log("ideación: techo de intentos de $day alcanzado; silencio")
            return IdeationOutcome.ATTEMPT_LIMIT
        }
        if (!isOnline()) {
            log("ideación: sin red; el día no se consume")
            return IdeationOutcome.OFFLINE
        }

        store.recordAttempt(day)
        val capped = ProactiveIdeationPolicy.capWords(
            contextWindow(),
            ProactiveIdeationPolicy.IDEATION_INPUT_MAX_WORDS
        )
        val raw = try {
            port.proposeIdeaCandidates(capped)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            log("ideación: el modelo falló (${failure.message}); sin idea persistida")
            return IdeationOutcome.FAILED
        }
        if (raw == null) {
            log("ideación: respuesta ausente; sin idea persistida")
            return IdeationOutcome.FAILED
        }
        val parsed = ProactiveIdeationPolicy.parseCandidates(raw)
        if (parsed == null) {
            log("ideación: respuesta no estructurada; sin idea persistida")
            return IdeationOutcome.FAILED
        }

        store.setLastPassDay(day)
        val candidates = ProactiveIdeationPolicy.sanitize(parsed)
        if (candidates.isEmpty()) {
            log("ideación: el modelo no propuso nada sano; la pasada consumió el día")
            return IdeationOutcome.NO_USABLE_IDEA
        }
        store.savePendingIdea(
            ProactiveIdea(id = "idea_$now", candidates = candidates, generatedAtMillis = now)
        )
        log("ideación: ${candidates.size} candidatos pendientes para hoy")
        return IdeationOutcome.GENERATED
    }
}

/**
 * Resultado de la pasada. [FAILED] y [OFFLINE] dejan el día abierto a reintentos
 * acotados; [ALREADY_RAN], [ATTEMPT_LIMIT] y [NO_USABLE_IDEA] lo cierran en
 * silencio sin persistir nada hablable.
 */
enum class IdeationOutcome {
    NO_CONSENT,
    ALREADY_RAN,
    ATTEMPT_LIMIT,
    OFFLINE,
    FAILED,
    NO_USABLE_IDEA,
    GENERATED
}
