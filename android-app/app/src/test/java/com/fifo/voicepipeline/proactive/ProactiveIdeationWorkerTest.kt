package com.fifo.voicepipeline.proactive

import androidx.work.ListenableWorker
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Política de reintentos del worker (issue #23). Solo se prueba `resultFor`:
 * es la parte de dominio. La clase completa no tiene ninguna costura de voz —
 * el worker no puede hablar aunque quisiera— y por eso no hay nada que
 * inyectar ahí.
 */
class ProactiveIdeationWorkerTest {

    private fun assertRetry(result: ListenableWorker.Result) {
        assertTrue("se esperaba retry, llegó $result", result is ListenableWorker.Result.Retry)
    }

    private fun assertSuccess(result: ListenableWorker.Result) {
        assertTrue("se esperaba success, llegó $result", result is ListenableWorker.Result.Success)
    }

    @Test
    fun `un fallo del modelo cierra el día, reintentar sería un segundo Groq call`() {
        // El presupuesto del #23 es una consulta diaria y el intento ya se gastó
        // antes de tocar la red, así que ni el primer fallo reintenta.
        assertSuccess(ProactiveIdeationWorker.resultFor(IdeationOutcome.FAILED, attempt = 0))
        assertSuccess(
            ProactiveIdeationWorker.resultFor(
                IdeationOutcome.FAILED,
                attempt = ProactiveIdeationWorker.MAX_WORKER_ATTEMPTS - 1
            )
        )
    }

    @Test
    fun `estar sin red reintenta porque el día no se gastó y puede valer más tarde`() {
        assertRetry(ProactiveIdeationWorker.resultFor(IdeationOutcome.OFFLINE, attempt = 1))
        assertSuccess(ProactiveIdeationWorker.resultFor(IdeationOutcome.OFFLINE, attempt = 2))
    }

    @Test
    fun `los resultados que cerraron el día no reintentan nunca`() {
        for (outcome in listOf(
            IdeationOutcome.GENERATED,
            IdeationOutcome.ALREADY_RAN,
            IdeationOutcome.NO_USABLE_IDEA,
            IdeationOutcome.ATTEMPT_LIMIT,
            IdeationOutcome.NO_CONSENT
        )) {
            assertSuccess(ProactiveIdeationWorker.resultFor(outcome, attempt = 0))
        }
    }
}
