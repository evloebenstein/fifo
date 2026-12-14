package com.fifo.voicepipeline.proactive

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Presupuesto diario de la pasada (issue #23): una idea por día, UN Groq call como
 * techo pase lo que pase, cero gasto sin red y silencio honrado cuando el modelo
 * falla.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProactiveIdeationRunnerTest {

    private val now = 1_765_600_000_000L
    private val day = ProactiveIdeationPolicy.dayKeyOf(now)

    private fun runner(
        store: FakeProactiveIdeaStore,
        port: RecordingProactiveIdeaPort,
        context: String = "perfil doña Rosa; pastilla 9:00",
        online: Boolean = true
    ) = ProactiveIdeationRunner(
        store = store,
        port = port,
        contextWindow = { context },
        clock = { now },
        isOnline = { online }
    )

    @Test
    fun `sin consentimiento no hay pasada ni llamada al modelo`() = runTest {
        val store = FakeProactiveIdeaStore(consent = false)
        val port = RecordingProactiveIdeaPort(response = "[]")

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.NO_CONSENT, outcome)
        assertTrue(port.inputs.isEmpty())
        assertNull(store.lastPass)
    }

    @Test
    fun `dos pasadas el mismo día solo llaman al modelo una vez`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(
            response = """[{"text":"tu nieta cumple años mañana","kind":"general","ref":""}]"""
        )

        val first = runner(store, port).runDailyPass()
        val second = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.GENERATED, first)
        assertEquals(IdeationOutcome.ALREADY_RAN, second)
        assertEquals(1, port.inputs.size)
        assertEquals(day, store.lastPass)
    }

    @Test
    fun `un día nuevo vuelve a habilitar la pasada`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        store.lastPass = "2026-01-01"
        val port = RecordingProactiveIdeaPort(response = "[]")

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.NO_USABLE_IDEA, outcome)
        assertEquals(day, store.lastPass)
    }

    @Test
    fun `respuesta nula del modelo falla sin quemar el día ni persistir idea`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(response = null)

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.FAILED, outcome)
        assertNull(store.pending)
        assertNull(store.lastPass) // el día sigue abierto para reintentar
        assertEquals(1, store.attemptCount(day)) // pero el intento cuenta
    }

    @Test
    fun `una excepción de red se registra como fallo, no como crash`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(failure = IllegalStateException("socket cerrado"))

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.FAILED, outcome)
        assertNull(store.pending)
        assertNull(store.lastPass)
    }

    @Test
    fun `una respuesta ilegible falla sin grabar nada`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(response = "Hoy hace sol, ¿sale a caminar?")

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.FAILED, outcome)
        assertNull(store.pending)
    }

    @Test
    fun `el presupuesto diario es exactamente una llamada a Groq, pase lo que pase`() = runTest {
        // Coste: el feature promete UN Groq call por día. WorkManager puede despertar
        // muchas veces (flex window, Doze, reintentos, reinicio del teléfono); la
        // puerta vive en el almacén persistido, no en el programador.
        assertEquals(1, ProactiveIdeationPolicy.MAX_ATTEMPTS_PER_DAY)
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(response = null) // siempre falla

        val outcomes = List(6) { runner(store, port).runDailyPass() }

        assertEquals(1, port.inputs.size)
        assertEquals(IdeationOutcome.FAILED, outcomes.first())
        assertEquals(List(5) { IdeationOutcome.ATTEMPT_LIMIT }, outcomes.drop(1))
    }

    @Test
    fun `una excepción del modelo tampoco autoriza una segunda llamada el mismo día`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(failure = IllegalStateException("socket cerrado"))

        repeat(4) { runner(store, port).runDailyPass() }

        assertEquals(1, port.inputs.size)
        assertEquals(1, store.attemptCount(day))
    }

    @Test
    fun `el techo de intentos cierra el día sin seguir llamando`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        repeat(ProactiveIdeationPolicy.MAX_ATTEMPTS_PER_DAY) { store.recordAttempt(day) }
        val port = RecordingProactiveIdeaPort(response = """[{"text":"algo","kind":"general"}]""")

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.ATTEMPT_LIMIT, outcome)
        assertTrue(port.inputs.isEmpty())
    }

    @Test
    fun `sin red no se gasta intento ni día ni se llama al modelo`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(response = """[{"text":"algo","kind":"general"}]""")

        val outcome = runner(store, port, online = false).runDailyPass()

        assertEquals(IdeationOutcome.OFFLINE, outcome)
        assertEquals(0, store.attemptCount(day))
        assertNull(store.lastPass)
        assertTrue(port.inputs.isEmpty())
    }

    @Test
    fun `el contexto llega al puerto recortado al presupuesto de palabras`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val port = RecordingProactiveIdeaPort(response = "[]")
        val huge = (1..400).joinToString(" ") { "palabra$it" }

        runner(store, port, context = huge).runDailyPass()

        val input = port.inputs.single()
        assertEquals(ProactiveIdeationPolicy.IDEATION_INPUT_MAX_WORDS, input.split(" ").size)
    }

    @Test
    fun `una pasada exitosa persiste a lo sumo tres candidatos con su marca de tiempo`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        val many = (1..5).joinToString(",") {
            """{"text":"idea $it para hoy","kind":"general","ref":""}"""
        }
        val port = RecordingProactiveIdeaPort(response = "[$many]")

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.GENERATED, outcome)
        val saved = store.pending!!
        assertEquals(ProactiveIdeationPolicy.MAX_CANDIDATES, saved.candidates.size)
        assertEquals(now, saved.generatedAtMillis)
        assertTrue(saved.id.isNotBlank())
    }

    @Test
    fun `si todo lo propuesto era hablablemente basura el día se consume en silencio`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        // El modelo respondió estructura válida pero todo contenía la invocación.
        val port = RecordingProactiveIdeaPort(
            response = """[{"text":"Fifo, sale a caminar","kind":"general","ref":""}]"""
        )

        val outcome = runner(store, port).runDailyPass()

        assertEquals(IdeationOutcome.NO_USABLE_IDEA, outcome)
        assertEquals(day, store.lastPass) // consumida: no re-llamar hoy
        assertNull(store.pending) // y nada hablable guardado
    }

    @Test
    fun `un fallo no escribe ninguna idea nueva`() = runTest {
        val store = FakeProactiveIdeaStore(consent = true)
        store.pending = idea(now, candidate("residuo de otra jornada"))
        val port = RecordingProactiveIdeaPort(response = null)

        runner(store, port).runDailyPass()

        // El fallo no escribe ni borra: la pendiente previa es terreno del
        // dispatcher (caducidad), no del runner.
        assertEquals("residuo de otra jornada", store.pending!!.candidates.single().text)
    }
}
