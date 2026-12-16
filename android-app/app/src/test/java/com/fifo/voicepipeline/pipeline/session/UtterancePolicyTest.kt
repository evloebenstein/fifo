package com.fifo.voicepipeline.pipeline.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tabla de verdad de la política léxica compartida (ADR-0042).
 *
 * Es el contrato que usan el camino `SESSION` (`TurnOrchestrator`) y el legacy
 * (`VoicePipelineManager`): invocación, consulta, saludo, silencio, sueño,
 * eco, pregunta y control de llamada. Sin Android: se ejecuta en JVM.
 */
class UtterancePolicyTest {

    // ── Invocación ────────────────────────────────────────────────────────

    @Test
    fun `detecta Fifo y sus variantes foneticas`() {
        val positives = listOf(
            "Fifo",
            "fifo",
            "hola fifo",
            "fi fo",
            "Oye, ¿Fifo?",
            "fifooo",
            "fiiifo",
            "pifo",
            "feefo",
            "fefo",
            "cifo",
            "fifi"
        )
        positives.forEach { assertTrue("'$it' debería ser invocación", UtterancePolicy.isWakeWord(it)) }
    }

    @Test
    fun `no despierta con palabras parecidas de conversacion normal`() {
        val negatives = listOf(
            "tito",
            "kiko",
            "vivo",
            "pico",
            "hijo",
            "tipo",
            "dijo",
            "qué hora es",
            "¿cómo estás hoy?",
            "",
            "   "
        )
        negatives.forEach {
            assertFalse("'$it' NO debería despertar a Fifo", UtterancePolicy.isWakeWord(it))
        }
    }

    // ── Consulta y saludo ─────────────────────────────────────────────────

    @Test
    fun `extrae la consulta quitando la invocacion en cualquier posicion`() {
        assertEquals("qué hora es", UtterancePolicy.extractQuery("Fifo qué hora es"))
        assertEquals("llama a Carmen", UtterancePolicy.extractQuery("Hola Fifo llama a Carmen"))
        assertEquals("dime la hora", UtterancePolicy.extractQuery("dime la hora, Fifo"))
        assertEquals("¿me escuchas?", UtterancePolicy.extractQuery("Fifo, ¿me escuchas?"))
        assertEquals("", UtterancePolicy.extractQuery("Fifo"))
        assertEquals("", UtterancePolicy.extractQuery("Hola Fifo"))
    }

    @Test
    fun `distingue un saludo puro de una consulta`() {
        assertTrue(UtterancePolicy.isGreetingOnly("Fifo"))
        assertTrue(UtterancePolicy.isGreetingOnly("Hola Fifo"))
        assertTrue(UtterancePolicy.isGreetingOnly("Fifo buenas noches"))
        assertFalse(UtterancePolicy.isGreetingOnly("Fifo qué hora es"))
        assertFalse(UtterancePolicy.isGreetingOnly("Fifo, ¿cómo estás?"))
    }

    // ── Silencio ──────────────────────────────────────────────────────────

    @Test
    fun `reconoce ordenes explicitas de silencio`() {
        val orders = listOf(
            "silencio",
            "Fifo cállate",
            "Fifo cállate por favor",
            "cállate",
            "basta Fifo",
            "detente",
            "no hables",
            "no te estoy hablando",
            "Fifo, no te estoy hablando. Silencio.",
            "corta ya",
            "un momento",
            "para un momento",
            "espera",
            "alto"
        )
        orders.forEach {
            assertTrue("'$it' debe ser orden de silencio", UtterancePolicy.isSilenceCommand(it))
        }
    }

    @Test
    fun `no confunde la preposicion para con una orden de parar`() {
        val negatives = listOf(
            "para ir al centro",
            "quiero que me guíes para llegar",
            "busca el botón de silencio",
            "¿cómo estás hoy Fifo?",
            "para qué sirve"
        )
        negatives.forEach {
            assertFalse("'$it' NO debe detener a Fifo", UtterancePolicy.isSilenceCommand(it))
        }
    }

    @Test
    fun `acepta palabras cortas de detencion solo mientras Fifo habla`() {
        assertFalse(UtterancePolicy.isSilenceCommand("puedes parar"))
        assertTrue(UtterancePolicy.isSilenceCommand("puedes parar", whileSpeaking = true))
    }

    // ── Sueño ─────────────────────────────────────────────────────────────

    @Test
    fun `reconoce despedidas y ordenes de descanso`() {
        val orders = listOf(
            "hasta mañana",
            "a descansar",
            "deja de escuchar",
            "eso es todo",
            "buenas noches, descansa",
            "chao fifo",
            "Fifo apágate"
        )
        orders.forEach {
            assertTrue("'$it' debe ser orden de sueño", UtterancePolicy.isSleepCommand(it))
        }
        assertFalse(UtterancePolicy.isSleepCommand("buenas noches"))
        assertFalse(UtterancePolicy.isSleepCommand("fifo qué hora es"))
    }

