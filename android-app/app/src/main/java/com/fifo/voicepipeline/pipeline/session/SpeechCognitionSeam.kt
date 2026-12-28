package com.fifo.voicepipeline.pipeline.session

import com.fifo.voicepipeline.data.model.DialogTurn
import com.fifo.voicepipeline.network.ToolPayloadFilter
import com.fifo.voicepipeline.skills.FifoSkillRegistry
import com.fifo.voicepipeline.skills.SkillResult

/**
 * Cómo se le presenta al modelo que la persona solo dijo la invocación (#46 unidad 4a).
 *
 * Es una instrucción de *prompt*, no una locución: lo que Fifo dice lo redacta el
 * modelo con la hora, el período y la conversación en curso que ya viajan en el
 * system prompt. Vive junto a la costura porque los dos caminos del pipeline la
 * necesitan y una frase escrita dos veces en cada camino termina divergiendo.
 */
internal const val WAKE_ONLY_PROMPT = "El usuario acaba de decir 'Fifo' para iniciar una conversación."

/**
 * Consulta tal como la entiende el modelo: la frase de la persona, o [WAKE_ONLY_PROMPT]
 * si no quedó nada después de quitar la invocación.
 */
internal fun dialogPromptFor(query: String): String =
    if (query.isBlank() || query.equals("fifo", ignoreCase = true)) WAKE_ONLY_PROMPT else query

/**
 * Cómo se le pide al modelo que narre una acción que el fast-path ya resolvió (#46 4d, #46 5a).
 *
 * El hecho viaja como dato y la instrucción es «no lo vuelvas a ejecutar», nunca «di
 * esto». Vive junto a la costura porque los dos caminos del pipeline la necesitan: una
 * frase escrita por camino termina divergiendo, y aquí no hay frase escrita.
 *
 * El encargo depende de si la acción salió: decir «informa que ya quedó hecho» sobre un
 * resultado `success = false` le ordenaría al modelo mentirle a la persona. Un fallo del
 * teléfono no es un estado de fallback (no es falta de red ni de cuota), así que también
 * lo redacta el modelo; la oración plantilla solo suena si el modelo no está, por
 * [DialogTurn.Unavailable].
 *
 * El hecho se filtra con el mismo dueño que el camino de herramientas (`ToolPayloadFilter`,
 * #46 5e). Antes esta función tenía su propia lista de exclusión, así que lo que el modelo
 * veía dependía de por dónde entraba el turno. Las banderas de control que solo lee el
 * pipeline (`keep_listening`) no están publicadas, y por eso no se narran.
 */
internal fun factPromptFor(query: String, result: SkillResult): String = buildString {
    append(query)
    if (result.success) {
        append("\nLa app ya ejecutó esta acción en el teléfono: no la vuelvas a ejecutar ni pidas ")
        append("confirmación. Informa a la persona en una sola frase breve que ya quedó hecho.")
    } else {
        append("\nLa app intentó esta acción en el teléfono y no pudo completarla: no la vuelvas a ")
        append("ejecutar ni digas que quedó hecha. Comunica en una sola frase breve lo que el hecho ")
        append("indica, sin inventar un motivo que no esté ahí.")
    }
    val facts = ToolPayloadFilter.compact(result.data).entries
        .joinToString(", ") { (key, value) -> "$key=$value" }
    if (facts.isNotBlank()) {
        append(if (result.success) "\nHecho ejecutado: " else "\nLo que la app registró: ")
        append(facts)
    }
}

/**
 * Proveedor desacoplado de contexto ambiental, temporal y de memoria episódica.
 * Permite inyectar contexto enriquecido en producción o fixtures limpios en pruebas unitarias.
 */
interface ConversationContextProvider {
    fun buildContextWindow(): String
}

/**
 * Compatibilidad del proveedor histórico. **Deprecado (ADR-0049).**
 *
 * La composición real vive en `ConversationContext`, que `AppGraph` construye
 * con perfil, memoria, ubicación, navegación y la política de recuperación.
 * Este envoltorio solo delega para no romper firmas antiguas.
 */
@Deprecated(
    message = "Usa AppGraph.conversationContext / ConversationContext",
    replaceWith = ReplaceWith("AppGraph.requireInstance().conversationContext")
)
class DefaultConversationContextProvider(
    @Suppress("UNUSED_PARAMETER") context: android.content.Context? = null,
    @Suppress("UNUSED_PARAMETER") navigationManager: com.fifo.voicepipeline.location.FifoNavigationManager? = null
) : ConversationContextProvider {

    override fun buildContextWindow(): String =
        com.fifo.voicepipeline.data.AppGraph.requireInstance().conversationContext.buildContextWindow()
}

/**
 * Costura de cognición y diálogo (SpeechCognitionSeam).
 *
 * Desacopla la transcripción (Groq Whisper STT), el razonamiento conversacional (Groq LPU LLM)
 * y la reanudación de locución interrumpida (Barge-In) de la máquina de estados de VoiceSession.
 * 100% Groq: sin dependencias de proveedores heredados.
 */
interface SpeechCognitionAdapter {
    suspend fun transcribe(
        wavData: ByteArray,
        language: String = "es",
        allowShortResponses: Boolean = false
    ): String

    suspend fun generateDialogTurn(
        userQuery: String,
        skillRegistry: FifoSkillRegistry? = null,
        speaker: SpeakerIdentity? = null
    ): DialogTurn

