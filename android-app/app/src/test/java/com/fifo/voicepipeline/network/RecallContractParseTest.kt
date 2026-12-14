package com.fifo.voicepipeline.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parseo del contrato de `/recall-context` (issue #42).
 *
 * El backend de #22 responde dos contratos superpuestos: el legacy de cuatro
 * claves y el nuevo con el veredicto de la recuperación. Antes solo se leía el
 * primero, así que `fallback` —ruta degradada ensamblada sin modelo— llegaba al
 * skill sin etiqueta y se presentaba como un hallazgo normal.
 */
class RecallContractParseTest {

    @Test
    fun `lee el contrato nuevo de #22 completo`() {
        val obj = JSONObject(
            """
            {
              "relevantExcerpts": ["Carm habló de sus orquídeas"],
              "foundEntities": ["Carm"],
              "synthesizedContext": "Jardinería y visitas.",
              "conversationsSearched": 4,
              "context_status": "fallback",
              "synthesis_engine": "deterministic",
              "correlations": [],
              "information_gaps": ["No hay fecha del encuentro"],
              "truncated": true
            }
            """.trimIndent()
        )

        val parsed = BackendMemoryAdapter.parseRecallPayload(obj)

        assertEquals("fallback", parsed.contextStatus)
        assertEquals("deterministic", parsed.synthesisEngine)
        assertEquals(emptyList<String>(), parsed.correlations)
        assertEquals(listOf("No hay fecha del encuentro"), parsed.informationGaps)
        assertTrue(parsed.truncated)
        assertEquals(4, parsed.conversationsSearched)
    }

    @Test
    fun `un backend sin el contrato nuevo degrada a sin clasificar, no a hallazgo`() {
        val obj = JSONObject(
            """
            {
              "relevantExcerpts": ["algo"],
              "foundEntities": [],
              "synthesizedContext": "resumen",
              "conversationsSearched": 1
            }
            """.trimIndent()
        )

        val parsed = BackendMemoryAdapter.parseRecallPayload(obj)

        // Vacío y no "found": el skill decide cómo nombrar el origen desconocido.
        assertEquals("", parsed.contextStatus)
        assertEquals("", parsed.synthesisEngine)
        assertFalse(parsed.truncated)
        assertTrue(parsed.correlations.isEmpty())
        assertTrue(parsed.informationGaps.isEmpty())
    }

    @Test
    fun `una respuesta sin claves de memoria no lanza y devuelve material vacio`() {
        val parsed = BackendMemoryAdapter.parseRecallPayload(JSONObject("""{"ok":true}"""))

        assertTrue(parsed.relevantExcerpts.isEmpty())
        assertTrue(parsed.foundEntities.isEmpty())
        assertEquals("", parsed.synthesizedContext)
        assertEquals(0, parsed.conversationsSearched)
        assertEquals("", parsed.contextStatus)
    }

    @Test
    fun `descarta correlaciones vacias en lugar de fabricar entradas`() {
        val obj = JSONObject(
            """
            {
              "context_status": "synthesized",
              "correlations": ["A conecta con B", "", "  ", "C aparece con D"]
            }
            """.trimIndent()
        )

        val parsed = BackendMemoryAdapter.parseRecallPayload(obj)

        assertEquals(listOf("A conecta con B", "C aparece con D"), parsed.correlations)
    }
}
