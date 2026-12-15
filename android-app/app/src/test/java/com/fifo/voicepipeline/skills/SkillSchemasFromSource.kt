package com.fifo.voicepipeline.skills

import java.io.File

/**
 * Skills reconstruidas desde el fuente de producción, para probar el catálogo sin Android.
 *
 * Las skills reales piden `Context` y este módulo no tiene Robolectric ni Mockito, así que la
 * única forma de ejercitar [GroqToolCatalog.getCompactToolsJson] con las herramientas de verdad
 * es leer sus literales: `override val name` y `parameterSchemaJson`. Si uno de los dos no está
 * literal en el archivo, la lista se queda corta y las guardas lo reportan en vez de pasar en
 * blanco.
 */
object SkillSchemasFromSource {

    /** Skill de juguete: solo lleva lo que el catálogo lee. */
    class SourceSkill(
        override val name: String,
        override val description: String,
        override val parameterSchemaJson: String,
    ) : FifoSkill {
        override suspend fun execute(args: Map<String, Any?>): SkillResult =
            SkillResult(success = true, spokenFeedback = "")
    }

    private val tail = "src/main/java/com/fifo/voicepipeline"

    private fun root(): File {
        val override = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        val start = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val candidates = buildList {
            if (override != null) add(File(override, tail))
            var current = start
            while (true) {
                add(File(current, tail))
                current = current.parentFile ?: break
            }
        }
        return candidates.firstOrNull { it.isDirectory }
            ?: throw IllegalStateException("No se encontró $tail desde ${start.path}. Fija -Dfifo.source.root o FIFO_SOURCE_ROOT.")
    }

    fun skillDir(): File = File(root(), "skills")

    fun sourceOf(relative: String): String = File(root(), relative).readText()

    /** Nombre, schema y argumentos leídos literalmente de cada archivo de skill. */
    data class Declared(
        val file: String,
        val name: String,
        val schemaJson: String,
        val argsRead: Set<String>,
        val registered: Boolean,
    )

    private val nameRegex = Regex("""override val name\s*(?::\s*String)?\s*=\s*"([a-z_]+)"""")
    private val schemaRegex =
        Regex("""parameterSchemaJson[^=]*=\s*""" + "\"\"\"" + """(.*?)""" + "\"\"\"", RegexOption.DOT_MATCHES_ALL)
    private val argsRegex = Regex("""args\["([a-z_]+)"\]""")
    private val registerRegex = Regex("""registerSkill\(\s*([A-Za-z0-9_]+)""")

    private fun registeredClasses(): Set<String> =
        registerRegex.findAll(sourceOf("skills/FifoSkillRegistry.kt")).map { it.groupValues[1] }.toSet()

    fun declared(): List<Declared> {
        val files = skillDir().listFiles { f: File -> f.extension == "kt" }?.toList() ?: emptyList()
        val registered = registeredClasses()
        return files.mapNotNull { file ->
            val text = file.readText()
            val name = nameRegex.find(text)?.groupValues?.get(1) ?: return@mapNotNull null
            val schema = schemaRegex.find(text)?.groupValues?.get(1) ?: return@mapNotNull null
            if (schema.contains("\${")) return@mapNotNull null
            Declared(
                file = file.name,
                name = name,
                schemaJson = schema.trim(),
                argsRead = argsRegex.findAll(text).map { it.groupValues[1] }.toSet(),
                registered = file.nameWithoutExtension in registered,
            )
        }
    }

    fun skills(): List<FifoSkill> =
        declared().map { SourceSkill(it.name, "descripción de prueba de ${it.name}", it.schemaJson) }
}
