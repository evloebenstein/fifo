package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Paridad entre el catálogo de herramientas y las manos reales (#46 3c).
 *
 * El prompt se arma con [GroqToolCatalog.getCompactToolsJson]
 * (`GroqDialogClient.kt:255`), así que lo que este catálogo declara es literalmente
 * lo que el modelo obedece. Cuando un nombre o un parámetro diverge de la skill, la
 * invocación no falla en voz alta: la skill toma su default y Fifo hace otra cosa.
 * Medido sobre `b26e073`: `control_device_hardware` publicaba `action`/`level` mientras
 * `PhoneDeviceControlSkill.kt:56` lee `feature`/`state` con default `"time"`, o sea que
 * «está oscuro» terminaba en la hora del teléfono; y `manage_reminders`,
 * `manage_calendar_events` y `send_sms_message` no correspondían a ninguna skill.
 *
 * Qué prueba y hasta dónde:
 * - Del lado del catálogo lee el **JSON real** que se manda a Groq, no una copia del fuente.
 * - Del lado de la skill recorre el fuente buscando `override val name` y las lecturas
 *   literales `args["…"]`. No instancia las skills: necesitan `Context`, y este módulo no
 *   tiene Robolectric ni Mockito. Por eso prueba **nombres**, no comportamiento: si alguien
 *   renombra un parámetro en la skill y deja el catálogo igual, la guarda revienta; si lee
 *   el argumento por una vía no literal, esta guarda no lo ve.
 */
class GroqToolCatalogParityTest {

    private val toolsJson = JsonParser.parseString(GroqToolCatalog().getCompactToolsJson()).asJsonArray

    private fun tool(name: String) = toolsJson.firstOrNull {
        it.asJsonObject.getAsJsonObject("function").get("name").asString == name
    }?.asJsonObject?.getAsJsonObject("function")

    /** Nombres reales que el registro puede ejecutar, con los argumentos que cada skill lee. */
    private val skills: Map<String, Set<String>> by lazy {
        skillSources().mapNotNull { file ->
            val text = file.readText()
            val name = Regex("""override val name\s*:\s*String\s*=\s*"([a-z_]+)"""").find(text)?.groupValues?.get(1)
                ?: Regex("""override val name\s*=\s*"([a-z_]+)"""").find(text)?.groupValues?.get(1)
                ?: return@mapNotNull null
            name to Regex("""args\["([a-z_]+)"\]""").findAll(text).map { it.groupValues[1] }.toSet()
        }.toMap()
    }

    private fun advertisedNames() = toolsJson.map {
        it.asJsonObject.getAsJsonObject("function").get("name").asString
    }

    private fun advertisedProps(name: String): Set<String> =
        tool(name)?.getAsJsonObject("parameters")?.getAsJsonObject("properties")?.keySet() ?: emptySet()

    private fun advertisedRequired(name: String): Set<String> =
        tool(name)?.getAsJsonObject("parameters")?.get("required")?.asJsonArray
            ?.map { it.asString }?.toSet() ?: emptySet()

    @Test
    fun `toda herramienta publicada existe como skill`() {
        val inventadas = advertisedNames().filter { it !in skills }
        assertTrue(
            "El catálogo publica herramientas que nadie registró: $inventadas. El modelo las llama, " +
                "`FifoSkillRegistry.executeSkill` no las encuentra y Fifo locuta un fallo enlatado. " +
                "Renombra al nombre real de la skill o quita la entrada.",
            inventadas.isEmpty(),
        )
    }

    @Test
    fun `todo parametro publicado lo lee su skill`() {
        val huerfanos = advertisedNames().flatMap { name ->
            val leidos = skills[name] ?: return@flatMap emptyList()
            advertisedProps(name).filter { it !in leidos }.map { "$name.$it (la skill lee ${leidos.sorted()})" }
        }
        assertTrue(
            "Parámetros que el modelo enviaría y la skill descarta: $huerfanos. Un nombre equivocado no " +
                "hace fallar la llamada: la skill cae a su default y Fifo ejecuta otra cosa.",
            huerfanos.isEmpty(),
        )
    }

    @Test
    fun `todo required esta declarado como propiedad`() {
        val roto = advertisedNames().flatMap { name ->
            (advertisedRequired(name) - advertisedProps(name)).map { "$name.required=$it" }
        }
        assertTrue("Entradas `required` que no están en properties: $roto", roto.isEmpty())
    }

    @Test
    fun `la linterna se anuncia con los nombres que la skill lee`() {
        val props = advertisedProps("control_device_hardware")
        assertEquals("control_device_hardware debe publicar feature y state", setOf("feature", "state"), props)
        val desc = tool("control_device_hardware")!!.get("description").asString
        assertTrue(
            "La descripción debe dejar claro que la única luz de Fifo es la linterna del teléfono: $desc",
            desc.contains("linterna") && desc.contains("única luz"),
        )
    }

    @Test
    fun `Fifo no promete un SMS que no puede mandar`() {
        val catalogo = GroqToolCatalog().getCompactToolsJson()
        val prompt = sourceOf("network/GroqDialogClient.kt")
        assertFalse("El catálogo volvió a publicar SMS: $catalogo", catalogo.contains("sms", ignoreCase = true))
        assertFalse("El prompt volvió a ofrecer SMS", prompt.contains("SMS"))
        val sinMano = skillSources().none { it.readText().contains("SmsManager") }
        assertTrue(
            "Si aparece un SmsManager real, esta guarda hay que reemplazarla por la herramienta que lo use; " +
                "mientras no exista, anunciar SMS hace que Fifo prometa un envío imposible.",
            sinMano,
        )
    }

    // ── lectura de fuentes ─────────────────────────────────────────────────

    private fun skillSources(): List<File> {
        val dir = File(sourceRoot(), "skills")
        assertTrue("No hay fuentes de skills en ${dir.path}: la paridad no se puede medir.", dir.isDirectory)
        return dir.listFiles { f: File -> f.extension == "kt" }?.toList() ?: emptyList()
    }

    private fun sourceOf(relative: String): String = File(sourceRoot(), relative).readText()

    private fun sourceRoot(): File {
        val tail = "src/main/java/com/fifo/voicepipeline"
        val override = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        val workingDir = System.getProperty("user.dir") ?: "."
        val candidates = buildList {
            if (override != null) add(File(override, tail))
            var dir: File? = File(workingDir).absoluteFile
            while (dir != null) {
                add(File(dir, tail))
                dir = dir.parentFile
            }
        }
        return candidates.firstOrNull { it.isDirectory } ?: throw IllegalStateException(
            "No se encontró $tail desde $workingDir. Fija -Dfifo.source.root o FIFO_SOURCE_ROOT.",
        )
    }
}
