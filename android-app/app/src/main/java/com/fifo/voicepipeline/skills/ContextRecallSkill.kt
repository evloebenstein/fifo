package com.fifo.voicepipeline.skills

import android.util.Log
import com.fifo.voicepipeline.data.model.DeepContextResult

/**
 * Skill que permite a Fifo buscar contexto profundo de conversaciones pasadas
 * cuando la ventana de contexto compacto (on-device) no tiene suficiente detalle.
 *
 * ARQUITECTURA DE DOBLE CAPA:
 * 1. Capa local (rápida): los últimos fragmentos compactos se inyectan en cada
 *    llamada al LLM como contexto previo.
 * 2. Capa profunda (este skill): el LLM la invoca cuando detecta una laguna o
 *    necesita un detalle. `ConversationContext.searchDeep()` consulta el
 *    backend y cae al índice local si no hay red.
 *
 * El resultado es **payload**, no una frase: el contexto recuperado viaja en
 * `data` y el LLM redacta la respuesta. Si no hay evidencia, se devuelve
 * `context_status = no_evidence` para que lo diga con honestidad; nunca se
 * inventa ni se usa una frase enlatada (ADR-0049).
 */
class ContextRecallSkill(
    private val deepSearch: suspend (String) -> DeepContextResult
) : FifoSkill {

    companion object {
        private const val TAG = "ContextRecallSkill"
    }

    override val name: String = "recall_past_context"

    override val description: String =
        "Busca en la memoria profunda y el grafo de conocimiento relacional de Fifo (GraphRAG): " +
            "lugares visitados, qué restaurante era, qué dijo una persona o doctora, anécdotas, " +
            "gustos o temas olvidados. Úsalo cuando el usuario pregunte por algo hablado antes o " +
            "cuando falte un detalle. La política completa de cuándo buscar está en el contexto del sistema."

    override val parameterSchemaJson: String = """
    {
        "type": "object",
        "properties": {
            "query": {
                "type": "string",
                "description": "Término, lugar, comida, persona, receta o pista temporal a buscar en la memoria (ej: 'restaurante con María año pasado', 'receta doctora', 'vestimenta nieta', 'dónde fui ayer')"
            },
            "context_hint": {
                "type": "string",
                "description": "Pista adicional sobre qué tipo de información buscas (ej: 'nombre de local', 'detalle de receta', 'fecha de evento', 'persona', 'ropa')"
            }
        },
        "required": ["query"]
    }
    """.trimIndent()

    override suspend fun execute(args: Map<String, Any?>): SkillResult {
        val query = args["query"]?.toString()?.trim() ?: ""
        val contextHint = args["context_hint"]?.toString()?.trim() ?: ""

        if (query.isBlank()) {
            return SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf("context_status" to "missing_query")
            )
        }

        Log.i(TAG, "Buscando contexto profundo GraphRAG: query='$query', hint='$contextHint'")

        val result = deepSearch(query)

        // El estado lo decide quien recuperó, no este skill. `found` existió un
        // momento y se borró: derivar el estado de "hay excerpts" lavaba la ruta
        // degradada, porque el backend distingue `synthesized` (correlacionó el
        // modelo) de `fallback` (ensamblado determinista) y las dos traen excerpts.
        // Vacío = índice local o backend anterior a #22.
        val status = result.contextStatus.ifBlank {
            if (result.relevantExcerpts.isNotEmpty()) "local" else "no_evidence"
        }

        return if (status != "no_evidence") {
            Log.i(
                TAG,
                "Contexto $status: ${result.conversationsSearched} charlas revisadas, " +
                    "${result.relevantExcerpts.size} coincidencias"
            )
            val payload = mutableMapOf(
                "context_status" to status,
                "query" to query,
                "synthesized_context" to result.synthesizedContext,
                "excerpts" to result.relevantExcerpts.joinToString("\n"),
                "found_entities" to result.foundEntities.joinToString(", "),
                "conversations_searched" to result.conversationsSearched.toString()
            )
            if (result.synthesisEngine.isNotBlank()) {
                payload["synthesis_engine"] = result.synthesisEngine
            }
            if (result.correlations.isNotEmpty()) {
                payload["correlations"] = result.correlations.joinToString("\n")
            }
            if (result.informationGaps.isNotEmpty()) {
                payload["information_gaps"] = result.informationGaps.joinToString("\n")
            }
            if (result.truncated) {
                payload["truncated"] = "true"
            }
            SkillResult(
                success = true,
                spokenFeedback = "",
                data = payload
            )
        } else {
            Log.i(TAG, "No se encontró contexto para: '$query'")
            SkillResult(
                success = true,
                spokenFeedback = "",
                data = mapOf(
                    "context_status" to "no_evidence",
                    "query" to query
                )
            )
        }
    }
}