    @Test
    fun `apagate es dormir y no un silencio momentaneo`() {
        assertFalse(UtterancePolicy.isSilenceCommand("Fifo apágate"))
        assertTrue(UtterancePolicy.isSleepCommand("Fifo apágate"))
    }

    // ── Eco ───────────────────────────────────────────────────────────────

    @Test
    fun `detecta el eco de la propia voz mientras habla`() {
        val spoken = "¿Quiere que le ponga música?"

        assertTrue(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = "quiere que le ponga música",
                isSpeakingNow = true,
                awaitingAnswer = false
            )
        )
        assertTrue(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = "música",
                isSpeakingNow = true,
                awaitingAnswer = false
            )
        )
    }

    @Test
    fun `fuera de locucion solo descarta repeticiones completas`() {
        val spoken = "El tiempo hoy es soleado con 22 grados"

        assertTrue(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = spoken,
                isSpeakingNow = false,
                awaitingAnswer = false
            )
        )
        assertFalse(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = "grados",
                isSpeakingNow = false,
                awaitingAnswer = false
            )
        )
    }

    @Test
    fun `nunca descarta una respuesta cuando Fifo espera contestacion`() {
        val spoken = "¿Prefiere agua o jugo?"

        assertFalse(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = "agua",
                isSpeakingNow = false,
                awaitingAnswer = true
            )
        )
        assertFalse(
            UtterancePolicy.isEcho(
                spokenSentence = spoken,
                text = spoken,
                isSpeakingNow = false,
                awaitingAnswer = true
            )
        )
    }

    // ── Preguntas ─────────────────────────────────────────────────────────

    @Test
    fun `detecta preguntas sin signo de interrogacion`() {
        assertTrue(UtterancePolicy.isAskingQuestion("¿Te gustaría salir?"))
        assertTrue(UtterancePolicy.isAskingQuestion("Cuéntame"))
        assertTrue(UtterancePolicy.isAskingQuestion("Dime qué te gustaría desayunar"))
        assertFalse(UtterancePolicy.isAskingQuestion("El tiempo hoy es soleado con 22 grados."))
        assertFalse(UtterancePolicy.isAskingQuestion(""))
    }

    // ── Control de llamada ────────────────────────────────────────────────

    @Test
    fun `contestar y colgar exigen la invocacion completa`() {
        assertEquals(CallAction.ANSWER, UtterancePolicy.classifyCallAction("Fifo contesta", isRinging = true))
        assertEquals(CallAction.HANGUP, UtterancePolicy.classifyCallAction("Fifo cuelga", isRinging = false))
        assertEquals(
            CallAction.HANGUP,
            UtterancePolicy.classifyCallAction("Fifo cuelga la llamada", isRinging = false)
        )

        assertNull(UtterancePolicy.classifyCallAction("contesta", isRinging = true))
        assertNull(UtterancePolicy.classifyCallAction("cuelga", isRinging = false))
        assertNull(UtterancePolicy.classifyCallAction("cuelga la llamada", isRinging = false))
    }

    @Test
    fun `clasifica respuesta, colgado y estado del llamante`() {
        assertEquals(CallAction.ANSWER, UtterancePolicy.classifyCallAction("Fifo responde", isRinging = true))
        assertEquals(
            CallAction.CALLER_STATUS,
            UtterancePolicy.classifyCallAction("Fifo, ¿quién llama?", isRinging = true)
        )
        assertNull(UtterancePolicy.classifyCallAction("Fifo responde", isRinging = false))
    }

    /**
     * El escudo del anuncio vive en la política y lo aplica [UtterancePolicy.classifyCallAction]:
     * los dos caminos (`SESSION` y el router del legacy) heredan la misma regla sin
     * copiarla. Sin esto, el eco de «Diga 'Fifo contesta' o 'Fifo cuelga'» contesta solo.
     */
    @Test
    fun `el anuncio de timbrado y la frase larga no son ordenes de llamada`() {
        val announcement = "Diga 'Fifo contesta' o 'Fifo cuelga'"
        assertFalse(UtterancePolicy.isExplicitCallCommand(announcement))
        assertNull(UtterancePolicy.classifyCallAction(announcement, isRinging = true))
        assertNull(UtterancePolicy.classifyCallAction(announcement, isRinging = false))

        val longMention = "Fifo contesta la llamada cuando deje de sonar la television"
        assertFalse(UtterancePolicy.isExplicitCallCommand(longMention))
        assertNull(UtterancePolicy.classifyCallAction(longMention, isRinging = true))

        assertTrue(UtterancePolicy.isExplicitCallCommand("Fifo contesta"))
        assertEquals(CallAction.ANSWER, UtterancePolicy.classifyCallAction("Fifo contesta", isRinging = true))
    }

    // ── Cascada acústica + léxica (ADR-0043) ──────────────────────────────

    @Test
    fun `sin evidencia acustica el comportamiento es el lexico de siempre`() {
        assertEquals(WakeResolution.CONFIRMED, UtterancePolicy.resolveWake("Fifo, ¿qué hora es?", false))
        assertEquals(WakeResolution.IGNORE, UtterancePolicy.resolveWake("pásame la sal", false))
        assertEquals(WakeResolution.IGNORE, UtterancePolicy.resolveWake("", false))
    }

    @Test
    fun `la acustica rescata la consulta cuando el ruido se comio la invocacion`() {
        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("qué hora es", true))
        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("A las cinco", true))
        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("sí", true))
    }

    @Test
    fun `la acustica sin texto utilizable despierta sin inventar una consulta`() {
        assertEquals(WakeResolution.RETRY, UtterancePolicy.resolveWake("", true))
        assertEquals(WakeResolution.RETRY, UtterancePolicy.resolveWake("   ", true))
        assertEquals(WakeResolution.RETRY, UtterancePolicy.resolveWake("...", true))
        assertEquals(WakeResolution.RETRY, UtterancePolicy.resolveWake("a", true))
    }

    @Test
    fun `el lexico confirmado gana sobre la acustica y no se degrada`() {
        assertEquals(WakeResolution.CONFIRMED, UtterancePolicy.resolveWake("Fifo cállate", true))
        assertEquals(WakeResolution.CONFIRMED, UtterancePolicy.resolveWake("fifo", true))
    }

    @Test
    fun `la acustica sola nunca autoriza una accion de llamada`() {
        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("contesta", true))
        assertNull(UtterancePolicy.classifyCallAction("contesta", isRinging = true))

        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("cuelga", true))
        assertNull(UtterancePolicy.classifyCallAction("cuelga", isRinging = false))
    }

    @Test
    fun `el marcador de pregunta solo lee puntuacion y no sustituye a la otra clasificacion`() {
        assertTrue(UtterancePolicy.isWrittenAsQuestion("¿apagaste la luz cuando saliste?"))
        assertTrue(UtterancePolicy.isWrittenAsQuestion("qué hora es?"))
        assertFalse(UtterancePolicy.isWrittenAsQuestion("enciende la linterna"))

        // `isAskingQuestion` decide si Fifo preguntó al usuario, por eso toma «dime la hora»
        // como pregunta. El router necesita lo contrario: que una orden siga siendo orden
        // aunque empiece con una invitación. Son dos preguntas distintas sobre el mismo texto.
        assertTrue(UtterancePolicy.isAskingQuestion("dime la hora"))
        assertFalse(UtterancePolicy.isWrittenAsQuestion("dime la hora"))
    }

    // ── Transcripción que alcanza para un turno (#46 unidad 4c) ───────────

    @Test
    fun `la regla de usabilidad no depende del vocabulario conocido`() {
        // Medidas contra el filtro que reemplazan: «ponme boleros» se descartaba con
        // score 0,40 contra un glosario de ~300 palabras. Ninguna regla estructural
        // puede rechazar una frase solo por usar palabras que Fifo no tiene.
        val habladas = listOf(
            "ponme boleros",
            "conéctame al Wi-Fi",
            "el kiosco de la esquina",
            "¿dónde dejé mis lentes?",
            "prende la linterna que está oscuro",
            "Boleros",
            "la izquierda",
            "5",
            "412",
        )
        for (text in habladas) {
            assertTrue(
                "`$text` dejó de ser un turno: la usabilidad tiene que ser estructural, " +
                    "no un diccionario (issue #46).",
                UtterancePolicy.isUsableTranscript(text),
            )
        }
    }

    @Test
    fun `una transcripcion sin palabra pronunciable no abre turno`() {
        val ruido = listOf("", "   ", "...", "…", "Kyrkyn", "qwr tzs", "lkj hgf", "zxcvbn mnbvc", "mm hmm")
        for (text in ruido) {
            assertFalse(
                "`$text` volvió a abrir un turno: una palabra sin vocal no se pronuncia en español.",
                UtterancePolicy.isUsableTranscript(text),
            )
        }
    }

    @Test
    fun `una palabra ilegible dentro de una frase real no tira el turno`() {
        // El filtro anterior descartaba la frase entera con un solo token roto
        // (`severeGibberishCount >= 1`); acá el ruido suelto no borra la petición.
        assertTrue(UtterancePolicy.isUsableTranscript("llámame desde el lkjhgf"))
        assertTrue(UtterancePolicy.isUsableTranscript("¿ya llegó el bus 412?"))
    }

    @Test
    fun `la cascada acustica usa la misma regla que el facade`() {
        // Un candidato acústico con transcripción ilegible despierta sin abrir turno con
        // basura. Es la misma decisión que la del gate del facade, no una segunda regla.
        assertEquals(WakeResolution.RETRY, UtterancePolicy.resolveWake("Kyrkyn", true))
        assertEquals(WakeResolution.ACOUSTIC_ONLY, UtterancePolicy.resolveWake("qué hora es", true))
    }
}
