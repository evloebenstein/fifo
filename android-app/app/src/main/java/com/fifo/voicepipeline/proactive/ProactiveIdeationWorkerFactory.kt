package com.fifo.voicepipeline.proactive

import android.content.Context
import android.net.ConnectivityManager
import androidx.work.WorkerParameters
import androidx.work.WorkerFactory
import com.fifo.voicepipeline.data.AppGraph
import com.fifo.voicepipeline.network.GroqProactiveIdeaPort

/**
 * Construye [ProactiveIdeationWorker] con el grafo ya instalado.
 *
 * [graphProvider] es una función, no un `AppGraph`: WorkManager puede
 * inicializarse (por arranque bajo demanda de `androidx.startup`) en un orden
 * distinto al de `FifoApplication.onCreate`, y resolver el grafo en el momento
 * del registro habría podido fallar. Resolviéndolo en `createWorker` se lee
 * siempre después de `AppGraph.install(this)` y, además, cada pasada ve el
 * estado actual del dispositivo.
 */
class ProactiveIdeationWorkerFactory(
    private val graphProvider: () -> AppGraph
) : WorkerFactory() {

    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): androidx.work.ListenableWorker? {
        if (workerClassName != ProactiveIdeationWorker::class.java.name) return null

        val graph = graphProvider()
        val app = appContext.applicationContext
        val runner = ProactiveIdeationRunner(
            store = ProactiveIdeationSettings.store(app),
            port = GroqProactiveIdeaPort(app, graph),
            contextWindow = { graph.conversationContext.buildContextWindow() },
            isOnline = { isOnline(app) }
        )
        return ProactiveIdeationWorker(app, workerParameters, runner)
    }

    private fun isOnline(context: Context): Boolean {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true // sin gestor no hay criterio: dejar pasar la pasada
        return manager.activeNetwork != null
    }
}
