package com.fifo.voicepipeline.network

import android.content.Context
import android.content.SharedPreferences
import com.fifo.voicepipeline.BuildConfig
import com.fifo.voicepipeline.data.AppGraph
import com.fifo.voicepipeline.proactive.ProactiveIdeaPort

/**
 * Costura de red de la ideación (issue #23): la única línea del paquete
 * `proactive` hacia Groq. Reutiliza el camino frontal del teléfono —mismo
 * `CloudApiClient`, misma resolución de clave que `MainActivity`— en una
 * instancia propia para no mezclar el historial conversacional del pipeline
 * con una pasada de fondo.
 *
 * La clave se lee al construir, no se copia ni se loguea: si falta, el cliente
 * devuelve `null` y el runner registra el fallo. El fallo consume el intento
 * diario —así lo exige el techo de un Groq call por día (#23)— pero no persiste
 * ninguna idea, así que el momento de entrega guarda silencio.
 */
internal class GroqProactiveIdeaPort(
    context: Context,
    private val graph: AppGraph
) : ProactiveIdeaPort {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("fifo_prefs", Context.MODE_PRIVATE)

    private val client = CloudApiClient(
        groqApiKey = resolveKey(),
        openAiApiKey = "",
        context = context.applicationContext,
        contextProvider = graph.conversationContext
    ).apply {
        identity = graph.identity
        memory = graph.memory
    }

    private fun resolveKey(): String =
        (prefs.getString("groq_api_key", "") ?: "").ifBlank { BuildConfig.GROQ_API_KEY }

    override suspend fun proposeIdeaCandidates(cappedContext: String): String? =
        client.proposeProactiveIdeas(cappedContext)
}