    /**
     * Redacta la reanudación de una locución interrumpida (#46 unidad 4b).
     *
     * Entrega [DialogTurn], no una oración: cuando el modelo no responde, el llamador
     * reanuda con la frase interrumpida. Una implementación que devolviera `String`
     * tendría que inventar una frase para el caso de fallo, que es justo lo que la
     * regla 1 de #46 prohíbe.
     */
    suspend fun generateNaturalResumption(interruptedSentence: String): DialogTurn

    /**
     * Genera una respuesta breve que reconoce el error del turno anterior y
     * responde a la corrección del usuario. La ventana de ±1 turno ya fue
     * decidida por [ConversationRepairPolicy]; aquí solo se redacta.
     */
    suspend fun generateRepairTurn(
        correctionText: String,
        previousUserText: String,
        previousAssistantText: String,
        speaker: SpeakerIdentity? = null
    ): DialogTurn {
        val prompt = buildString {
            append("El usuario está corrigiendo un turno anterior de la conversación.\n")
            append("Usuario antes: ").append(previousUserText).append("\n")
            append("Fifo respondió: ").append(previousAssistantText).append("\n")
            append("Corrección actual del usuario: ").append(correctionText).append("\n")
            append("Reconoce el error con calidez y responde a la corrección en una sola frase natural, ")
            append("sin justificarte de más y sin inventar datos nuevos.")
        }
        return generateDialogTurn(prompt, null, speaker)
    }
}

/**
 * Adaptador de producción basado 100% en Groq LPU (Groq Whisper STT + Groq LLM).
 */
class GroqSpeechCognitionAdapter(
    private val delegate: SpeechCognitionAdapter
) : SpeechCognitionAdapter {

    override suspend fun transcribe(
        wavData: ByteArray,
        language: String,
        allowShortResponses: Boolean
    ): String {
        return delegate.transcribe(wavData, language, allowShortResponses)
    }

    override suspend fun generateDialogTurn(
        userQuery: String,
        skillRegistry: FifoSkillRegistry?,
        speaker: SpeakerIdentity?
    ): DialogTurn {
        return delegate.generateDialogTurn(userQuery, skillRegistry, speaker)
    }

    override suspend fun generateNaturalResumption(interruptedSentence: String): DialogTurn {
        return delegate.generateNaturalResumption(interruptedSentence)
    }

    override suspend fun generateRepairTurn(
        correctionText: String,
        previousUserText: String,
        previousAssistantText: String,
        speaker: SpeakerIdentity?
    ): DialogTurn {
        return delegate.generateRepairTurn(correctionText, previousUserText, previousAssistantText, speaker)
    }
}

/**
 * Adaptador en memoria para pruebas unitarias deterministas y rápidas sin conexión de red.
 * Soporta simulación de ejecución de herramientas (Skills) para verificar que Fifo interactúa
 * con hardware, llamadas y navegación en la JVM sin dispositivos físicos.
 */
class InMemorySpeechCognitionAdapter : SpeechCognitionAdapter {
    var transcriptionToReturn: String = "Fifo ¿cómo estás?"
    var responseToReturn: String = "Hola, estoy muy bien, gracias por preguntar."
    var resumptionToReturn: String = "Como te estaba diciendo, podemos continuar."
    var resumptionFailureToReturn: DialogTurn.Unavailable? = null
    var repairResponseToReturn: String = "Tienes razón, me equivoqué. Gracias por corregirme."
    var failureToReturn: DialogTurn.Unavailable? = null

    // Simulación de invocación de herramientas (Skills) en tests
    var simulatedToolToInvoke: String? = null
    var simulatedToolArguments: Map<String, Any?> = emptyMap()
    var simulatedToolSpokenFeedback: String? = null
    var lastExecutedSkillResult: SkillResult? = null

    val transcribedAudios = mutableListOf<ByteArray>()
    val receivedQueries = mutableListOf<String>()
    val receivedSpeakers = mutableListOf<SpeakerIdentity?>()
    val resumptionRequests = mutableListOf<String>()
    val repairRequests = mutableListOf<Triple<String, String, String>>()

    override suspend fun transcribe(
        wavData: ByteArray,
        language: String,
        allowShortResponses: Boolean
    ): String {
        transcribedAudios.add(wavData)
        return transcriptionToReturn
    }

    override suspend fun generateDialogTurn(
        userQuery: String,
        skillRegistry: FifoSkillRegistry?,
        speaker: SpeakerIdentity?
    ): DialogTurn {
        receivedQueries.add(userQuery)
        receivedSpeakers.add(speaker)

        failureToReturn?.let { return it }

        // Si se configuró una herramienta a simular, la ejecutamos en el registry
        val toolName = simulatedToolToInvoke
        if (toolName != null && skillRegistry != null) {
            val result = skillRegistry.executeSkill(toolName, simulatedToolArguments)
            lastExecutedSkillResult = result
            if (result.spokenFeedback.isNotBlank()) {
                return DialogTurn.Spoken(result.spokenFeedback)
            }
        }

        if (simulatedToolSpokenFeedback != null) {
            return DialogTurn.Spoken(simulatedToolSpokenFeedback!!)
        }

        return DialogTurn.Spoken(responseToReturn)
    }

    override suspend fun generateNaturalResumption(interruptedSentence: String): DialogTurn {
        resumptionRequests.add(interruptedSentence)
        return resumptionFailureToReturn ?: DialogTurn.Spoken(resumptionToReturn)
    }

    override suspend fun generateRepairTurn(
        correctionText: String,
        previousUserText: String,
        previousAssistantText: String,
        speaker: SpeakerIdentity?
    ): DialogTurn {
        repairRequests.add(Triple(correctionText, previousUserText, previousAssistantText))
        return DialogTurn.Spoken(repairResponseToReturn)
    }
}
