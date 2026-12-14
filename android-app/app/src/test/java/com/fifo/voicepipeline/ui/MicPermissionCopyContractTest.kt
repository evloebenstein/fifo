package com.fifo.voicepipeline.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guardia de forma del fuente para el texto del permiso de micrófono (issue #36).
 *
 * El problema que cierra no es de runtime: es que la misma instrucción estuviera escrita
 * a mano en tres superficies con tres redacciones distintas (`Permitir siempre` aparecía
 * 9 veces en 3 archivos). Para un adulto mayor eso son tres instrucciones diferentes.
 *
 * Esta prueba **lee el fuente como texto y compara su forma**; no compone la UI ni
 * comprueba lo que ve el usuario. Para eso hace falta un dispositivo: aquí se verifica
 * que exista una sola definición de la frase y que las superficies la referencien, de
 * modo que una segunda copia literal vuelve a fallar el build.
 *
 * Escanea TODOS los `.kt` de `ui/`, incluidos los que se creen después, para que nadie
 * pueda introducir la copia en un archivo nuevo.
 */
class MicPermissionCopyContractTest {

    /** Frase cuyo único dueño debe ser [com.fifo.voicepipeline.ui.copy.FifoMicPermissionCopy]. */
    private val instructionPhrase = "Permitir siempre"

    /** Único sitio donde la frase puede escribirse literalmente. */
    private val sharedFile = "copy/FifoMicPermissionCopy.kt"

    /** Superficies que deben consumir la definición compartida, no redactarla. */
    private val consumerFiles = listOf(
        "screens/OnboardingScreen.kt",
        "screens/ProfileScreen.kt",
    )

    @Test
    fun permissionInstructionIsLiteralOnlyInTheSharedDefinition() {
        val offenders = uiSources().filter { (rel, _) -> rel != sharedFile }.mapNotNull { (rel, raw) ->
            val code = stripCommentsKeepStrings(raw)
            val hits = code occurrencesOf instructionPhrase
            if (hits == 0) null else rel to hits
        }
        assertTrue(
            "La instrucción \"$instructionPhrase\" vuelve a estar escrita a mano fuera de " +
                "ui/$sharedFile: ${offenders.joinToString(", ") { "${it.first} (${it.second})" }}. " +
                "Referencia FifoMicPermissionCopy.INSTRUCTION / PERMIT_ALWAYS en lugar de " +
                "redactarla otra vez: tres copias con palabras distintas son tres instrucciones " +
                "distintas para una persona mayor. (Guarda de forma del fuente, no de runtime.)",
            offenders.isEmpty(),
        )
    }

    @Test
    fun sharedDefinitionStatesTheLiteralExactlyOnce() {
        val code = stripCommentsKeepStrings(readSource(sharedFile))
        assertEquals(
            "ui/$sharedFile debe declarar \"$instructionPhrase\" una sola vez; el resto de " +
                "las frases del objeto la componen por referencia.",
            1,
            code occurrencesOf instructionPhrase,
        )
        assertTrue(
            "ui/$sharedFile debe exponer la constante PERMIT_ALWAYS para que las superficies " +
                "la reutilicen.",
            code.contains("PERMIT_ALWAYS"),
        )
    }

    @Test
    fun surfacesConsumeTheSharedCopy() {
        for (rel in consumerFiles) {
            val code = stripCommentsKeepStrings(readSource(rel))
            assertTrue(
                "$rel debería renderizar el permiso de micrófono con el texto compartido " +
                    "(FifoMicPermissionCopy), no con una redacción propia.",
                code.contains("FifoMicPermissionCopy."),
            )
        }
    }

    /**
     * El diálogo de guía de micrófono repetía el onboarding con otras palabras y añadía una
     * superficie de decisión más. Se borró; esto evita que vuelva como componente o montaje.
     */
    @Test
    fun backgroundMicGuideDialogIsGone() {
        val mentions = uiSources().filter { (_, code) ->
            stripCommentsKeepStrings(code).contains("BackgroundMicGuideDialog")
        }.map { it.first }
        assertFalse(
            "BackgroundMicGuideDialog reaparece en $mentions: la guía del micrófono vive en " +
                "el onboarding y la fila de Perfil llama directo a Ajustes (issue #36).",
            mentions.isNotEmpty(),
        )
    }

    // ── utilidades de lectura ────────────────────────────────────────────

    /** Todos los `.kt` de `ui/` como (ruta relativa, contenido), incluidos los nuevos. */
    private fun uiSources(): List<Pair<String, String>> {
        val root = uiDir()
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.map {
            it.relativeTo(root).path.replace(File.separatorChar, '/') to it.readText()
        }.toList().sortedBy { it.first }
    }

    private fun uiDir(): File {
        val tail = "src/main/java/com/fifo/voicepipeline/ui"
        val override: String? = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        val workingDir: String = System.getProperty("user.dir") ?: "."
        val candidates = buildList {
            if (override != null) add(File(override, tail))
            var dir: File? = File(workingDir).absoluteFile
            while (dir != null) {
                add(File(dir, tail))
                dir = dir.parentFile
            }
        }
        return candidates.firstOrNull { it.isDirectory } ?: throw IllegalStateException(
            "No se encontró $tail desde $workingDir. Esta prueba de contrato necesita el " +
                "fuente de la app; fija -Dbfifo.source.root o FIFO_SOURCE_ROOT si el módulo " +
                "se evalúa desde otro directorio.",
        )
    }

    private fun readSource(relative: String): String {
        val file = File(uiDir(), relative)
        assertTrue("Falta ui/$relative, que esta prueba da por existente.", file.isFile)
        return file.readText()
    }

    /**
     * Quita comentarios y conserva las cadenas: lo que se cuenta es lo que se renderiza,
     * no lo que el fuente explica. Los KDoc que mencionan la frase no cuentan como copia.
     */
    private fun stripCommentsKeepStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        var inLine = false
        var blockDepth = 0
        while (i < src.length) {
            val c = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else ' '
            val two = if (i + 2 < src.length) src.substring(i, i + 3) else ""
            when {
                blockDepth > 0 -> when {
                    c == '/' && next == '*' -> { blockDepth++; i++ }
                    c == '*' && next == '/' -> { blockDepth--; i++ }
                }
                inLine -> if (c == '\n') { inLine = false; out.append(c) }
                // cadena cruda: se conserva entera
                two == "\"\"\"" -> {
                    out.append(two)
                    i += 3
                    val end = src.indexOf("\"\"\"", i)
                    if (end < 0) { out.append(src.substring(i)); i = src.length }
                    else { out.append(src, i, end + 3); i = end + 3 }
                }
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < src.length && src[i] != '"') {
                        if (src[i] == '\\' && i + 1 < src.length) { out.append(src[i]); i++ }
                        out.append(src[i]); i++
                    }
                    if (i < src.length) out.append('"')
                }
                c == '\'' && !(src.getOrNull(i - 1)?.isLetterOrDigit() == true) -> out.append(c)
                c == '/' && next == '/' -> inLine = true
                c == '/' && next == '*' -> blockDepth = 1
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    private infix fun String.occurrencesOf(needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var from = 0
        while (true) {
            val idx = indexOf(needle, from)
            if (idx < 0) return count
            count++
            from = idx + needle.length
        }
    }
}
