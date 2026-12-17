package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.data.session.ContinuousListeningState
import com.fifo.voicepipeline.location.FifoNavigationManager
import com.fifo.voicepipeline.pipeline.session.CallAction
import com.fifo.voicepipeline.pipeline.session.UtterancePolicy

/**
 * Enrutador de Intenciones Rápidas Locales (Fast-Path Local Intent Router).
 *
 * Principio Arquitectónico Fundamental:
 * - Resuelve en microsegundos (<0.001 ms) ÚNICAMENTE comandos mecánicos y de hardware
 *   sin ambigüedad (colgar/atender llamadas, linterna, volumen, batería, hora, cancelar
 *   una ruta activa, modo continuo y confirmar un destino pendiente).
 * - **Entrega hechos, no frases.** Las tres ramas que no pasan por [executeSkill] —modo
 *   continuo, confirmar un destino pendiente y cancelar la ruta— no tienen herramienta que
 *   las redacte, así que devuelven el hecho en `data` con `spokenFeedback` vacío y lo
 *   registra en la ristra. La frase la compone el modelo con el hecho ya ejecutado
 *   delante (#46 4d): antes cada rama locutaba su propia oración escrita a mano.
 * - El descanso y el silencio **no son de este router.** Los pide quien invoca a
 *   `UtterancePolicy` y los cierra el dueño de la escucha; una rama aquí duplicaba ese
 *   dueño y hablaba «Fifo descansando.» antes de que el modelo redactara la despedida.
 * - **Una orden, no una mención.** Cada rama exige la *forma* de la orden: el verbo
 *   aparece como palabra completa («apagaste» no es «apaga»), la frase no está escrita
 *   como pregunta, o —en la hora y la fecha— es la forma canónica corta. Quien menciona
 *   la linterna dentro de una anécdota no está pidiendo luz. Antes esto se parchaba con
 *   una lista de 49 entradas (`isConversationalOrMemoryQuery`) que decidía por palabras
 *   sueltas —«dijo», «ayer», «ropa», «local», «horario»— lo que corresponde al contexto;
 *   esa lista ya no existe.
 * - NUNCA intercepta consultas informativas: recuerdos, personas, anécdotas, recomendaciones,
 *   recetas médicas, vestimentas, búsquedas de lugares en el pasado, ubicación actual ni
 *   orientación de navegación. Todas retornan `null` para que Groq LPU componga la respuesta
 *   con el contexto enriquecido (espacial, temporal, episódico y GraphRAG).
 * - Delegar no es perder reconocimiento: la acción ejecutada y la frase de la persona entran
 *   al `InteractionLedger` (#46 3a), y las mismas habilidades siguen expuestas como
 *   `tool call` en `GroqToolCatalog`. Una frase larga sobre la batería obtiene entonces una
 *   respuesta con contexto, no una lectura mecánica fuera de lugar.
 * - No depende de `Context`: el estado que necesita es el [FifoNavigationManager]
 *   y la proyección de escucha, inyectados, así que es puro-JVM y testeable sin
 *   Android. Sin proyección (pruebas JVM) los comandos de escucha solo devuelven
 *   el resultado y no tocan estado global (ADR-0050); sin [recordAction] no escriben
 *   la ristra de interacciones.
 * - La telefonía **no** se decide acá: [callAction] es la única autoridad léxica
 *   (`UtterancePolicy.classifyCallAction`, ADR-0042) aplicada sobre el estado real
 *   de la llamada. Este router tuvo listas propias que contestaban sin invocación;
 *   esa duplicación quedó borrada. El marcador de pregunta viene de
 *   `UtterancePolicy.isWrittenAsQuestion`.
 */
