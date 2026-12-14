package com.fifo.voicepipeline.proactive

import com.fifo.voicepipeline.data.model.FifoReminderItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Tabla de verdad de la política de ideación (issue #23): cadencia, caducidad,
 * saneado y frescura decididas en JVM sin tocar Android.
 */
class ProactiveIdeationPolicyTest {

    // ── dayKeyOf: la frontera del "día" es local, no el temporizador ──────

    @Test
    fun `el dayKey es el mismo dentro del mismo día local`() {
        val morning = ProactiveIdeationPolicy.dayKeyOf(ts("2026-03-10T08:00"), UTC)
        val night = ProactiveIdeationPolicy.dayKeyOf(ts("2026-03-10T23:59:59.999"), UTC)
        assertEquals("2026-03-10", morning)
        assertEquals(morning, night)
    }

    @Test
    fun `el dayKey cambia al cruzar la medianoche`() {
        val before = ProactiveIdeationPolicy.dayKeyOf(ts("2026-03-10T23:59:59.999"), UTC)
        val after = ProactiveIdeationPolicy.dayKeyOf(ts("2026-03-11T00:00:00.000"), UTC)
        assertEquals("2026-03-10", before)
        assertEquals("2026-03-11", after)
    }

    // ── isExpired: 6 h, espíritu de ADR-0041 ──────────────────────────────

    @Test
    fun `una idea es fresca hasta antes de las 6 horas`() {
        val generated = 1_700_000_000_000L
        val idea = idea(generated, candidate("pasear por la plaza"))
        assertFalse(
            ProactiveIdeationPolicy.isExpired(idea, generated + ProactiveIdeationPolicy.IDEA_TTL_MILLIS - 1)
        )
    }

    @Test
    fun `la idea caduca exactamente al cumplir las 6 horas`() {
        val generated = 1_700_000_000_000L
        val idea = idea(generated, candidate("pasear por la plaza"))
        assertTrue(ProactiveIdeationPolicy.isExpired(idea, generated + ProactiveIdeationPolicy.IDEA_TTL_MILLIS))
    }

    // ── capWords y el techo del input ─────────────────────────────────────

    @Test
    fun `capWords recorta por palabras sin partir ninguna`() {
        val text = (1..300).joinToString(" ") { "palabra$it" }
        val capped = ProactiveIdeationPolicy.capWords(text, ProactiveIdeationPolicy.IDEATION_INPUT_MAX_WORDS)
        assertEquals(ProactiveIdeationPolicy.IDEATION_INPUT_MAX_WORDS, capped.split(" ").size)
        assertTrue(capped.startsWith("palabra1 "))
        assertTrue(capped.endsWith(" palabra150"))
    }

    // ── parseCandidates: tolerante pero honesta ───────────────────────────

    @Test
    fun `parsea el arreglo envuelto en bloque de codigo y prosa`() {
        val raw = "Claro, aquí va:\n```json\n[{\"text\":\"tomar agua\",\"kind\":\"general\",\"ref\":\"\"}]\n```"
        val parsed = ProactiveIdeationPolicy.parseCandidates(raw)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.size)
        assertEquals("tomar agua", parsed.first().text)
    }

    @Test
    fun `un arreglo vacio es una respuesta valida que propone nada`() {
        assertEquals(emptyList<com.fifo.voicepipeline.data.model.ProactiveIdeaCandidate>(), ProactiveIdeationPolicy.parseCandidates("[]"))
    }

    @Test
    fun `texto sin estructura devuelve null, no una lista vacia`() {
        assertNull(ProactiveIdeationPolicy.parseCandidates("Hoy hace buen tiempo para salir."))
        assertNull(ProactiveIdeationPolicy.parseCandidates("[esto no es json"))
    }

    // ── sanitize: techo, vacíos, eco y tipos ──────────────────────────────

    @Test
    fun `sanitize conserva a lo sumo tres candidatos`() {
        val many = (1..5).map { candidate("idea útil número $it") }
        val kept = ProactiveIdeationPolicy.sanitize(many)
        assertEquals(ProactiveIdeationPolicy.MAX_CANDIDATES, kept.size)
    }

    @Test
    fun `sanitize descarta candidatos sin texto`() {
        val kept = ProactiveIdeationPolicy.sanitize(listOf(candidate("   "), candidate("reguar el almuerzo")))
        assertEquals(listOf("reguar el almuerzo"), kept.map { it.text })
    }

    @Test
    fun `sanitize descarta cualquier candidato que contenga la palabra de invocación`() {
        // Regla de eco del #23: lo hablado por Fifo no puede volver a despertarlo.
        val kept = ProactiveIdeationPolicy.sanitize(
            listOf(
                candidate("Fifo, recuerda tu pastilla de la tensión"),
                candidate("FIFO llama a tu hija"),
                candidate("pide a Fifo que te guíe"),
                candidate("tu nieta cumple años hoy")
            )
        )
        assertEquals(listOf("tu nieta cumple años hoy"), kept.map { it.text })
    }

    @Test
    fun `sanitize recorta cada candidato a una frase`() {
        val long = (1..40).joinToString(" ") { "palabra$it" }
        val kept = ProactiveIdeationPolicy.sanitize(listOf(candidate(long)))
        assertEquals(ProactiveIdeationPolicy.CANDIDATE_MAX_WORDS, kept.single().text.split(" ").size)
    }

    @Test
    fun `sanitize normaliza el tipo y solo conserva refs de reminder y route`() {
        val kept = ProactiveIdeationPolicy.sanitize(
            listOf(
                candidate("toma tu medicación", kind = " Reminder ", ref = " r12 "),
                candidate("vamos hacia la farmacia", kind = "ROUTE", ref = "Farmacia"),
                candidate("lleva paraguas", kind = "weather", ref = "lluvia")
            )
        )
        assertEquals(ProactiveIdeationPolicy.KIND_REMINDER, kept[0].kind)
        assertEquals("r12", kept[0].ref)
        assertEquals(ProactiveIdeationPolicy.KIND_ROUTE, kept[1].kind)
        assertEquals("Farmacia", kept[1].ref)
        assertEquals(ProactiveIdeationPolicy.KIND_GENERAL, kept[2].kind)
        assertEquals("", kept[2].ref)
    }

    // ── isCandidateFresh: hechos que cambiaron desde la pasada ────────────

    @Test
    fun `un candidato general siempre sigue siendo decible`() {
        assertTrue(
            ProactiveIdeationPolicy.isCandidateFresh(candidate("lleva paraguas"), emptyList(), null)
        )
    }

    @Test
    fun `un recordatorio vivo mantiene su idea`() {
        val reminders = listOf(reminder(id = "r1", title = "Pastilla de la tensión"))
        val fresh = candidate("toca tu pastilla", kind = ProactiveIdeationPolicy.KIND_REMINDER, ref = "r1")
        assertTrue(ProactiveIdeationPolicy.isCandidateFresh(fresh, reminders, null))
    }

    @Test
    fun `un recordatorio completado invalida la idea, ya es hecho, no pendiente`() {
        val reminders = listOf(reminder(id = "r1", title = "Pastilla de la tensión", completed = true))
        val stale = candidate("toca tu pastilla", kind = ProactiveIdeationPolicy.KIND_REMINDER, ref = "r1")
        assertFalse(ProactiveIdeationPolicy.isCandidateFresh(stale, reminders, null))
    }

    @Test
    fun `un recordatorio borrado del listado invalida la idea`() {
        val stale = candidate("toca tu pastilla", kind = ProactiveIdeationPolicy.KIND_REMINDER, ref = "r9")
        assertFalse(ProactiveIdeationPolicy.isCandidateFresh(stale, listOf(reminder(id = "r1", title = "otra")), null))
    }

    @Test
    fun `un reminder sin ref no puede verificarse y se descarta`() {
        val unanchored = candidate("toca tu pastilla", kind = ProactiveIdeationPolicy.KIND_REMINDER, ref = "")
        assertFalse(ProactiveIdeationPolicy.isCandidateFresh(unanchored, listOf(reminder(id = "r1", title = "Pastilla")), null))
    }

    @Test
    fun `el ref de un reminder puede ser también el título exacto`() {
        val fresh = candidate(
            "toca tu pastilla",
            kind = ProactiveIdeationPolicy.KIND_REMINDER,
            ref = "pastilla de la tensión"
        )
        assertTrue(
            ProactiveIdeationPolicy.isCandidateFresh(fresh, listOf(reminder(id = "r1", title = "Pastilla de la tensión")), null)
        )
    }

    @Test
    fun `una idea de ruta vive solo mientras esa ruta es la activa`() {
        val route = candidate("vamos a la farmacia", kind = ProactiveIdeationPolicy.KIND_ROUTE, ref = "Farmacia")
        assertTrue(ProactiveIdeationPolicy.isCandidateFresh(route, emptyList(), "Farmacia"))
        // ignoreCase: el nombre del modelo y el del motor difieren en mayúsculas.
        assertTrue(ProactiveIdeationPolicy.isCandidateFresh(route, emptyList(), "FARMACIA"))
    }

    @Test
    fun `una ruta terminada o distinta invalida la idea de ruta`() {
        val route = candidate("vamos a la farmacia", kind = ProactiveIdeationPolicy.KIND_ROUTE, ref = "Farmacia")
        assertFalse(ProactiveIdeationPolicy.isCandidateFresh(route, emptyList(), null))
        assertFalse(ProactiveIdeationPolicy.isCandidateFresh(route, emptyList(), "Plaza Italia"))
    }

    private val UTC = ZoneOffset.UTC

    private fun ts(local: String): Long =
        LocalDateTime.parse(local).toInstant(UTC).toEpochMilli()

    private fun reminder(id: String, title: String, completed: Boolean = false) =
        FifoReminderItem(id = id, title = title, timeStr = "09:00", isCompleted = completed)
}
