package com.fifo.voicepipeline

import android.app.Application
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.fifo.voicepipeline.data.AppGraph
import com.fifo.voicepipeline.proactive.ProactiveIdeationWorker
import com.fifo.voicepipeline.proactive.ProactiveIdeationWorkerFactory
import java.util.concurrent.TimeUnit

/**
 * Punto de entrada del proceso.
 *
 * Construye el [AppGraph] una sola vez en `onCreate`, de modo que la actividad,
 * el servicio en primer plano y los receivers lean la misma instancia de los
 * módulos. Ninguno de ellos debe volver a crear almacenamiento (ADR-0049).
 *
 * Además aloja el único programador del proyecto (issue #23): WorkManager no
 * existía aquí y la ideación diaria necesita un disparador que sobreviva Doze y
 * reinicios sin mantener un servicio propio.
 */
class FifoApplication : Application(), Configuration.Provider {

    /**
     * La fábrica recibe el grafo como función: WorkManager puede consultar la
     * configuración antes de este `onCreate` en ciertos órdenes de arranque, y el
     * grafo solo se resuelve al construir cada worker, cuando ya está instalado.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(ProactiveIdeationWorkerFactory { AppGraph.requireInstance() })
            .build()

    override fun onCreate() {
        super.onCreate()
        AppGraph.install(this)
        scheduleProactiveIdeation()
    }

    /**
     * Cadencia de la pasada diaria (issue #23): un trabajo periódico único con
     * intervalo de 24 h y ventana flexible de 12 h. La flex window deja que
     * Android agrupe el trabajo con otros y lo mueva dentro de media jornada:
     * el momento exacto no importa porque el día consumido vive en `fifo_prefs`,
     * no en el temporizador. El constraint de red evita gastar el día sin salida;
     * tras un reinicio WorkManager reprograma solo desde su disco.
     *
     * [ExistingPeriodicWorkPolicy.KEEP] hace idempotente cada arranque: el
     * schedule nunca reemplaza una cuenta atrás viva ni duplica el trabajo.
     */
    private fun scheduleProactiveIdeation() {
        // Un fallo programando no puede tumbar el arranque del asistente, pero
        // queda trazable.
        runCatching {
            val request = PeriodicWorkRequestBuilder<ProactiveIdeationWorker>(
                24L, TimeUnit.HOURS,
                12L, TimeUnit.HOURS
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    30L, TimeUnit.SECONDS
                )
                .build()
            WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }.onFailure { error ->
            Log.w("FifoApplication", "Ideación no programada: ${error.message}")
        }
    }

    private companion object {
        const val WORK_NAME = "fifo-proactive-ideation"
    }
}
