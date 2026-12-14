package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.ProactiveIdeaCandidate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Disciplina de entrega de la idea del día (issue #23): nunca antes de que el
 * turno termine, nunca dos veces el mismo día, nunca una frase hoy falsa, y
 * nunca una frase inventada cuando no hay nada que decir.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProactiveIdeaDispatcherTest {

    companion object {
        /** El doble de [Harness] es una clase anidada: necesita el reloj propio. */
        private const val NOW = 1_765_600_000_000L
    }

    private val now = NOW
    private val day = ProactiveIdeationPolicy.dayKeyOf(now)

    private class Harness(private val scope: kotlinx.coroutines.CoroutineScope) {
        val store = FakeProactiveIdeaStore(consent = true)
        val spoken = mutableListOf<String>()
        var awaitIdleCalls = 0
        var paused = false
        var fresh: (ProactiveIdeaCandidate) -> Boolean = { true }
        val idle = CompletableDeferred<Unit>()

        fun dispatcher(failSpeak: Boolean = false) = ProactiveIdeaDispatcher(
            scope = scope,
            awaitIdle = {
                awaitIdleCalls++
                idle.await()
            },
            store = store,
            isFresh = { candidate -> fresh(candidate) },
            isSilenced = { paused },
            speak = {
                if (failSpeak) throw IllegalStateException("TTS muerto")
                spoken += it
            },
            clock = { NOW }
        )
    }

    @Test
    fun `sin consentimiento ni siquiera espera el turno libre`() = runTest {
        val harness = Harness(this)
        harness.store.apply {
            consentGranted = false
            pending = idea(now, candidate("sal a caminar"))
        }
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        advanceUntilIdle()

        assertEquals(0, harness.awaitIdleCalls)
        assertTrue(harness.spoken.isEmpty())
        // La idea pendiente no se toca: el día sigue siendo del usuario.
        assertEquals(1, harness.store.pending!!.candidates.size)
    }

    @Test
    fun `la idea no compite con el turno en curso, espera a que esté libre`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("tu nieta cumple hoy"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        testScheduler.runCurrent()
        assertTrue(harness.spoken.isEmpty()) // sigue PROCESSING/SPEAKING
        assertEquals(1, harness.awaitIdleCalls)

        harness.idle.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf("tu nieta cumple hoy"), harness.spoken)
    }

    @Test
    fun `dos momentos seguidos coalescen en una sola locución`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("regala una llamada"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        dispatcher.offer(ProactiveMoment.ROUTE_START)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        // Una sola espera del turno libre y una sola frase: la oferta nueva
        // alimenta el drenaje vivo en vez de encadenar dos entregas.
        assertEquals(1, harness.spoken.size)
        assertEquals(1, harness.awaitIdleCalls)
    }

    @Test
    fun `una idea llegada despues de hablar la del dia no vuelve a hablar`() = runTest {
        // El día ya se habló (el pipeline pudo reiniciar o la ruta habló primero) y
        // el almacén guarda otra idea fresca: la cadencia prometida es UNA idea por
        // día, así que este momento debe cerrar en silencio sin gastar la espera.
        val harness = Harness(this)
        harness.store.spokenDay = day
        harness.store.pending = idea(now, candidate("una idea nueva del mismo día"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        dispatcher.offer(ProactiveMoment.ROUTE_START)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(harness.spoken.isEmpty())
        assertEquals(0, harness.awaitIdleCalls)
        assertEquals(0, harness.store.claimCalls)
        // La idea no se consume: sigue siendo terreno de la caducidad.
        assertTrue(harness.store.pending != null)
    }

    @Test
    fun `despertar otra vez el mismo día no repite la idea`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("toma agua"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, harness.spoken.size)
        val idleCallsAfterFirst = harness.awaitIdleCalls

        dispatcher.offer(ProactiveMoment.WAKE)
        testScheduler.runCurrent()

        assertEquals(1, harness.spoken.size)
        assertEquals(idleCallsAfterFirst, harness.awaitIdleCalls)
        assertEquals(day, harness.store.spokenDay)
    }

    @Test
    fun `una idea caducada se descarta en silencio`() = runTest {
        val harness = Harness(this)
        val stale = idea(
            now - ProactiveIdeationPolicy.IDEA_TTL_MILLIS,
            candidate("mañana hay feria")
        )
        harness.store.pending = stale
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(harness.spoken.isEmpty())
        assertNull(harness.store.pending)
        assertEquals(0, harness.store.claimCalls)
    }

    @Test
    fun `un candidato cuyo hecho ya es falso no se locuta`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(
            now,
            candidate("toca tu pastilla", kind = ProactiveIdeationPolicy.KIND_REMINDER, ref = "r1")
        )
        harness.fresh = { candidate -> !candidate.text.contains("pastilla") } // recordatorio completado
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(harness.spoken.isEmpty())
        assertNull(harness.store.pending)
    }

    @Test
    fun `de varios candidatos sobrevive el primero aún fresco`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(
            now,
            candidate("pasa por la plaza", kind = ProactiveIdeationPolicy.KIND_ROUTE, ref = "Plaza"),
            candidate("llama a tu hija", kind = ProactiveIdeationPolicy.KIND_GENERAL)
        )
        harness.fresh = { it.kind != ProactiveIdeationPolicy.KIND_ROUTE } // ruta ya terminó
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.ROUTE_START)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(listOf("llama a tu hija"), harness.spoken)
    }

    @Test
    fun `revocar el consentimiento antes de hablar silencia y descarta`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("buen clima hoy"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        testScheduler.runCurrent() // drain ya comenzó, está esperando el turno
        harness.store.consentGranted = false
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(harness.spoken.isEmpty())
        assertNull(harness.store.pending)
        assertNull(harness.store.spokenDay) // no se marcó: no se habló
    }

    @Test
    fun `la pausa consciente silencia el acompañamiento proactive`() = runTest {
        val harness = Harness(this)
        harness.paused = true
        harness.store.pending = idea(now, candidate("avanza dos cuadras"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.ROUTE_START)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(harness.spoken.isEmpty())
        assertEquals(0, harness.awaitIdleCalls)
        // La idea queda pendiente: la pausa es temporal, la idea todavía es de hoy.
        assertTrue(harness.store.pending != null)
    }

    @Test
    fun `si el motor de voz revienta no se rompe el pipeline ni se repite la idea`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("riega las plantas"))
        val dispatcher = harness.dispatcher(failSpeak = true)

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent() // sin excepción propagada: el launch muere limpio

        assertNull(harness.store.pending)
        assertEquals(day, harness.store.spokenDay) // el reclamo ya consumió el día
    }

    @Test
    fun `sin idea pendiente no hay nada que hablar, aunque el resto esté listo`() = runTest {
        val harness = Harness(this)
        harness.store.pending = null
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(0, harness.awaitIdleCalls)
        assertTrue(harness.spoken.isEmpty())
    }

    @Test
    fun `la entrega siempre pasa por el reclamo atómico antes de hablar`() = runTest {
        val harness = Harness(this)
        harness.store.pending = idea(now, candidate("escucha tangos viejos"))
        val dispatcher = harness.dispatcher()

        dispatcher.offer(ProactiveMoment.WAKE)
        harness.idle.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(1, harness.store.claimCalls)
        assertEquals(listOf("escucha tangos viejos"), harness.spoken)
        assertNull(harness.store.pending)
        assertEquals(day, harness.store.spokenDay)
    }
}
