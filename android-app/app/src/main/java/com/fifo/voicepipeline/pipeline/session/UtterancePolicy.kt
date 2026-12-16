package com.fifo.voicepipeline.pipeline.session

import java.text.Normalizer

/**
 * Acción de control de llamada reconocida de forma determinista (sin pasar por el LLM).
 *
 * El control de llamada SIEMPRE exige la palabra de activación: "Fifo contesta",
 * "Fifo cuelga". Un "contesta" aislado no es válido.
 */
enum class CallAction {
    ANSWER,
    HANGUP,
    CALLER_STATUS
}

/**
 * Resultado de combinar la evidencia acústica con la transcripción (ADR-0043).
 *
 * La cascada tiene dos etapas: un detector acústico propone un candidato y el
 * léxico confirma o rescata el turno. Ninguna de las dos por separado abre una
 * acción de llamada.
 */
enum class WakeResolution {

    /** Ni la acústica ni la transcripción sugieren invocación: audio ambiental. */
    IGNORE,

    /** La transcripción contiene la invocación: turno normal con consulta completa. */
    CONFIRMED,

    /**
     * La acústica detectó "Fifo" pero el STT no la escribió (el fallo típico
     * con ruido). La transcripción se usa como consulta.
     */
    ACOUSTIC_ONLY,

    /**
     * La acústica detectó algo parecido a "Fifo" y no hay texto utilizable.
     * Se despierta sin hablar; pedir que repita es cosa del LLM.
     */
    RETRY
}

/**
 * Única política léxica de Fifo (ADR-0042): invocación, extracción de la
 * consulta, saludo, silencio, sueño, eco, pregunta, si una transcripción
 * alcanza para abrir turno y control de llamada.
 *
 * Es pura: no conoce Android, el estado del pipeline, el TTS ni el repositorio.
 * El estado conversacional entra como parámetro (frase hablada, follow-up
 * abierto), de modo que el camino `SESSION` y el legacy comparten exactamente
 * las mismas reglas y se pueden probar en JVM sin emulador.
 *
 * Esta política solo **clasifica**: no redacta respuestas. La locución la
 * decide el pipeline con el LLM (regla de respuestas dinámicas).
 */
object UtterancePolicy {

