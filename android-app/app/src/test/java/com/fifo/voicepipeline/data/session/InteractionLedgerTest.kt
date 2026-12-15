package com.fifo.voicepipeline.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tabla de verdad del registro de interacciones (#46 unidad 3a).
 *
 * Cada caso fija una invariante del archivo, no una interpretación: las edades
 * salen del reloj monótono, la ristra es acotada, repetir no es deduplicar, la
 * ráfaga se ve aunque se entremezclen las acciones y los rótulos se forman solo
 * con datos primitivos. Nada de aquí decide si la persona "está haciendo algo
 * extraño": ese juicio lo hace el modelo con la ristra delante.
 */
class InteractionLedgerTest {

    private class Clock {
        var now: Long = 0L
            private set

        fun millis(): Long = now

        fun advance(seconds: Long) {
            now += seconds * 1_000L
        }

        fun set(millis: Long) {
            now = millis
        }
    }

    private fun ledger(
        capacity: Int = InteractionLedger.DEFAULT_CAPACITY,
        utteranceMaxChars: Int = InteractionLedger.DEFAULT_UTTERANCE_CHARS
    ): Pair<InteractionLedger, Clock> {
        val clock = Clock()
        return InteractionLedger(
            clock = clock::millis,
            capacity = capacity,
            utteranceMaxChars = utteranceMaxChars
        ) to clock
    }

    @Test
    fun `las edades se restan del reloj monotonico y no del reloj de pared`() {
        val (ledger, clock) = ledger()
        ledger.recordUtterance("que hora es")
        clock.set(5_000)
        ledger.recordAction("get_current_time", InteractionOrigin.FAST_PATH)
        clock.set(12_000)

        val facts = ledger.recentWithAges()

        assertEquals(
            listOf(InteractionOrigin.MODEL_TURN, InteractionOrigin.FAST_PATH),
            facts.map { it.origin }
        )
        assertEquals(listOf(12L, 7L), facts.map { it.secondsAgo })
    }

    @Test
    fun `una marca futura no produce edades negativas`() {
        val (ledger, clock) = ledger()
        ledger.recordUtterance("gracias")
        clock.set(-3_000)

        assertEquals(0L, ledger.recentWithAges().single().secondsAgo)
    }

    @Test
    fun `la ristra es acotada y descarta la mas antigua`() {
        val (ledger, clock) = ledger(capacity = 3)
        listOf("primera", "segunda", "tercera", "cuarta", "quinta").forEach {
            ledger.recordUtterance(it)
            clock.advance(1)
        }

        assertEquals(listOf("tercera", "cuarta", "quinta"), ledger.recent().map { it.what })
    }

    @Test
    fun `repetir no deduplica, cada peticion deja su entrada`() {
        val (ledger, clock) = ledger()
        repeat(3) {
            ledger.recordUtterance("que hora es")
            clock.advance(1)
        }

        assertEquals(3, ledger.recent().size)
        assertEquals(3, ledger.repeatRun()?.times)
    }

    @Test
    fun `la rafaga se ve aunque se entremezclen las acciones que la respondieron`() {
        val (ledger, clock) = ledger()
        ledger.recordUtterance("que hora es")
        clock.set(1_000)
        ledger.recordAction("get_current_time", InteractionOrigin.FAST_PATH)
        clock.set(2_000)
        ledger.recordUtterance("que hora es")
        clock.set(3_000)
        ledger.recordAction("get_current_time", InteractionOrigin.FAST_PATH)
        clock.set(4_000)
        ledger.recordUtterance("enciende la linterna")
        clock.set(5_000)
        ledger.recordUtterance("que hora es")

        val run = ledger.repeatRun()

        assertEquals("que hora es", run?.what)
        assertEquals(3, run?.times)
        assertEquals(5L, run?.spanSeconds)
    }

    @Test
    fun `dos peticiones en el mismo segundo ya son ristra que reportar`() {
        val (ledger, _) = ledger()
        ledger.recordUtterance("prender")
        ledger.recordUtterance("prender")

        val run = ledger.repeatRun()

        assertEquals(2, run?.times)
        assertEquals(0L, run?.spanSeconds)
    }

    @Test
    fun `una peticion aislada no es repeticion`() {
        val (ledger, clock) = ledger()
        ledger.recordUtterance("que hora es")
        clock.advance(1)
        ledger.recordUtterance("gracias")

        assertNull(ledger.repeatRun())
    }

    @Test
    fun `el registro agrupa por etiqueta exacta y no por parecido`() {
        val (ledger, clock) = ledger()
        ledger.recordUtterance("prender la linterna")
        clock.advance(1)
        ledger.recordUtterance("apagar la linterna")

        assertNull(
            "aquí no hay listas de palabras: dos verbos distintos no son la misma petición",
            ledger.repeatRun()
        )
    }

    @Test
    fun `la firma de la accion usa solo argumentos primitivos y descarta colecciones`() {
        val (ledger, _) = ledger()

        ledger.recordAction(
            "open_navigation_directions",
            InteractionOrigin.MODEL_TOOL,
            mapOf(
                "destination" to "plaza Nunoa",
                "steps" to 3,
                "waypoints" to listOf("av. piri", "bulnes")
            )
        )

        assertEquals(
            "open_navigation_directions[destination=plaza Nunoa,steps=3]",
            ledger.recent().single().what
        )
    }

    @Test
    fun `una accion sin argumentos se registra con su solo nombre`() {
        val (ledger, _) = ledger()

        ledger.recordAction("keep_listening", InteractionOrigin.FAST_PATH)

        assertEquals("keep_listening", ledger.recent().single().what)
    }

    @Test
    fun `la firma larga se recorta conservando la skill y su primer argumento`() {
        val (ledger, _) = ledger()

        ledger.recordAction(
            "send_message",
            InteractionOrigin.MODEL_TOOL,
            mapOf("contact" to "Carmen", "body" to "Un mensaje bastante largo para ver el corte")
        )

        val what = ledger.recent().single().what
        assertEquals(InteractionLedger.ACTION_MAX_CHARS, what.length)
        assertTrue(what, what.startsWith("send_message[contact=Carmen"))
    }

    @Test
    fun `el texto vacio no entra y el largo se recorta`() {
        val (ledger, _) = ledger(utteranceMaxChars = 10)

        ledger.recordUtterance("   ")
        ledger.recordUtterance("holaa")
        ledger.recordUtterance("una frase bastante mas larga del limite")

        assertEquals(listOf("holaa", "una frase "), ledger.recent().map { it.what })
    }

    @Test
    fun `clear vacia la ristra sin tocar la capacidad`() {
        val (ledger, clock) = ledger(capacity = 4)
        repeat(3) {
            ledger.recordUtterance("hora")
            clock.advance(1)
        }

        ledger.clear()

        assertTrue(ledger.recent().isEmpty())
        assertNull(ledger.repeatRun())

        repeat(6) {
            ledger.recordUtterance("hora")
            clock.advance(1)
        }
        assertEquals(4, ledger.recent().size)
    }
}
