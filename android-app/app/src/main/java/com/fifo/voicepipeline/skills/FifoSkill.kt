package com.fifo.voicepipeline.skills

/**
 * Resultado de la ejecución de un Skill de Fifo.
 *
 * @property success Indica si la herramienta se ejecutó correctamente.
 * @property spokenFeedback La frase de la habilidad. En el camino mecánico se locuta tal
 *   cual (latencia); cuando la herramienta la invoca el modelo viaja como
 *   `fallback_phrase` y solo se locuta si el modelo no redactó (#46 5f). Vacío cuando el
 *   resultado es un hecho y quien lo redacta es el modelo (#46 4d): el payload no es
 *   la respuesta.
 * @property data Metadatos o información devuelta por la herramienta.
 */
data class SkillResult(
    val success: Boolean,
    val spokenFeedback: String,
    val data: Map<String, Any?> = emptyMap(),
    /**
     * Hechos de contexto para que el LLM redacte (extractos, titulares, snippets). Los
     * publica `ToolPayloadFilter.facts()` junto con `data`: una clave que no esté en su
     * lista no llega al modelo (#46 5f).
     */
    val additionalData: Map<String, Any?> = emptyMap()
)

/**
 * Interfaz base para cualquier herramienta o habilidad que Fifo puede invocar
 * autónomamente durante la conversación.
 */
interface FifoSkill {
    /** Nombre identificador de la herramienta para Function Calling (ej: "set_reminder") */
    val name: String

    /** Descripción clara de cuándo y cómo el LLM debe utilizar esta herramienta */
    val description: String

    /** Esquema JSON en formato OpenAI/Groq Tools API para los argumentos requeridos */
    val parameterSchemaJson: String

    /**
     * Ejecuta la habilidad con los argumentos proporcionados por el LLM o el parser de voz.
     */
    suspend fun execute(args: Map<String, Any?>): SkillResult
}