    /**
     * Normaliza texto para comparaciones robustas: minúsculas, sin
     * diacríticos, sin puntuación y con espacios colapsados.
     */
    fun normalize(text: String): String =
        Normalizer.normalize(text.lowercase().trim(), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /**
     * Detecta la invocación "Fifo" de forma puramente léxica.
     *
     * Importante: NO devuelve true solo porque haya un follow-up abierto. Quien
     * llama combina esta señal con su ventana de seguimiento para decidir si
     * acepta una respuesta directa. Separarlas permite que "contesta" aislado
     * siga siendo inválido durante un follow-up.
     *
     * Se excluyen aliases riesgosos que producen falsos positivos en
     * conversación normal ("tito", "dijo", "kiko", "vivo", "pico", "hijo",
     * "tipo"): despertar a Fifo por una palabra ajena es peor que pedirle al
     * usuario que repita la invocación.
     */
    fun isWakeWord(text: String): Boolean {
        if (text.isBlank()) return false
        val cleaned = normalize(text)
        if (cleaned.isBlank()) return false
        val noSpaces = cleaned.replace(" ", "")

        // 1. Coincidencia directa o comprimida ("fi fo", "fiiifo", "fifo", "pifo", "fijo").
        if (noSpaces.contains("fifo") || Regex("f+i+f+o+").containsMatchIn(noSpaces) ||
            noSpaces.contains("pifo") || Regex("p+i+f+o+").containsMatchIn(noSpaces) ||
            noSpaces.contains("fijo") || Regex("f+i+j+o+").containsMatchIn(noSpaces)
        ) {
            return true
        }

        // 2. Variantes fonéticas frecuentes de Whisper con ruido o voz suave.
        val wakeWords = setOf(
            "fifo", "fifi", "feefo", "fefo", "fito", "fido", "fifa", "fibo", "fipo",
            "pifo", "phifo", "fijo", "filo", "figo", "fife", "fifu", "cifo"
        )
        val tokens = cleaned.split(" ").filter { it.isNotBlank() }
        if (tokens.any { it in wakeWords }) return true

        // 3. Expresiones de dos palabras tipo "fi fo".
        return cleaned.contains("fi fo") || cleaned.contains("fe fo")
    }

    /**
     * Resuelve la invocación combinando la evidencia acústica con el texto
     * transcrito (ADR-0043).
     *
     * El léxico manda cuando está: si el STT escribió "Fifo", el turno es
     * normal y la consulta se extrae como siempre. La acústica solo **rescata**
     * el caso en que el ruido se comió la palabra y el STT transcribió únicamente
     * la consulta ("qué hora es"), que hoy se descartaría como audio ambiental.
     *
     * [hasAcousticCandidate] debe venir de una detección reciente (la ventana la
     * decide la sesión y cubre una pregunta larga, no solo la palabra). Sin
     * candidato acústico el comportamiento es exactamente el anterior a ADR-0043.
     *
     * Esta función clasifica, no autoriza: en particular, nunca convierte un
     * comando de llamada en válido. `classifyCallAction` sigue exigiendo "Fifo"
     * en la transcripción.
     */
    fun resolveWake(transcript: String, hasAcousticCandidate: Boolean): WakeResolution {
        if (isWakeWord(transcript)) return WakeResolution.CONFIRMED
        if (!hasAcousticCandidate) return WakeResolution.IGNORE
        return if (isUsableTranscript(transcript)) WakeResolution.ACOUSTIC_ONLY else WakeResolution.RETRY
    }

    /**
     * Decide si una transcripción merece abrir un turno.
     *
     * Es **estructural, no léxica**: no hay diccionario ni lista de comandos que
     * pueda rechazar una frase real por usar palabras que Fifo no conoce. Basta
     * con que aparezca una palabra pronunciable —o un número, porque "5" es una
     * respuesta válida— para que el turno siga y el modelo juzgue el sentido.
     *
     * Reemplaza el filtro de «coherencia en español» que vivía en `audio/` y que
     * decidía con un glosario de 424 palabras, 49 comandos y un umbral de 0,45
     * (ADR-0042, #46 unidad 4c). Medido sobre un corpus de 53 muestras: descartaba
     * «ponme boleros» y retenía «Shutterstock».
     */
    fun isUsableTranscript(text: String): Boolean =
        normalize(text).split(" ").any { isPronounceableToken(it) }

    /**
     * Una palabra del español se pronuncia con vocales: sin ninguna, o con cuatro
     * consonantes seguidas, el STT transcribió ruido ("Kyrkyn", "lkj hgf", "mm").
     */
    private fun isPronounceableToken(token: String): Boolean {
        if (token.none { it.isLetter() }) return token.any { it.isDigit() }
        if (token.length < 2) return false
        if (!token.any { it in SPANISH_VOWELS }) return false
        return !CONSONANT_RUN.containsMatchIn(token)
    }

    /** Vocales tras [normalize]: los diacríticos ya se quitaron. */
    private const val SPANISH_VOWELS = "aeiou"

    /** Cuatro consonantes seguidas no existen en español. */
    private val CONSONANT_RUN = Regex("[bcdfghjklmnpqrstvwxyz]{4,}")

    /**
     * Extrae la consulta eliminando la invocación y los saludos iniciales.
     * Funciona con "Fifo" en cualquier posición, no solo al inicio.
     */
    fun extractQuery(text: String): String {
        val wakeAlias = "(?:fifo|fifi|pifo|feefo|fefo|fito|fido|fifa|fibo|fipo|phifo|fi\\s+fo|fijo|filo|figo|cifo|fifu|fife)"
        val greeting = "(?:hola|oye|hey|che|ok|bueno|dime|saludos)"

        var clean = text
        // "Hola Fifo ..." -> se elimina el saludo junto con la invocación.
        clean = clean.replace(Regex("(?i)\\b$greeting\\s+$wakeAlias\\b[\\s,;.!?-]*"), " ")
        // Cualquier otra aparición de la invocación, consumiendo solo la puntuación
        // inmediatamente adyacente (no signos de interrogación de la consulta real).
        clean = clean.replace(Regex("(?i)[,;.!?¿¡\\s-]*\\b$wakeAlias\\b[,;.!?\\s-]*"), " ")

        return clean.trim()
    }

    /**
     * Verdadero si, tras quitar la invocación, solo queda un saludo (o nada).
     * Permite que la sesión delegue el saludo al LLM sin respuestas canónicas
     * hardcodeadas.
     */
    fun isGreetingOnly(text: String): Boolean {
        val query = normalize(extractQuery(text))
        if (query.isBlank() || query.length < 2) return true
        return query in setOf(
            "hola", "buenas", "buenos dias", "buenas tardes", "buenas noches",
            "saludos", "hey", "oye", "que tal"
        )
    }

    /**
     * Detecta órdenes de silencio / callarse ("Fifo silencio", "Fifo cállate",
     * "Fifo para", "cállate", "silencio", etc.).
     *
     * Si [whileSpeaking] es true (Fifo está hablando o se capturó audio durante
     * su locución), acepta palabras cortas de detención sin exigir "Fifo" para
     * máxima receptividad.
     */
    fun isSilenceCommand(text: String, whileSpeaking: Boolean = false): Boolean {
        if (text.isBlank()) return false
        val normalized = normalize(text)
        if (normalized.isBlank()) return false

        val tokens = normalized.split(" ").filter { it.isNotBlank() }

        // Frases explícitas e inequívocas de detención / silencio.
        val explicitStopPhrases = listOf(
            "silencio", "callate", "basta", "detente", "stop",
            "shh", "shhh", "no hables", "deja de hablar", "para ya",
            "para de hablar", "corta ya", "cortala", "mute",
            "no te estoy hablando", "callate fifo", "silencio fifo",
            "fifo silencio", "fifo callate", "fifo para", "para fifo",
            "fifo basta", "basta fifo", "fifo detente", "detente fifo", "fifo stop",
            "fifo calma", "calma fifo"
        )

        val matchesExplicitPhrase = explicitStopPhrases.any { phrase ->
            normalized == phrase ||
                normalized.contains(Regex("\\b${Regex.escape(phrase)}\\b"))
        }

        if (matchesExplicitPhrase) {
            // Evitar falsos positivos cuando la palabra aparece dentro de una instrucción real:
            // "busca el botón de silencio", "quiero que me guíes para...", etc.
            val isTaskInstruction = normalized.contains("guiarme") ||
                normalized.contains("ubica") ||
                normalized.contains("donde") ||
                normalized.contains("como ") ||
                normalized.contains("quiero") ||
                normalized.contains("busca")
            if (!isTaskInstruction) return true
        }

        // "para" en español casi siempre es preposición. Solo es orden cuando la frase
        // completa es un comando corto e inequívoco.
        val exactStopCommands = setOf(
            "para", "parate", "para ya", "fifo para", "para fifo",
            "para un momento", "espera un momento", "espera", "alto", "un momento"
        )
        if (normalized in exactStopCommands) return true

        // Durante el habla (barge-in), palabras aisladas de detención en frases cortas.
        if (whileSpeaking) {
            val quickBargeInWords = listOf(
                "callate", "silencio", "basta", "stop", "shh", "shhh",
                "detente", "para", "parar", "espera", "corta"
            )
            if (tokens.size <= 4 && tokens.any { it in quickBargeInWords }) return true
        }

        return false
    }

    /**
     * Identifica órdenes explícitas de despedida o descanso.
     *
     * "apágate" es una orden de sueño, no de silencio: el usuario pide que Fifo
     * deje de escuchar, no que se calle un momento.
     */
    fun isSleepCommand(text: String): Boolean {
        if (text.isBlank()) return false
        val normalized = normalize(text)

        // "buenas noches" solo es comando de dormir si va acompañado de una despedida explícita.
        val isNightSleep = (normalized.contains("buenas noches") &&
            (normalized.contains("descansa") || normalized.contains("a dormir") ||
                normalized.contains("hasta manana") || normalized.contains("que descanses"))) ||
            normalized.contains("hasta manana") ||
            normalized.contains("a dormir") ||
            normalized.contains("a descansar") ||
            normalized.contains("me voy a dormir")

        val isDirectSleep = normalized.contains("duermete") ||
            normalized.contains("descansa") ||
            normalized.contains("adios") ||
            normalized.contains("hasta luego") ||
            normalized.contains("deja de escuchar") ||
            normalized.contains("ya no escuches") ||
            normalized.contains("apagate") ||
            normalized.contains("no necesito nada") ||
            normalized.contains("no quiero nada") ||
            normalized.contains("eso es todo") ||
            normalized.contains("eso seria todo") ||
            normalized.contains("chao fifo") ||
            normalized.contains("callate")

        return isNightSleep || isDirectSleep
    }

    /**
     * Determina si el texto transcrito es un eco acústico de la propia voz de Fifo.
     *
     * [spokenSentence] es la última locución; [awaitingAnswer] indica que Fifo
     * terminó de hablar y espera respuesta (follow-up o barge-in). En ese caso
     * nunca se descarta audio: respuestas como "Sí", "Boleros" o "A las ocho"
     * pueden coincidir con palabras de la pregunta.
     */
    fun isEcho(
        spokenSentence: String,
        text: String,
        isSpeakingNow: Boolean,
        awaitingAnswer: Boolean
    ): Boolean {
        if (spokenSentence.isBlank() || text.isBlank()) return false
        if (!isSpeakingNow && awaitingAnswer) return false

        val normSpoken = normalize(spokenSentence)
        val normText = normalize(text)
        if (normSpoken.isBlank() || normText.isBlank()) return false

        if (isSpeakingNow) {
            if (normSpoken.contains(normText) || normText.contains(normSpoken)) return true
            val wordsText = normText.split(" ").filter { it.length >= 3 }
            if (wordsText.isNotEmpty()) {
                val matching = wordsText.count { normSpoken.contains(it) }
                if (matching.toFloat() / wordsText.size >= 0.5f) return true
            }
        } else {
            // Fuera de locución activa: solo descartar repeticiones prácticamente completas.
            if (normText.length >= 20 && (normSpoken == normText || normSpoken.contains(normText))) {
                return true
            }
        }
        return false
    }

    /**
     * Determina si la frase emitida por Fifo formula una pregunta directa al
     * usuario (signos de interrogación, invitaciones finales o inicio de la
     * última oración).
     */
    fun isAskingQuestion(text: String): Boolean {
        if (text.isBlank()) return false
        val trimmed = text.trim()
        if (trimmed.contains("?") || trimmed.contains("¿")) return true

        val lower = normalize(trimmed)
        val endPrompts = listOf(
            "cuentame", "cuenteme", "dime", "digame",
            "que opinas", "que piensa", "que piensas", "que le parece", "te parece",
            "cual prefieres", "cual prefiere", "como te sientes", "como se siente"
        )
        if (endPrompts.any { lower.endsWith(it) }) return true

        val lastSentence = lower.split(Regex("[.!?]"))
            .filter { it.isNotBlank() }
            .lastOrNull()
            ?.trim()
            ?: lower
        val startPrompts = listOf("dime ", "digame ", "cuentame ", "cuenteme ")
        return startPrompts.any { lastSentence.startsWith(it) }
    }

    /**
     * Marca ortográfica de pregunta: el texto trae `?` o `¿`.
     *
     * No es lo mismo que [isAskingQuestion], que decide si **Fifo** formuló una
     * pregunta al usuario y por eso mira invitaciones ("dime", "cuéntame"). Esta
     * función solo lee puntuación: sirve para separar una orden ("enciende la luz")
     * de una pregunta que menciona el mismo objeto ("¿apagaste la luz cuando te
     * fuiste?"). No clasifica comportamiento ni redacta nada; es el único sitio
     * donde se consulta ese marcador (ADR-0042).
     */
    fun isWrittenAsQuestion(text: String): Boolean =
        text.contains('?') || text.contains('¿')

    /**
     * Escudo del anuncio de timbrado: una orden de llamada es corta y no es la
     * propia frase que Fifo locuta («Diga 'Fifo contesta' o 'Fifo cuelga'»).
     *
     * Vive acá y no en la sesión porque los dos caminos la necesitan: la sesión
     * y el router la heredan por [classifyCallAction], sin copiar la regla. Sin
     * este escudo, un eco del anuncio —o una frase larga que menciona
     * «contesta»— contesta una llamada que nadie pidió.
     */
    fun isExplicitCallCommand(text: String): Boolean {
        val query = extractQuery(text).lowercase().trim()
        if (query.isBlank() || query.length > MAX_CALL_COMMAND_CHARS) return false
        if (ANNOUNCEMENT_MARKERS.any { query.contains(it) }) return false
        // El anuncio completo («Fifo contesta o Fifo cuelga») no es una orden.
        if (query.contains(" o ")) return false
        return query.split(Regex("\\s+")).count { it.isNotBlank() } <= MAX_CALL_COMMAND_WORDS
    }

    /**
     * Clasifica un comando determinista de control de llamada.
     *
     * Regla estricta (AGENTS.md): la invocación "Fifo" es obligatoria en todos
     * los casos. "contesta" o "cuelga" aislados NO son comandos válidos, y el
     * anuncio de timbrado tampoco ([isExplicitCallCommand]).
     */
    fun classifyCallAction(text: String, isRinging: Boolean): CallAction? {
        if (!isWakeWord(text) || !isExplicitCallCommand(text)) return null
        val normalized = normalize(text)

        val statusWords = listOf("quien llama", "quien es", "quien esta llamando")
        if (statusWords.any { normalized.contains(it) }) return CallAction.CALLER_STATUS

        val hangupWords = listOf(
            "cuelga", "colgar", "rechaza", "rechazar", "corta", "cortar",
            "termina", "terminar", "finaliza", "finalizar", "deten", "detener",
            "cancela", "cancelar", "no contestes", "no contestar"
        )

        if (isRinging) {
            val answerWords = listOf(
                "contesta", "contestar", "contestame", "atiende", "atender", "atiendeme",
                "acepta", "aceptar", "responder", "responde", "toma la llamada", "tomar la llamada"
            )
            if (answerWords.any { normalized.contains(it) }) return CallAction.ANSWER
        }

        if (hangupWords.any { normalized.contains(it) }) return CallAction.HANGUP
        return null
    }

    /** Una orden de llamada es corta; una frase que la menciona no lo es. */
    private const val MAX_CALL_COMMAND_CHARS = 40
    private const val MAX_CALL_COMMAND_WORDS = 4

    /** Verbos del propio anuncio: «Diga 'Fifo contesta'…». */
    private val ANNOUNCEMENT_MARKERS = listOf("diga", "decir", "dice")
}
