package com.fifo.voicepipeline.network

import com.fifo.voicepipeline.pipeline.session.factPromptFor
import com.fifo.voicepipeline.skills.SkillResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El sobre que recibe el modelo por una herramienta, ejecutado (#46 5f).
 *
 * Hasta aquí el contrato del sobre solo se podía leer del fuente: `GroqDialogClient`
 * armaba el mapa inline y `SkillResult.additionalData` —declarado como contexto para que
 * el LLM redacte— no lo leía nadie en todo `src`. Con el dueño del filtro se puede correr
 * el sobre real sobre un resultado real, que es la única prueba de que el hecho llega.
 *
 * Lo que estas pruebas no dicen: que el modelo redacte bien con el hecho. Llegan hasta el
 * mapa que se serializa; la redacción es comportamiento del LLM.
 */
class ToolPayloadFilterTest {

    @Test
    fun `el sobre lleva los hechos de data y de additionalData`() {
        val result = SkillResult(
            success = true,
            spokenFeedback = "Noticias: se cayó el sistema.",
            data = mapOf("query" to "salud", "articles_count" to 3, "sources" to listOf("Emol")),
            additionalData = mapOf("news_summary" to "- Primer titular\n- Segundo titular\n- Tercer titular")
        )

        val payload = ToolPayloadFilter.toolPayload(result)
        @Suppress("UNCHECKED_CAST")
        val data = payload["data"] as Map<String, Any?>

        assertEquals(
            "los titulares completos no llegaron al modelo: sin ellos solo ve el primero, " +
                "el que la habilidad metió dentro de su frase",
            "- Primer titular\n- Segundo titular\n- Tercer titular",
            data["news_summary"],
        )
        assertEquals(3, data["articles_count"])
        assertEquals(listOf("Emol"), data["sources"])
        assertEquals("salud", data["query"])
    }

    @Test
    fun `el sobre filtra las claves que el modelo no puede usar`() {
        val result = SkillResult(
            success = true,
            spokenFeedback = "Ruta iniciada.",
            data = mapOf("destination" to "Farmacia Cruz Verde", "keep_listening" to true),
            additionalData = mapOf("web_snippets" to "Horario: 9 a 20", "icon" to "map")
        )

        @Suppress("UNCHECKED_CAST")
        val data = ToolPayloadFilter.toolPayload(result)["data"] as Map<String, Any?>

        assertEquals(setOf("destination", "web_snippets"), data.keys)
        assertFalse(
            "la bandera de la ventana de seguimiento se publicó: la lee el pipeline, no es un " +
                "hecho que valga la pena narrar",
            data.containsKey("keep_listening"),
        )
        assertFalse("un icono de la UI viajó al modelo como si fuera un hecho", data.containsKey("icon"))
    }

    @Test
    fun `la frase de la habilidad viaja como respaldo y no como respuesta`() {
        val frase = "En Providencia: 22°C, sensación 21°C, cielo despejado."
        val payload = ToolPayloadFilter.toolPayload(
            SkillResult(success = true, spokenFeedback = frase, data = mapOf("temperature_celsius" to 22))
        )

        assertEquals(setOf("success", "fallback_phrase", "data"), payload.keys)
        assertEquals(
            "la frase cambió de nombre pero no de lugar: el modelo tiene que recibirla como " +
                "respaldo, no como la oración que hay que decir",
            frase,
            payload["fallback_phrase"],
        )
        assertTrue(payload.containsKey("success"))
    }

    @Test
    fun `la narracion del hecho ve el mismo contexto adicional`() {
        val result = SkillResult(
            success = true,
            spokenFeedback = "",
            data = mapOf("room" to "cocina", "rssi" to -71),
            additionalData = mapOf("article_extract" to "Extracto de Wikipedia")
        )

        val encargo = factPromptFor("¿dónde está Fifo?", result)

        assertTrue("el lugar no llegó a la narración del hecho: $encargo", encargo.contains("room=cocina"))
        assertTrue(
            "la narración del hecho no ve `additionalData`: el mismo resultado llega distinto " +
                "según por dónde entró la persona (#46 5e/5f). Encargo: $encargo",
            encargo.contains("article_extract=Extracto de Wikipedia"),
        )
        assertFalse("un dBm crudo se narró como si el modelo supiera qué significa: $encargo", encargo.contains("rssi"))
        assertEquals(
            "los hechos del sobre y los de la narración tienen que ser el mismo mapa",
            ToolPayloadFilter.facts(result),
            ToolPayloadFilter.toolPayload(result)["data"],
        )
    }
}