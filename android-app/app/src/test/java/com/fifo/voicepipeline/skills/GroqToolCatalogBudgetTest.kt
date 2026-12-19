package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El bloque de herramientas tiene presupuesto y se mide (#46 unidad 3d).
 *
 * Derivar la forma del `parameterSchemaJson` de cada skill es gratis solo si no se arrastra la
 * prosa larga del schema. Los números están medidos sobre el JSON real del catálogo: 5.674
 * caracteres con el catálogo escrito a mano y 32 parámetros; 7.595 con la forma derivada y la prosa
 * curada antes de recortar; 7.215 con las pistas duplicadas fuera y 51 parámetros (13
 * herramientas); **7.836 con `send_sms` publicado y 55 parámetros** (14 herramientas, medido el
 * 2026-12-16); **8.725 con la política de salvaguarda publicada y 56 parámetros** (14
 * herramientas, medido el 2026-12-18); 11.538 si además viajan las descripciones del schema
 * (+60 % sobre lo que va aquí, medido con la sonda P6 del arnés de mutación).
 *
 * El techo se fija contra el pedido completo, no contra el bloque aislado. Medido: el
 * `SYSTEM_PROMPT` estático ocupa 3.892 caracteres, así que un pedido sin contexto dinámico ni
 * historial son 12.617 caracteres (3.892 + 8.725, medido el 2026-12-18). A 3,8 caracteres por
 * token eso son ~3.320 tokens — **estimado**: el módulo de pruebas no tiene tokenizador— contra el
 * límite de 7.000 ITPM que ya obliga a recortar el historial a los últimos 2 turnos
 * (`network/GroqDialogClient.kt:249`) y el `max_tokens` de 384 del diálogo. `send_sms` costó 621
 * caracteres, el precio medido de una herramienta de cuatro parámetros; la alternativa era recortar
 * prosa curada de las demás y cambiar cómo se comporta el modelo por una herramienta que la persona
 * pidió.
 *
 * La política de salvaguarda de #46 5b costó **889 caracteres** medidos (7.836 → 8.725) y un
 * parámetro (`emergency_contact`). Se pagó porque las tres reglas dejaron de viajar como oración
 * en el resultado de la habilidad: si el catálogo no las cuenta, el modelo recibe un hecho
 * (`error = abuse_safeguard`) que no sabe interpretar y lo rellena solo. La alternativa era
 * dejar a Fifo sin la regla pública, que es justo lo que #46 viene a quitar.
 *
 * La guarda fija los dos números: el bloque no puede crecer del presupuesto ni vaciarse de
 * parámetros para cumplirlo (recuperar las manos ocultas es el objetivo del cambio). El margen
 * sobre lo medido es de 75 caracteres, deliberadamente corto: la siguiente herramienta tiene que
 * re-medir contra el pedido completo, no caber por suerte.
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
            "El bloque de herramientas pasó a $chars caracteres. Medido: 5.674 con el catálogo escrito a " +
                "mano y 32 parámetros, 7.215 con la forma derivada y 51 (13 herramientas), 7.836 con " +
                "`send_sms` y 55 (14), 8.725 con la política de salvaguarda y 56 (14). El techo 8.800 " +
                "deja 75 de margen sobre lo medido. Si hace falta más, re-medir contra el pedido " +
                "completo (SYSTEM_PROMPT 3.892 estáticos + contexto dinámico + historial) y subir el " +
                "número con la medición, no para que pase.",
            chars <= 8_800,
        )
        assertTrue(
            "Solo $props parámetros publicados: recuperar las manos ocultas era el objetivo (32 con el " +
                "catálogo a mano, 51 sin `send_sms`, 55 con ella, 56 con la política de salvaguarda). " +
                "Bajar de 45 significa volver a esconder.",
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
