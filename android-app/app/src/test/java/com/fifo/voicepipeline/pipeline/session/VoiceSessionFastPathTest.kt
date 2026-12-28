package com.fifo.voicepipeline.pipeline.session

import com.fifo.voicepipeline.audio.VadProcessor
import com.fifo.voicepipeline.data.memory.InMemoryConversationJournal
import com.fifo.voicepipeline.data.memory.InMemorySessionMemoryConsolidator
import com.fifo.voicepipeline.data.model.DialogTurn
import com.fifo.voicepipeline.data.session.InteractionLedger
import com.fifo.voicepipeline.data.session.InteractionOrigin
import com.fifo.voicepipeline.skills.SkillResult
import com.fifo.voicepipeline.skills.SkillSchemasFromSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * El camino mecánico también corre en `SESSION` (#46 unidad 3e).
 *
 * Hasta aquí el router solo se llamaba desde el facade legacy, así que con
 * `VOICE_SESSION_ENABLED` encendido en release la linterna, la hora y el localizador
 * pagaban una ida a la red. Estas pruebas fijan el contrato de la costura: quién habla,
 * qué texto recibe, qué queda escrito y qué no se intercepta.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionFastPathTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var journal: InMemoryConversationJournal
    private lateinit var consolidator: InMemorySessionMemoryConsolidator
    private lateinit var memory: MemoryCoordinator
    private lateinit var cognition: InMemorySpeechCognitionAdapter
    private lateinit var outbound: RecordingOutbound
    private lateinit var orchestrator: TurnOrchestrator
    private var now = 1_000L

    /** Frases que llegaron a la costura, en orden. */
    private val seamCalls = mutableListOf<String>()

    @Before
    fun setUp() {
        journal = InMemoryConversationJournal()
        consolidator = InMemorySessionMemoryConsolidator()
        memory = MemoryCoordinator(
            journal = journal,
            consolidator = consolidator,
            scope = testScope,
            userIdProvider = { "usr_test" },
            clock = { now },
            sessionId = "ses_test"
        )
        cognition = InMemorySpeechCognitionAdapter()
        outbound = RecordingOutbound()
        seamCalls.clear()
        orchestrator = TurnOrchestrator(
            scope = testScope,
            speechOutbound = SpeechOutboundEngine(outbound),
            autoSleepTimeoutMs = 10_000L,
            followUpTimeoutMs = 5_000L
        )
    }

    private fun session(
        ledger: InteractionLedger? = null,
        fastPath: (suspend (String) -> SkillResult?)? = { text ->
            seamCalls += text
            SkillResult(success = true, spokenFeedback = "Linterna encendida.")
        }
    ): VoiceSession = VoiceSession(
        scope = testScope,
        outboundAdapter = outbound,
        speechSegmenter = SpeechSegmenter(
            vad = VadProcessor(clock = { 0L }),
            preRollCapacity = 5
        ),
        speechOutbound = SpeechOutboundEngine(outbound),
        turnOrchestrator = orchestrator,
        speechCognition = cognition,
        memory = memory,
        interactions = ledger,
        fastPath = fastPath,
        nowProvider = { now }
    )

    @Test
    fun testMechanicalActionSpeaksWithoutCallingTheModel() = runTest(testDispatcher) {
        val s = session()

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        assertEquals(listOf("Fifo prende la linterna"), seamCalls)
        assertTrue(
            "la acción mecánica pagó una ida a la red: ${cognition.receivedQueries}",
            cognition.receivedQueries.isEmpty()
        )
        assertEquals(listOf("Linterna encendida."), outbound.spoken)
    }

    /**
     * La costura recibe la frase cruda. Con la consulta extraída el localizador pierde la
     * invocación («Fifo, ¿dónde estás?» → «¿dónde estás?») y la rama que busca al
     * dispositivo deja de dispararse.
     */
    @Test
    fun testSeamReceivesTheRawUtteranceNotTheExtractedQuery() = runTest(testDispatcher) {
        val s = session()

        s.processUserUtterance("Fifo, ¿dónde estás?")
        testDispatcher.scheduler.runCurrent()

        assertEquals(listOf("Fifo, ¿dónde estás?"), seamCalls)
    }

    @Test
    fun testMechanicalTurnIsJournalledAndLeavesItsInteraction() = runTest(testDispatcher) {
        val ledger = InteractionLedger(clock = { now })
        val s = session(ledger = ledger)

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        val entry = journal.all().single()
        assertEquals("Fifo prende la linterna", entry.userText)
        assertEquals("Linterna encendida.", entry.assistantText)
        assertFalse("una acción ejecutada no es un turno para reparar", entry.needsRepair)

        val fact = ledger.recent().single()
        assertEquals("Fifo prende la linterna", fact.what)
        assertEquals(InteractionOrigin.MODEL_TURN, fact.origin)
    }

    @Test
    fun testSleepCommandStillGoesToTheModelForItsFarewell() = runTest(testDispatcher) {
        val s = session()

        s.processUserUtterance("Fifo, duérmete")
        testDispatcher.scheduler.runCurrent()

        assertTrue("el descanso se resolvió con una frase enlatada: $seamCalls", seamCalls.isEmpty())
        assertEquals(1, cognition.receivedQueries.size)
        assertEquals(listOf(cognition.responseToReturn), outbound.spoken)
    }

    @Test
    fun testSilenceCommandNeverReachesTheSeam() = runTest(testDispatcher) {
        val s = session()

        s.processUserUtterance("Fifo silencio")
        testDispatcher.scheduler.runCurrent()

        assertTrue(seamCalls.isEmpty())
        assertTrue(cognition.receivedQueries.isEmpty())
        assertTrue(outbound.spoken.isEmpty())
    }

    @Test
    fun testUnresolvedIntentFallsThroughToTheModel() = runTest(testDispatcher) {
        val s = session(fastPath = { text -> seamCalls += text; null })

        s.processUserUtterance("Fifo, ¿qué me recomendaste para la presión?")
        testDispatcher.scheduler.runCurrent()

        assertEquals(1, seamCalls.size)
        assertEquals(1, cognition.receivedQueries.size)
        assertEquals(listOf(cognition.responseToReturn), outbound.spoken)
    }

    @Test
    fun testWithoutSeamEveryTurnGoesToTheModel() = runTest(testDispatcher) {
        val s = session(fastPath = null)

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        assertEquals(1, cognition.receivedQueries.size)
        assertEquals(listOf(cognition.responseToReturn), outbound.spoken)
    }

    /**
     * La ruta ya empezó: el router entrega el hecho con `spokenFeedback` vacío y quien
     * habla es el modelo, con el hecho delante y la ventana de seguimiento abierta
     * (#46 4d). Antes esta rama locutaba «Ruta iniciada hacia la farmacia.» escrita a mano.
     */
    @Test
    fun testFactWithoutPayloadIsNarratedByTheModelAndOpensTheWindow() = runTest(testDispatcher) {
        val s = session(fastPath = { text ->
            seamCalls += text
            SkillResult(
                success = true,
                spokenFeedback = "",
                data = mapOf(
                    "navigation_started" to "Farmacia Los Aromos",
                    "keep_listening" to true
                )
            )
        })

        s.processUserUtterance("Fifo, sí, guíame")
        testDispatcher.scheduler.runCurrent()

        assertTrue(
            "una ruta recién confirmada cerró la ventana: la persona tiene que volver a decir Fifo",
            orchestrator.expectFollowUp.value
        )
        assertEquals(1, cognition.receivedQueries.size)
        val prompt = cognition.receivedQueries.single()
        assertTrue("el hecho no llegó al modelo: $prompt", prompt.contains("navigation_started=Farmacia Los Aromos"))
        assertTrue(
            "el prompt del hecho no encarga la acción: $prompt. Sin esa encarga el modelo puede " +
                "ejecutar otra vez la ruta que ya empezó.",
            prompt.contains("no la vuelvas a ejecutar")
        )
        assertFalse(
            "la bandera de la ventana no es un hecho que valga la pena narrar: $prompt",
            prompt.contains("keep_listening")
        )
        assertEquals(listOf(cognition.responseToReturn), outbound.spoken)
        assertEquals(
            "el turno se anotó con el prompt en vez de la frase de la persona",
            "Fifo, sí, guíame",
            journal.all().single().userText
        )
    }

    /**
     * El localizador sin última ubicación conocida no tiene frase: `FindFifoDeviceSkill`
     * devuelve `success = false`, `spokenFeedback` vacío y el hecho de que no hay registro
     * (#46 5e). Al pasar la narración por el mismo filtro que las herramientas, una clave no
     * publicada desaparece: el modelo recibiría el encargo de informar sin saber qué pasó
     * ni cuándo se vio al robot.
     */
    @Test
    fun testLocatorFactsReachTheModelThroughTheSameFilter() = runTest(testDispatcher) {
        val s = session(fastPath = { text ->
            seamCalls += text
            SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf(
                    "status" to "disconnected",
                    "error" to "no_last_location",
                    "last_seen_time" to "18:40",
                    "last_address" to "Av. Providencia 123",
                    "latitude" to 0.0,
                    "longitude" to 0.0
                )
            )
        })

        s.processUserUtterance("Fifo, ¿dónde estás?")
        testDispatcher.scheduler.runCurrent()

        val prompt = cognition.receivedQueries.single()
        assertTrue("el fallo no llegó al modelo: $prompt", prompt.contains("error=no_last_location"))
        assertTrue("la dirección no llegó al modelo: $prompt", prompt.contains("last_address=Av. Providencia 123"))
        assertTrue("la hora del último contacto no llegó al modelo: $prompt", prompt.contains("last_seen_time=18:40"))
        assertTrue(
            "un fallo se le encargó al modelo como si hubiera salido: $prompt",
            prompt.contains("no pudo completarla")
        )
    }

    @Test
    fun testWithoutKeepListeningTheWindowStaysClosed() = runTest(testDispatcher) {
        val s = session()

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        assertFalse(orchestrator.expectFollowUp.value)
    }

    /**
     * Guarda de cableado. El parámetro tiene default `null`, así que si el pipeline deja
     * de pasarlo el fast-path se apaga en silencio y ninguna prueba de comportamiento se
     * pone roja: las de arriba construyen su propia sesión. Esta lee el fuente de
     * producción, que es el único lugar donde la costura se conecta de verdad.
     */
    @Test
    fun testProductionPipelineWiresTheSeamToTheRegistryFastPath() {
        val source = SkillSchemasFromSource.sourceOf("pipeline/session/VoiceSessionPipeline.kt")
        val wiring = Regex("""fastPath\s*=\s*\{[^}]*tryExecuteVoiceIntent[^}]*\}""")
        assertTrue(
            "VoiceSessionPipeline no conecta fastPath con tryExecuteVoiceIntent: el camino mecánico queda apagado en SESSION",
            wiring.containsMatchIn(source)
        )
    }

    /**
     * Un fallo del teléfono no es un estado de fallback: lo narra el modelo con el hecho,
     * y el encargo tiene que decir que **no** quedó hecho (#46 5a). Con el prompt del éxito
     * —«informa que ya quedó hecho»— Fifo le afirmarían a la persona lo contrario de lo
     * que pasó.
     */
    @Test
    fun testFailedMechanicalActionIsNarratedAsAFailure() = runTest(testDispatcher) {
        val s = session(fastPath = { text ->
            seamCalls += text
            SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf(
                    "feature" to "flashlight",
                    "state" to "on",
                    "error" to "torch_failed",
                    "detail" to "CameraAccessException",
                )
            )
        })

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        assertEquals(1, cognition.receivedQueries.size)
        val prompt = cognition.receivedQueries.single()
        assertTrue("el hecho del fallo no llegó al modelo: $prompt", prompt.contains("error=torch_failed"))
        assertTrue("se perdió la razón del fallo: $prompt", prompt.contains("detail=CameraAccessException"))
        assertTrue(
            "el prompt de un fallo encargó informar que quedó hecho: $prompt",
            prompt.contains("no pudo completarla") && !prompt.contains("ya quedó hecho")
        )
        assertTrue("un fallo autoriza re-ejecutar la acción: $prompt", prompt.contains("no la vuelvas a ejecutar"))
        assertEquals(listOf(cognition.responseToReturn), outbound.spoken)
    }

    /**
     * Sin modelo no hay hecho que narrar y el turno cae al fallback tipado, no al silencio.
     * Es el único caso en que la regla 1 admite una oración escrita.
     */
    @Test
    fun testFailedFactWithoutModelFallsBackToTheTypedTurn() = runTest(testDispatcher) {
        cognition.failureToReturn = DialogTurn.Unavailable(DialogTurn.Reason.NETWORK)
        val s = session(fastPath = { text ->
            seamCalls += text
            SkillResult(success = false, spokenFeedback = "", data = mapOf("error" to "no_camera_service"))
        })

        s.processUserUtterance("Fifo prende la linterna")
        testDispatcher.scheduler.runCurrent()

        assertEquals(1, outbound.spoken.size)
        assertEquals(
            "el turno se anotó como resuelto cuando el modelo no respondió",
            true,
            journal.all().single().needsRepair
        )
    }

    private class RecordingOutbound : AudioOutboundAdapter {
        val spoken = mutableListOf<String>()

        override var isSpeaking: Boolean = false
            private set

        override fun speak(
            text: String,
            onRmsUpdate: ((Double) -> Unit)?,
            onFinish: (() -> Unit)?
        ) {
            spoken.add(text)
            isSpeaking = true
            onRmsUpdate?.invoke(0.5)
        }

        override fun stop() {
            isSpeaking = false
        }
    }
}