class VoiceIntentRouter(
    private val navigationManager: FifoNavigationManager,
    private val listening: ContinuousListeningState? = null,
    /**
     * Decide la acción de llamada sobre la transcripción. Se inyecta porque la
     * decisión exige saber si hay timbrado, y ese estado vive en el grafo, no aquí.
     * Sin clasificación (pruebas JVM, o un grafo sin llamada) no se toca telefonía.
     */
    private val callAction: (String) -> CallAction? = { null },
    /**
     * Anota en la ristra una acción que no pasó por `executeSkill`, porque no tiene
     * herramienta que la redacte. El dueño del registro es el `InteractionLedger` del
     * grafo, así que la costura llega inyectada (ADR-0051) y sin ella el router no
     * escribe estado global: la persona repite «sí, guíame» y el agente no ve que ya
     * lo hizo.
     */
    private val recordAction: (name: String, args: Map<String, Any?>) -> Unit = { _, _ -> }
) {

    /**
     * Intenta resolver una intención de voz en local si es un comando físico directo.
     * Retorna [SkillResult] si se resolvió localmente, o `null` si debe ser procesada por Groq LPU.
     */
    suspend fun routeFastIntent(
        transcript: String,
        executeSkill: suspend (name: String, args: Map<String, Any?>) -> SkillResult
    ): SkillResult? {
        val text = transcript.lowercase().trim()
        if (text.isBlank()) return null

        // El mismo normalizador de la autoridad léxica: minúsculas, sin acentos, sin
        // puntuación, espacios colapsados. Así «duérmete» y «duermete» son una sola forma
        // y «sí, guíame» llega igual que «si guame».
        val words = UtterancePolicy.normalize(text).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return null
        val isQuestion = UtterancePolicy.isWrittenAsQuestion(text)
        // «Fifo» es invocación y «por favor» es cortesía: ninguna es parte de lo pedido.
        val core = words.filter { it !in COURTESY_WORDS }

        // ── 1. GESTIÓN CRÍTICA DE LLAMADAS: se delega, no se reimplementa ──────────────────
        when (callAction(text)) {
            CallAction.ANSWER ->
                return executeSkill("manage_phone_call", mapOf("action" to "answer"))
            CallAction.HANGUP ->
                return executeSkill("manage_phone_call", mapOf("action" to "hangup"))
            CallAction.CALLER_STATUS ->
                return executeSkill("manage_phone_call", mapOf("action" to "status"))
            null -> Unit
        }

        // ── 2. MODO ESCUCHA CONTINUA ─────────────────────────────────────────────────────
        if (core.hasPhrase("sigue", "escuchando") || core.hasPhrase("quedate", "escuchando") ||
            core.hasPhrase("modo", "continuo") || core.hasPhrase("modo", "conversacion") ||
            core.hasPhrase("no", "te", "duermas") || core.hasPhrase("sigue", "atento")
        ) {
            listening?.request(true)
            recordAction("continuous_listening", emptyMap())
            return SkillResult(
                success = true,
                spokenFeedback = "",
                data = mapOf("continuous_listening" to "on")
            )
        }

        // ── 3. LOCALIZADOR FÍSICO DEL ROBOT FIFO (Beep sonoro) ───────────────────────────
        // Aquí la forma interrogativa SÍ es el comando («¿dónde estás, Fifo?»), por eso esta
        // rama no mira el marcador de pregunta sino que la petición vaya al propio dispositivo.
        // La invocación puede ir antes o después: «Fifo, ¿dónde estás?» vale igual que
        // «¿Dónde estás, Fifo?». La cota separa «dónde estás» de «dónde está la farmacia».
        val asksDevice = core.hasPhrase("donde", "estas") || core.hasPhrase("donde", "esta") ||
            core.has("suena")
        if (words.hasPhrase("te", "perdi") ||
            (words.has("fifo") && asksDevice && core.size <= MAX_LOCATOR_WORDS)
        ) {
            return executeSkill("find_fifo_device", emptyMap())
        }

        // ── 4. CONTROL DE HARDWARE DEL TELÉFONO ───────────────────────────────────────────
        // Linterna: verbo de encendido o apagado junto a la luz, o el sustantivo solo como
        // comando corto. «¿Apagaste la luz cuando te fuiste?» no es una orden de Fifo.
        val lightOn = core.has("prende", "prenda", "prendan", "enciende", "encienda", "enciendan", "activa", "active")
        val lightOff = core.has("apaga", "apague", "apaguen", "desactiva", "desactive")
        if (core.has("linterna", "luz", "luces") &&
            (lightOn || lightOff || core.size <= MAX_BARE_COMMAND_WORDS && !isQuestion)
        ) {
            return executeSkill(
                "control_device_hardware",
                mapOf("feature" to "flashlight", "state" to if (lightOff) "off" else "on")
            )
        }

        // Volumen: hace falta una orden de cambio. «El volumen de la tele está altísimo» es
        // conversación; «baja el volumen» y «más fuerte» son pedidos de volumen.
        val volumeTurn = core.has(
            "sube", "suba", "subele", "subir", "baja", "baje", "bajale", "bajar",
            "pon", "ponle", "ponme", "aumenta", "aumente", "disminuye", "disminuya", "ajusta", "eleva"
        )
        val volumeLouder = core.hasPhrase("mas", "fuerte") || core.hasPhrase("mas", "alto") ||
            core.hasPhrase("mas", "bajo") || core.hasPhrase("mas", "despacio")
        val volumeNoun = core.has("volumen")
        if ((volumeNoun && (volumeTurn || core.size <= MAX_BARE_COMMAND_WORDS && !isQuestion)) ||
            (volumeLouder && core.size <= MAX_COMPARATIVE_REQUEST_WORDS)
        ) {
            val state = when {
                core.has("maximo") || core.hasPhrase("todo", "el", "volumen") -> "max"
                core.has("minimo") || core.hasPhrase("sin", "volumen") -> "min"
                core.has("baja", "baje", "bajale", "bajar", "despacio", "menos", "bajo") -> "down"
                else -> "up"
            }
            return executeSkill("control_device_hardware", mapOf("feature" to "volume", "state" to state))
        }

        // Batería: se pregunta por la del teléfono, y eso es una frase corta.
        // «La batería del auto se agotó camino al club» habla de otra cosa.
        if (core.has("bateria", "carga") && core.size <= MAX_STATUS_QUERY_WORDS) {
            return executeSkill("control_device_hardware", mapOf("feature" to "battery"))
        }

        // Hora y Fecha Directa: la forma canónica corta («¿qué hora es?», «dime la fecha»).
        // Cualquier hora dentro de una frase más larga pregunta por un horario ajeno y lo
        // responde el modelo, que ya recibe HORA ACTUAL en la ventana de contexto.
        if (core.any { it in TIME_WORDS } && core.size <= MAX_TIME_REQUEST_WORDS &&
            (core.size <= MIN_TIME_REQUEST_WITHOUT_MARKER || core.any { it in TIME_REQUEST_MARKERS })
        ) {
            return executeSkill("control_device_hardware", mapOf("feature" to "time"))
        }

        // ── 5. CONFIRMACIÓN NATURAL DE DESTINO PENDIENTE ───────────────────────────────────
        val pending = navigationManager.pendingDestination
        if (pending != null) {
            // Afirmativo corto y exacto, en forma normalizada: «sí, guíame» y «Sí guíame» son
            // la misma cadena, y «dale Fifo» colapsa en «dale».
            val cleanAffirmative = core.joinToString(" ")
            val isYes = cleanAffirmative in AFFIRMATIONS ||
                cleanAffirmative.startsWith("si ") || cleanAffirmative.startsWith("dale ") ||
                cleanAffirmative.startsWith("guame") || cleanAffirmative.startsWith("vamos")

            if (isYes) {
                val active = navigationManager.confirmPendingDestination()
                if (active != null) {
                    val targetName = active.name
                    recordAction("start_navigation", mapOf("destination" to targetName))
                    return SkillResult(
                        success = true,
                        spokenFeedback = "",
                        data = mapOf(
                            "navigation_started" to targetName,
                            "keep_listening" to true
                        )
                    )
                }
            }
        }

        // ── 6. NAVEGACIÓN PEATONAL ACTIVA (Solo si ya está en curso) ──────────────────────
        if (navigationManager.isNavigating) {
            // Cancelar ruta
            if (core.hasPhrase("cancela", "la", "ruta") || core.hasPhrase("cancela", "el", "viaje") ||
                core.hasPhrase("deja", "de", "guiarme") || core.hasPhrase("ya", "no", "voy") ||
                core.hasPhrase("deten", "la", "guia") || core.hasPhrase("detenga", "la", "guia")
            ) {
                val destName = navigationManager.activeRoute?.name ?: "el destino"
                navigationManager.stopNavigation()
                recordAction("stop_navigation", mapOf("destination" to destName))
                return SkillResult(
                    success = true,
                    spokenFeedback = "",
                    data = mapOf("navigation_cancelled" to destName)
                )
            }

            // Las preguntas de orientación ("¿dónde voy?", "¿cuánto falta?",
            // "me desvié", "¿y ahora?") NO se responden con plantillas locales.
            // El sistema inyecta el bloque de CONCIENCIA ESPACIAL y el MODO
            // NAVEGACIÓN ACTIVA al LLM, que compone la respuesta con la orientación,
            // la distancia y la ruta reales. Aquí solo quedan las acciones mecánicas
            // que no admiten redacción (cancelar la ruta).
        }

        // ── 7. El resto es informativo: lo redacta el LLM ─────────────────────────────────
        // "¿Dónde estoy?", "¿en qué calle estoy?", "¿dónde voy?", "¿cuánto falta?",
        // memoria episódica, qué dijo una persona, recomendaciones, recetas,
        // vestimentas, noticias o cualquier duda requieren el contexto enriquecido
        // (espacial, temporal, episódico) que se inyecta al prompt. No se responden
        // con frases enlatadas: Groq LPU compone la respuesta (regla 1, ADR-0039).
        return null
    }

    /** Palabra completa: «apagaste» no es «apaga», «cargar» no es «carga». */
    private fun List<String>.has(vararg forms: String): Boolean = forms.any { it in this }

    /** Tokens contiguos: «te perdí» vale dentro de «ayer te perdí de vista». */
    private fun List<String>.hasPhrase(vararg phrase: String): Boolean {
        if (phrase.isEmpty() || size < phrase.size) return false
        val target = phrase.toList()
        return windowed(phrase.size).any { it == target }
    }

    companion object {
        /** Invocación y cortesía: acompañan la orden, no son la orden. */
        private val COURTESY_WORDS = setOf("fifo", "por", "favor")

        /** Un sustantivo de hardware solo es comando si la frase no se estira. */
        private const val MAX_BARE_COMMAND_WORDS = 3

        /** Buscar al dispositivo es corto; buscar un lugar en el mapa no lo es. */
        private const val MAX_LOCATOR_WORDS = 3

        /** «Más fuerte» pide volumen mientras no sea parte de una comparación ajena. */
        private const val MAX_COMPARATIVE_REQUEST_WORDS = 4

        /** Pedir el estado de la batería es corto; narrar otra batería es largo. */
        private const val MAX_STATUS_QUERY_WORDS = 5

        private val TIME_WORDS = setOf("hora", "horas", "fecha", "dia")
        private val TIME_REQUEST_MARKERS = setOf(
            "que", "cual", "dime", "digame", "dice", "dices", "sabes", "tienes", "necesito"
        )
        private const val MAX_TIME_REQUEST_WORDS = 4

        /** «la hora», «fecha»: dos tokens ya son la petición, sin marcador. */
        private const val MIN_TIME_REQUEST_WITHOUT_MARKER = 2

        /**
         * Afirmativos que confirman un destino ya propuesto, en forma normalizada:
         * [UtterancePolicy.normalize] deja «Sí, guíame» en «si guame» y «dale Fifo» en «dale».
         */
        private val AFFIRMATIONS = setOf(
            "si", "bueno", "dale", "vamos", "guame", "claro", "por favor", "porfa",
            "adelante", "ok", "okay", "obvio", "hazlo", "inicia", "comienza",
            "sipo", "sip", "claro que si"
        )
    }
}
