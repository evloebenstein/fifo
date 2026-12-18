package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El catálogo deriva su forma de la skill (#46 unidad 3d).
 *
 * Mientras el catálogo copiaba los parámetros a mano, las dos listas podían divergir y ninguna
 * prueba lo decía: `manage_phone_call` prometía `action`/`phone_number`/`contact_name` con una
 * descripción que nombraba `make_call` y `end_call`, valores que `PhoneCallSkill.kt:83` no atiende
 * (caen en el `else` de `:342`, que desde #46 5a devuelve el hecho `action_unrecognized` y lo narra
 * el modelo), y
 * `update_profile_and_tastes` publicaba 3 argumentos de los 17 que `ProfileDatabaseSkill` lee.
 *
 * Esta prueba cambia el **schema de una skill falsa** y exige que el JSON publicado cambie con él.
 * Es lo que hace estructuralmente imposible la deriva de 3c: ya no hay una segunda lista que
 * mantener.
 */
class GroqToolCatalogDerivationTest {

    private class FakeSkill(
        override val name: String,
        override val parameterSchemaJson: String,
        override val description: String = "descripción de la skill, no la que manda",
    ) : FifoSkill {
        override suspend fun execute(args: Map<String, Any?>): SkillResult =
            SkillResult(success = true, spokenFeedback = "")
    }

    private fun json(skills: List<FifoSkill>) =
        JsonParser.parseString(GroqToolCatalog().getCompactToolsJson(skills)).asJsonArray

    private fun function(skills: List<FifoSkill>, name: String) =
        json(skills).firstOrNull { it.asJsonObject.getAsJsonObject("function").get("name").asString == name }
            ?.asJsonObject?.getAsJsonObject("function")

    private fun params(skills: List<FifoSkill>, name: String) =
        function(skills, name)!!.getAsJsonObject("parameters")

    private val linterna = """
        {"type":"object","properties":{
            "feature":{"type":"string","enum":["flashlight","volume"],"description":"Descripción larguísima del schema que no debería viajar al prompt porque el catálogo cura su propia prosa y paga tokens por ello"},
            "state":{"type":["string","null"],"enum":["on","off",null]}
        },"required":["feature","inexistente"]}
    """.trimIndent()

    @Test
    fun `la forma publicada sale del schema de la skill`() {
        val skills = listOf(FakeSkill("control_device_hardware", linterna))
        val properties = params(skills, "control_device_hardware").getAsJsonObject("properties")
        assertEquals("los nombres vienen del schema", setOf("feature", "state"), properties.keySet())
        assertEquals("el tipo simple se conserva", "string", properties.getAsJsonObject("feature").get("type").asString)
        assertEquals(
            "el enum llega tal cual",
            listOf("flashlight", "volume"),
            properties.getAsJsonObject("feature").getAsJsonArray("enum").map { it.asString },
        )
        assertEquals(
            "un required que la skill no declaró en properties no se publica",
            listOf("feature"),
            params(skills, "control_device_hardware").getAsJsonArray("required").map { it.asString },
        )
    }

    @Test
    fun `los tipos compuestos se colapsan y el null sale del enum`() {
        val properties = params(listOf(FakeSkill("control_device_hardware", linterna)), "control_device_hardware")
            .getAsJsonObject("properties")
        val state = properties.getAsJsonObject("state")
        assertTrue(
            "el catálogo compacto nunca mandó tipos compuestos: " + state.get("type"),
            state.get("type").isJsonPrimitive,
        )
        assertEquals("string", state.get("type").asString)
        assertFalse("el null no es una opción para el modelo: " + state.getAsJsonArray("enum"),
            state.getAsJsonArray("enum").any { it.isJsonNull || it.asString == "null" })
    }

    @Test
    fun `la descripcion curada del catalogo manda y la del schema no viaja`() {
        val skills = listOf(FakeSkill("control_device_hardware", linterna))
        val f = function(skills, "control_device_hardware")!!
        assertTrue(
            "la descripción del catálogo es la que le dice al modelo que la linterna es la única luz: " +
                f.get("description").asString,
            f.get("description").asString.contains("única luz"),
        )
        assertFalse(
            "si la descripción larga del schema llegara al prompt, el bloque se pagaría el doble",
            f.toString().contains("Descripción larguísima"),
        )
        val state = f.getAsJsonObject("parameters").getAsJsonObject("properties").getAsJsonObject("state")
        assertEquals(
            "la pista corta del catálogo sí viaja",
            "'on'/'off' linterna; 'up'/'down'/'max'/'min' volumen; vacío para battery/time",
            state.get("description").asString,
        )
    }

    @Test
    fun `una herramienta cuya skill no esta registrada no se publica`() {
        val soloRecordatorios = listOf(FakeSkill("set_reminder", """{"type":"object","properties":{"action":{"type":"string"}},"required":["action"]}"""))
        val publicado = json(soloRecordatorios).map {
            it.asJsonObject.getAsJsonObject("function").get("name").asString
        }
        assertEquals("sin la skill no hay mano que ofrecer: $publicado", listOf("set_reminder"), publicado)
    }

    @Test
    fun `una pista para un parametro que la skill no declara se ignora`() {
        val sinState = """{"type":"object","properties":{"feature":{"type":"string"}},"required":["feature"]}"""
        val properties = params(listOf(FakeSkill("control_device_hardware", sinState)), "control_device_hardware")
            .getAsJsonObject("properties")
        assertEquals("no se inventan parámetros: $properties", setOf("feature"), properties.keySet())
    }

    @Test
    fun `un schema ilegible no tumba el prompt`() {
        val f = function(listOf(FakeSkill("web_search", "{ esto no es json")), "web_search")!!
        assertEquals("la herramienta sigue publicada con forma vacía", "object", f.getAsJsonObject("parameters").get("type").asString)
        assertTrue(f.getAsJsonObject("parameters").getAsJsonObject("properties").entrySet().isEmpty())
    }
}
