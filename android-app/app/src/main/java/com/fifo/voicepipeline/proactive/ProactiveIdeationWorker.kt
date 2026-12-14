package com.fifo.voicepipeline.proactive

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

/**
 * Pasada diaria de ideación en segundo plano (issue #23).
 *
 * El worker solo genera y persiste: nunca habla, no toca `CaptureArbiter` ni el
 * TTS, y no conoce la sesión de voz. La entrega pertenece a
 * [ProactiveIdeaDispatcher], que decide en el momento de despertar o de iniciar
 * ruta si la idea sigue siendo fresca. Así el trabajo de red queda desacoplado
 * del micrófono y no puede interponerse en un turno del usuario.
 *
 * El ritmo real lo pone [ProactiveIdeationRunner] con el día persistido: aunque
 * WorkManager desperte varias veces por día (flex window, Doze, reinicio,
 * reintento), toda pasada extra sale con ALREADY_RAN o ATTEMPT_LIMIT sin llamar
 * al modelo. Como máximo una consulta a Groq por día, en código.
 */
class ProactiveIdeationWorker(
    appContext: Context,
    params: WorkerParameters,
    private val runner: ProactiveIdeationRunner
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = try {
        resultFor(runner.runDailyPass(), runAttemptCount)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        // Un fallo inesperado se trata como un FAILED de la pasada: el cupo diario
        // ya pudo estar gastado y reintentar sería un segundo Groq call el mismo
        // día. Nunca produce una idea a medias (el runner solo persiste éxitos).
        resultFor(IdeationOutcome.FAILED, runAttemptCount)
    }

    companion object {
        /**
         * Reintentos del programador por día. Solo cubren el caso que no cuesta
         * nada ([IdeationOutcome.OFFLINE]): sin red no se llamó al modelo ni se
         * consumió el intento diario. Un fallo con red ya gastó el único Groq call
         * autorizado (#23), así que ese día se cierra en silencio.
         */
        const val MAX_WORKER_ATTEMPTS = 3

        /**
         * Tabla de decisión pura, expuesta para probarla en JVM sin Android:
         * el día sigue disponible para reintentar solo cuando la pasada no tocó la
         * red. Un GENERATED, un ALREADY_RAN, un NO_USABLE_IDEA, un ATTEMPT_LIMIT,
         * un NO_CONSENT y —sobre todo— un FAILED no reintentan: reintentar un
         * fallo sería pagar un segundo Groq call el mismo día.
         */
        internal fun resultFor(outcome: IdeationOutcome, attempt: Int): Result = when (outcome) {
            IdeationOutcome.OFFLINE ->
                if (attempt + 1 < MAX_WORKER_ATTEMPTS) Result.retry() else Result.success()
            else -> Result.success()
        }
    }
}
