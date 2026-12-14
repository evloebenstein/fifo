package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.data.context.InMemoryDeepContextPort
import com.fifo.voicepipeline.data.model.DeepContextResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contrato del skill `recall_past_context` (ADR-0049, endurecido por #42).
 *
 * El skill devuelve **payload**, no una frase: `spokenFeedback` siempre queda
 * vacío y el LLM redacta. `no_evidence` es un hecho para que el modelo lo diga
 * con honestidad, no una locución enlatada.
 *
 * Lo que añade #42: el estado lo decide quien recuperó. El skill ya no deriva
 * `context_status` de "hay fragmentos", porque el backend distingue `synthesized`
 * de `fallback` y los dos traen fragmentos; derivarlos igual convertía el
 * ensamblado determinista en un hallazgo confirmado.
 */
class ContextRecallSkillTest {

    @Test
    fun `el veredicto del servidor se propaga tal cual, sin convertirlo en hallazgo`() = runTest {
        val skill = ContextRecallSkill { query ->
            DeepContextResult(
                relevantExcerpts = listOf("Carmen habló de sus orquídeas.", "Tomás la visitó."),
                foundEntities = listOf("Carmen", "Tomás"),
                synthesizedContext = "Charla sobre jardinería y familia.",
                conversationsSearched = 4,
                contextStatus = "synthesized",
                synthesisEngine = "model",
                correlations = listOf("Carmen ↔ orquídeas", "Tomás ↔ casa de Carmen"),
                informationGaps = listOf("No se registró la fecha de la visita")
            )
        }

        val result = skill.execute(mapOf("query" to "orquídeas", "context_hint" to "planta"))

        assertTrue(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("synthesized", result.data["context_status"])
        assertEquals("model", result.data["synthesis_engine"])
        assertEquals("orquídeas", result.data["query"])
        assertEquals("Charla sobre jardinería y familia.", result.data["synthesized_context"])
        assertTrue(result.data["excerpts"].toString().contains("orquídeas"))
        assertEquals("Carmen, Tomás", result.data["found_entities"])
        assertEquals("4", result.data["conversations_searched"])
        assertTrue(result.data["correlations"].toString().contains("Carmen ↔ orquídeas"))
        assertTrue(result.data["information_gaps"].toString().contains("fecha de la visita"))
    }

    @Test
    fun `la ruta degradada se reporta como fallback, y no como found`() = runTest {
        // Mismo material que la prueba anterior: lo único que cambia es quien lo
        // ensambló. Antes las dos respuestas eran indistinguibles para el modelo.
        val skill = ContextRecallSkill {
            DeepContextResult(
                relevantExcerpts = listOf("Carmen habló de sus orquídeas."),
                foundEntities = listOf("Carmen"),
                synthesizedContext = "Carmen habló de sus orquídeas.",
                conversationsSearched = 2,
                contextStatus = "fallback",
                synthesisEngine = "deterministic"
            )
        }

        val result = skill.execute(mapOf("query" to "orquídeas"))

        assertEquals("fallback", result.data["context_status"])
        assertEquals("deterministic", result.data["synthesis_engine"])
        assertFalse("el vocabulario fabricado no vuelve", result.data.containsKey("found"))
    }

    @Test
    fun `un servidor que dice no_evidence con fragmentos no se reetiqueta`() = runTest {
        // Respuesta contradictoria a propósito: el veredicto del servidor manda,
        // no la cuenta de fragmentos.
        val skill = ContextRecallSkill {
            DeepContextResult(
                relevantExcerpts = listOf("resto suelto"),
                foundEntities = emptyList(),
                synthesizedContext = "",
                conversationsSearched = 3,
                contextStatus = "no_evidence"
            )
        }

        val result = skill.execute(mapOf("query" to "telescopio"))

        assertTrue(result.success)
        assertEquals("no_evidence", result.data["context_status"])
        assertFalse(result.data.containsKey("synthesized_context"))
        assertFalse(result.data.containsKey("excerpts"))
    }

    @Test
    fun `sin veredicto de origen el material se nombra local`() = runTest {
        // Índice local o backend anterior a #22: contextStatus viene vacío.
        val skill = ContextRecallSkill {
            DeepContextResult(
                relevantExcerpts = listOf("Gustos registrados: ajedrez."),
                foundEntities = emptyList(),
                synthesizedContext = "En la memoria del dispositivo: ajedrez.",
                conversationsSearched = 1
            )
        }

        val result = skill.execute(mapOf("query" to "ajedrez"))

        assertEquals("local", result.data["context_status"])
        assertFalse(result.data.containsKey("correlations"))
        assertFalse(result.data.containsKey("information_gaps"))
        assertFalse(result.data.containsKey("synthesis_engine"))
    }

    @Test
    fun `missing evidence is reported as a fact, not spoken`() = runTest {
        val skill = ContextRecallSkill {
            DeepContextResult(
                relevantExcerpts = emptyList(),
                foundEntities = emptyList(),
                synthesizedContext = "",
                conversationsSearched = 2
            )
        }

        val result = skill.execute(mapOf("query" to "telescopio"))

        assertTrue(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("no_evidence", result.data["context_status"])
        assertFalse(result.data.containsKey("synthesized_context"))
    }

    @Test
    fun `blank query is rejected without searching`() = runTest {
        val deep = InMemoryDeepContextPort()
        val skill = ContextRecallSkill { query -> deep.search("usr_carmen", query)!! }

        val result = skill.execute(mapOf("query" to "   "))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_query", result.data["context_status"])
        assertTrue(deep.calls.isEmpty())
    }

    @Test
    fun `la palabra found desaparece del payload en todos los caminos`() = runTest {
        val casos = listOf(
            DeepContextResult(listOf("x"), emptyList(), "y", 1),
            DeepContextResult(listOf("x"), emptyList(), "y", 1, contextStatus = "synthesized"),
            DeepContextResult(listOf("x"), emptyList(), "y", 1, contextStatus = "fallback"),
            DeepContextResult(emptyList(), emptyList(), "", 1, contextStatus = "no_evidence"),
            DeepContextResult(emptyList(), emptyList(), "", 0)
        )
        for (material in casos) {
            val skill = ContextRecallSkill { material }
            val data = skill.execute(mapOf("query" to "prueba")).data
            assertFalse(
                "context_status fabricado en $data",
                data["context_status"] == "found"
            )
        }
    }
}
