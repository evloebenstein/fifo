package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El bloque de herramientas tiene presupuesto y se mide (#46 unidad 3d).
 *
 * Derivar la forma del `parameterSchemaJson` de cada skill es gratis solo si no se arrastra la
 * prosa larga del schema. Los cuatro números están medidos sobre el JSON real de estas 13
 * herramientas: 5.674 caracteres con el catálogo escrito a mano y 32 parámetros; 7.595 con la forma
 * derivada y la prosa curada antes de recortar; 7.215 con las pistas duplicadas fuera y 51
 * parámetros; 11.538 si además viajan las descripciones del schema (+60 % sobre lo que va aquí,
 * medido con la sonda P6 del arnés de mutación). Con el techo de 7.000 ITPM de Groq y el historial
 * de la conversación en el mismo pedido, ese salto no es neutro.
 *
 * La guarda fija los dos números: el bloque no puede crecer del presupuesto ni vaciarse de
 * parámetros para cumplirlo (recuperar las manos ocultas es el objetivo del cambio).
 */
class GroqToolCatalogBudgetTest {

    private val json = GroqToolCatalog().getCompactToolsJson(SkillSchemasFromSource.skills())
    private val tools = JsonParser.parseString(json).asJsonArray

    private fun propsPublicados() = tools.sumOf {
        it.asJsonObject.getAsJsonObject("function").getAsJsonObject("parameters")
            .getAsJsonObject("properties")?.keySet()?.size ?: 0
    }

    @Test
    fun `el bloque de herramientas cabe en el presupuesto medido`() {
        val chars = json.length
        val props = propsPublicados()
        println("SONDA 3d compacto_chars=$chars parametros_publicados=$props herramientas=${tools.size()}")
        assertTrue(
            "El bloque de herramientas pasó a $chars caracteres. Medido en esta unidad: 5.674 con el " +
                "catálogo escrito a mano y 32 parámetros publicados, 7.215 con la forma derivada y 51. " +
                "El techo 7.300 deja margen para una herramienta nueva; si hace falta más, re-medir contra " +
                "el pedido completo (system prompt + historial) y subir el número con la medición, no " +
                "para que pase.",
            chars <= 7_300,
        )
        assertTrue(
            "Solo $props parámetros publicados: recuperar las manos ocultas era el objetivo (32 con el " +
                "catálogo a mano, 51 con la forma derivada). Bajar de 45 significa volver a esconder.",
            props >= 45,
        )
    }

    @Test
    fun `ninguna descripcion de propiedad viaja desde el schema`() {
        val largas = tools.flatMap { tool ->
            val f = tool.asJsonObject.getAsJsonObject("function")
            val props = f.getAsJsonObject("parameters").getAsJsonObject("properties") ?: return@flatMap emptyList()
            props.entrySet().mapNotNull { (key, value) ->
                val d = value.asJsonObject.get("description")?.takeIf { it.isJsonPrimitive }?.asString
                if (d != null && d.length > 120) "${f.get("name").asString}.$key=${d.length}c" else null
            }
        }
        assertTrue(
            "Descripciones de propiedad larguísimas en el prompt: $largas. La prosa larga vive en el " +
                "schema para quien lea el código; al modelo le llega la pista corta del catálogo.",
            largas.isEmpty(),
        )
    }
}
