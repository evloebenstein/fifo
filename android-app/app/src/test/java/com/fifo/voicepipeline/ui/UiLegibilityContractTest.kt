package com.fifo.voicepipeline.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Prueba de contrato de legibilidad del texto (issue #33).
 *
 * Reglas que fija sobre las pantallas propias de Fifo (actividades, onboarding,
 * perfil y barra de navegación inferior):
 * - ningún `Text` fija su tamaño con `fontSize = …sp` ni con `lineHeight = …sp`:
 *   el tamaño y el interlineado vienen de `MaterialTheme.typography`;
 * - ningún `Text` se queda sin `style` explícito (sin estilo, Compose hereda 14sp,
 *   que es justamente la deuda que esta tarea cierra);
 * - `labelSmall` (14sp) no se usa en esas pantallas: es el agujero que permitiría
 *   volver a texto ilegible con "token";
 * - `FifoColors.LightTextMuted` (#94A3B8, 2.5:1 sobre blanco) no pinta texto: solo
 *   iconos decorativos;
 * - la pestaña de actividades no usa el ícono de nota musical.
 *
 * Escanea el fuente, no el binario: la alternativa (componer la UI en un test de
 * Robolectric) no corre en la suite unitaria y no daría señal sin un dispositivo.
 * `FifoTypeScaleTest` es la prueba hermana que fija la escala del tema.
 */
class UiLegibilityContractTest {

    private val screenSources = listOf(
        "ui/screens/ActivitiesScreen.kt",
        "ui/screens/OnboardingScreen.kt",
        "ui/screens/ProfileScreen.kt",
        "ui/components/FifoBottomNav.kt",
    )

    /** Roles de [com.fifo.voicepipeline.ui.theme.FifoTypography] usados en estas pantallas. */
    private val allowedRoles = setOf(
        "displayLarge", "displayMedium", "displaySmall",
        "headlineLarge", "headlineMedium", "headlineSmall",
        "titleLarge", "titleMedium", "titleSmall",
        "bodyLarge", "bodyMedium", "bodySmall",
        "labelLarge", "labelMedium",
    )

    @Test
    fun touchedScreensDoNotSetInlineFontSizes() {
        for (path in screenSources) {
            val src = stripCommentsAndStrings(readSource(path))
            for (prop in listOf("fontSize", "lineHeight")) {
                val hits = Regex("$prop\\s*=").findAll(src).map { it.value }.toList()
                assertTrue(
                    "$path fija tamaño de letra en el propio Text ($prop: ${hits.size} veces). " +
                        "Usa style = MaterialTheme.typography.<rol>; la escala vive en ui/theme/Type.kt.",
                    hits.isEmpty(),
                )
            }
        }
    }

    @Test
    fun everyTextDeclaresAnExplicitStyle() {
        for (path in screenSources) {
            val src = stripCommentsAndStrings(readSource(path))
            val missing = TextCallScanner.callsWithoutStyle(src)
            assertTrue(
                "$path tiene ${missing.size} llamada(s) a Text sin style explícito " +
                    "(heredan 14sp de Material): ${missing.joinToString("; ") { "línea ${it.line}: ${it.snippet}" }}. " +
                    "Cada Text de estas pantallas declara su rol tipográfico.",
                missing.isEmpty(),
            )
        }
    }

    @Test
    fun touchedScreensDoNotUseThe14spLabelRole() {
        for (path in screenSources) {
            val src = stripCommentsAndStrings(readSource(path))
            val hits = Regex("typography\\.labelSmall").findAll(src).toList()
            assertTrue(
                "$path usa labelSmall (${hits.size} veces), el rol de 14sp reservado a microcopy " +
                    "no esencial y fuera de la barra de legibilidad de esta tarea (≥16sp).",
                hits.isEmpty(),
            )
        }
    }

    @Test
    fun everyTypographyRoleExistsInTheTheme() {
        for (path in screenSources) {
            val src = stripCommentsAndStrings(readSource(path))
            val used = Regex("MaterialTheme\\.typography\\.([A-Za-z]+)").findAll(src)
                .map { it.groupValues[1] }.toSet()
            val unknown = used - allowedRoles
            assertTrue(
                "$path referencia roles tipográficos inexistentes o fuera de la barra: $unknown. " +
                    "Válidos: ${allowedRoles.sorted()}",
                unknown.isEmpty(),
            )
            assertTrue("$path no usa ningún rol tipográfico", used.isNotEmpty())
        }
    }

    @Test
    fun mutedColorIsNeverUsedForText() {
        for (path in screenSources) {
            val src = stripCommentsAndStrings(readSource(path))
            val offenders = TextCallScanner.textCalls(src).filter {
                it.body.contains("FifoColors.LightTextMuted")
            }
            assertTrue(
                "$path pinta texto con FifoColors.LightTextMuted (2.5:1 sobre blanco, falla WCAG AA): " +
                    "use SlateStrong o LightTextSecondary. Texto afectado: " +
                    offenders.joinToString("; ") { "línea ${it.line}" },
                offenders.isEmpty(),
            )
        }
    }

    @Test
    fun activitiesTabDoesNotUseTheMusicNoteIcon() {
        val src = readSource("ui/components/FifoBottomNav.kt")
        val activitiesLine = src.lines().firstOrNull { it.contains("ACTIVITIES(") }
        assertTrue("FifoBottomNav perdió la pestaña ACTIVITIES", activitiesLine != null)
        assertFalse(
            "La pestaña de actividades usa MusicNote: los encuentros no son música. " +
                "Ícono actual: ${activitiesLine?.trim()}",
            activitiesLine!!.contains("MusicNote"),
        )
        assertTrue(
            "La pestaña de actividades debería señalar un encuentro (Event/CalendarToday): " +
                activitiesLine.trim(),
            activitiesLine.contains("Event") || activitiesLine.contains("Calendar"),
        )
    }

    @Test
    fun bottomNavTabLabelsAreShortEnoughFor16sp() {
        val src = readSource("ui/components/FifoBottomNav.kt")
        val titles = Regex("""^\s*[A-Z_]+\("([^"]+)",""", RegexOption.MULTILINE).findAll(src)
            .map { it.groupValues[1] }.toList()
        assertEquals("La barra inferior tiene 4 pestañas", 4, titles.size)
        val long = titles.filter { it.length > 12 }
        assertTrue(
            "Etiquetas de la barra inferior demasiado largas para 16sp en 360dp: $long",
            long.isEmpty(),
        )
    }

    // ── utilidades de lectura ────────────────────────────────────────────

    /**
     * Localiza el fuente desde el directorio de trabajo de Gradle subiendo hasta
     * encontrar `src/main/java/...` (funciona con `app/` y con `android-app/`).
     */
    private fun readSource(relative: String): String {
        val tail = "src/main/java/com/fifo/voicepipeline/$relative"
        val override: String? = System.getProperty("fifo.source.root") ?: System.getenv("FIFO_SOURCE_ROOT")
        val workingDir: String = System.getProperty("user.dir") ?: "."
        val roots = buildList {
            if (override != null) add(File(override))
            var dir: File? = File(workingDir).absoluteFile
            while (dir != null) {
                add(File(dir, tail))
                dir = dir.parentFile
            }
        }
        val file = roots.firstOrNull { it.isFile }
            ?: throw IllegalStateException(
                "No se encontró $tail desde ${System.getProperty("user.dir")}. " +
                    "La prueba de contrato necesita el fuente de la app; fija -Dbfifo.source.root o " +
                    "FIFO_SOURCE_ROOT si el módulo se evalúa desde otro directorio.",
            )
        return file.readText()
    }

    /** Quita comentarios y cadenas para que el escaneo no se confunda con texto narrado. */
    private fun stripCommentsAndStrings(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        var inLineComment = false
        var inBlockComment = false
        var inString = false
        var inChar = false
        while (i < src.length) {
            val c = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else ' '
            when {
                inLineComment -> if (c == '\n') { inLineComment = false; out.append(c) }
                inBlockComment -> if (c == '*' && next == '/') { inBlockComment = false; i++ }
                inString -> {
                    if (c == '\\') i++ else if (c == '"') inString = false
                }
                inChar -> {
                    if (c == '\\') i++ else if (c == '\'') inChar = false
                }
                c == '/' && next == '/' -> inLineComment = true
                c == '/' && next == '*' -> inBlockComment = true
                c == '"' -> inString = true
                c == '\'' -> inChar = true
                else -> out.append(c)
            }
            i++
        }
        return out.toString()
    }

    /** Llamadas a `Text(` con su bloque emparejado, sobre fuente ya saneado. */
    private object TextCallScanner {
        data class Call(val line: Int, val snippet: String, val body: String)

        fun textCalls(src: String): List<Call> {
            val calls = mutableListOf<Call>()
            var i = 0
            while (i < src.length) {
                val idx = src.indexOf("Text(", i)
                if (idx < 0) break
                // descarta nombres largos tipo "RichText(" o "SpeechText("
                val prev = if (idx == 0) ' ' else src[idx - 1]
                if (prev.isLetterOrDigit() || prev == '_') { i = idx + 5; continue }
                var depth = 0
                var end = idx + 4
                while (end < src.length) {
                    when (src[end]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) break
                        }
                    }
                    end++
                }
                val body = src.substring(idx, minOf(end + 1, src.length))
                calls += Call(
                    line = src.substring(0, idx).count { it == '\n' } + 1,
                    snippet = body.replace(Regex("\\s+"), " ").take(70),
                    body = body,
                )
                i = end + 1
            }
            return calls
        }

        fun callsWithoutStyle(src: String): List<Call> =
            textCalls(src).filter { !it.body.contains("style = MaterialTheme.typography.") }
    }
}
