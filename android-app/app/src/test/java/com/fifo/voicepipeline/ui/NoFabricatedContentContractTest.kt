package com.fifo.voicepipeline.ui

import com.fifo.voicepipeline.data.model.CommunityActivityItem
import com.fifo.voicepipeline.data.modules.CommunityModule
import com.fifo.voicepipeline.data.modules.InMemoryCommunityStorageAdapter
import com.fifo.voicepipeline.data.modules.NoopCommunityRemote
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contrato "nada inventado" (issue #24).
 *
 * Dos capas, cada una honesta sobre lo que puede probar:
 *
 * 1. **Guardas de forma del fuente.** Leen el `.kt` y buscan los patrones que
 *    esta tarea borró: el sembrado de actividades, los cupos y las distancias
 *    escritos como literal, el interruptor nocturno sin cable y el toast que
 *    afirmaba una entrega inexistente. No ejecutan la app: solo impiden que el
 *    contenido inventado vuelva sin que nadie lo note. Son la misma técnica que
 *    `UiLegibilityContractTest`.
 * 2. **Pruebas de comportamiento.** Construyen `CommunityModule` sobre un
 *    almacén vacío o con filas reales y miran el estado que la pantalla lee.
 *    Estas sí demuestran que «Comunidad (N)» cuenta filas que existen y que
 *    crear un encuentro no publica cupos ni cercanía calculados por nadie.
 *
 * La valla de forma no sustituye a la de comportamiento: si alguien mueve el
 * literal a otra pantalla, la guarda 1 no lo ve; las de comunidad y de crear
 * actividades sí siguen cubriendo el hecho.
 */
class NoFabricatedContentContractTest {

    /** Las cuatro actividades que Fifo fabricaba: nadie las creó. */
    private val fabricatedIds = setOf("act_fifo_01", "act_comm_02", "act_user_03", "act_comp_04")

    // ── 1. guardas de forma ─────────────────────────────────────────────

    @Test
    fun `UserSession no vuelve a llamar a un sembrado de comunidad`() {
        val hits = codeLines("data/session/UserSession.kt")
            .filter { it.contains(Regex("seedDefault\\w*")) }
        assertTrue(
            "UserSession vuelve a sembrar contenido de comunidad: $hits. " +
                "Las actividades de alguien que no está en ningún grupo no se inventan (issue #24).",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no vuelve a definir un sembrado`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("fun\\s+seedDefault\\w*")) }
        assertTrue(
            "CommunityActivityDao redefinió una función de sembrado: $hits. " +
                "El DAO solo lee y escribe lo que la persona o el backend crean.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no escribe cupos como literal`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("\"Quedan\\s+\\d+\\s+cupos\"")) }
        assertTrue(
            "CommunityActivityDao fija un conteo de cupos en una literal: $hits. " +
                "La única frase de cupos permitida es la que formatea `remaining` desde la columna " +
                "del cursor (\"Quedan \$remaining cupos\"), que sí tiene origen real.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityActivityDao no escribe distancias como literal`() {
        val hits = codeLines("data/local/CommunityActivityDao.kt")
            .filter { it.contains(Regex("\"A\\s+\\d+(\\.\\d+)?\\s*(km|m)\"")) }
        assertTrue(
            "CommunityActivityDao inventa una distancia: $hits. " +
                "Un `A 450 m` sin columna real de distancia le dice a una persona mayor que tiene " +
                "el encuentro a la vuelta de la casa cuando nadie lo midió.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `CommunityModule no vuelve a restar cupos al crear`() {
        val hits = codeLines("data/modules/CommunityModule.kt")
            .filter { it.contains(Regex("spotsMax\\s*-\\s*1")) }
        assertTrue(
            "CommunityModule vuelve a deducir cupos por resta al crear ($hits). " +
                "Al crear no se sabe quién más asiste: se publica `spotsMax` y `spotsTaken`, no una " +
                "cantidad inventada. El alta real de inscritos llega por `toggleJoinActivity`.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `FriendsScreen no afirma que Fifo entrego un saludo`() {
        val hits = codeLines("ui/screens/FriendsScreen.kt")
            .filter { it.contains("envió tu saludo") }
        assertTrue(
            "FriendsScreen vuelve a prometer una entrega que no ocurre: $hits. " +
                "No hay ningún envío de saludo en la app ni en el backend; afirmarlo es mentirle " +
                "a la persona usuaria (issue #24).",
            hits.isEmpty(),
        )
    }

    @Test
    fun `ProfileScreen no revive el interruptor de silencio nocturno sin cable`() {
        val hits = codeLines("ui/screens/ProfileScreen.kt")
            .filter { it.contains("nightQuietHours") }
        assertTrue(
            "ProfileScreen volvió a declarar nightQuietHours: $hits. " +
                "El estado no llegaba al pipeline ni a `UtterancePolicy`, así que el interruptor " +
                "prometía un silencio que Fifo no guarda. O se cablea de verdad o no aparece.",
            hits.isEmpty(),
        )
    }

    @Test
    fun `VoiceIntentRouter no vuelve a decidir telefonia con palabras propias`() {
        val router = codeLines("skills/VoiceIntentRouter.kt")
        val vocabulary = router.filter { it.contains(Regex("\"[^\"]*llamada")) }
        assertTrue(
            "El router volvió a decidir con su propio vocabulario de llamadas: $vocabulary. " +
                "`UtterancePolicy.classifyCallAction` es la única autoridad (ADR-0042) y exige " +
                "invocación; una segunda lista puede contestar o colgar sin que nadie llamara a Fifo.",
            vocabulary.isEmpty(),
        )
        // La delegación es un solo sitio: tres acciones mapeadas, no tres ramas independientes.
        val dispatch = router.filter { it.contains("manage_phone_call") }
        assertEquals(
            "Se multiplicó el despacho de telefonía en el router (${dispatch.size}): $dispatch",
            3,
            dispatch.size,
        )

        // El bloque de despacho no puede contener ninguna prueba sobre el texto: si aparece
        // una, volvió a haber una segunda autoridad aunque use el nombre de la inyectada.
        val start = router.indexOfFirst { it.contains("callAction(text)") }
        assertTrue("El router dejó de consultar la clasificación inyectada en `callAction(text)`.", start >= 0)
        var depth = 0
        val block = ArrayList<String>()
        for (line in router.drop(start)) {
            block += line
            depth += line.count { it == '{' } - line.count { it == '}' }
            if (block.size > 1 && depth <= 0) break
        }
        val lexical = block.filter { it.contains("text.contains(") || it.contains("text in ") }
        assertTrue(
            "El despacho de llamadas volvió a matcher palabras: $lexical. La decisión entra " +
                "ya clasificada; acá solo se mapea `CallAction` a argumentos.",
            lexical.isEmpty(),
        )
        // Y los tres despachos son los del bloque: una regla léxica en otra rama no puede
        // llegar a `manage_phone_call` aunque conserve el mismo nombre de skill.
        assertTrue(
            "Hay despacho de telefonía fuera del bloque delegado: ${(dispatch - block.toSet())}. " +
                "Eso es una segunda autoridad otra vez.",
            block.containsAll(dispatch),
        )

        // El grafo tiene que cablear la autoridad; si se cae el argumento, el parámetro por
        // defecto (`{ null }`) desactiva el fast-path de llamadas en silencio, sin prueba roja.
        val registry = codeLines("skills/FifoSkillRegistry.kt")
        val wiring = registry.filter { it.contains("callAction =") }
        assertEquals(
            "El router se construye sin delegar la clasificación de llamadas (${wiring.size}): $wiring",
            1,
            wiring.size,
        )
        assertTrue(
            "El registro ya no pasa el estado de llamada real a `classifyCallAction`: sin " +
                "`isRinging` desde el grafo, contestar durante el timbrado se confunde con " +
                "colgar una llamada activa.",
            registry.any { it.contains("isRinging") && it.contains("graph.telephony") },
        )
    }

    // ── 2. comportamiento ──────────────────────────────────────────────

    @Test
    fun `un usuario sin comunidad ve cero actividades, no cuatro`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)

        community.loadInitialData(USER_ID)

        assertEquals(
            "Sin filas reales el estado de comunidad debe estar vacío: " +
                storage.activities.map { it.id } + " vs " + community.communityActivities.value.map { it.id },
            0,
            community.communityActivities.value.size,
        )
    }

    @Test
    fun `el conteo de la pestaña es exactamente lo que trajo el almacen`() {
        val storage = InMemoryCommunityStorageAdapter()
        storage.activities += listOf(
            activity("act_backend_1"),
            activity("act_backend_2"),
        )
        val community = newCommunity(storage)

        community.loadInitialData(USER_ID)
        val ids = community.communityActivities.value.map { it.id }

        assertEquals(listOf("act_backend_1", "act_backend_2"), ids)
        assertFalse("Una actividad fabricada se coló en el conteo: $ids", ids.any { it in fabricatedIds })
    }

    @Test
    fun `crear por voz o desde la pantalla agrega exactamente una fila real`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)
        community.loadInitialData(USER_ID)

        val id = community.createActivity(
            title = "Caminata corta",
            description = "Treinta minutos a paso conversado",
            dateLabel = "Sábado 10:00",
            locationName = "Plaza Ñuñoa",
            organizerId = USER_ID,
            spotsMax = 8
        )

        community.loadInitialData(USER_ID)
        assertEquals(1, community.communityActivities.value.size)
        assertEquals(id, community.communityActivities.value.single().id)
    }

    @Test
    fun `crear una actividad no inventa cupos ni cercania`() {
        val storage = InMemoryCommunityStorageAdapter()
        val community = newCommunity(storage)

        community.createActivity(
            title = "Caminata corta",
            description = "Treinta minutos a paso conversado",
            dateLabel = "Sábado 10:00",
            locationName = "Plaza Ñuñoa",
            organizerId = USER_ID,
            spotsMax = 8
        )

        val created = community.communityActivities.value.single()

        // Lo que la persona sí declaró sigue intacto.
        assertEquals(8, created.spotsMax)
        // Nadie sabe aún cuántos van a asistir: no se afirma un número de cupos.
        assertFalse(
            "La actividad recién creada publica un conteo de cupos inventado: '${created.spotsLabel}'",
            created.spotsLabel.contains(Regex("\\d")),
        )
        // No existe ningún cálculo de distancia: no se promete cercanía.
        assertEquals(
            "La actividad recién creada afirma una distancia que nadie calculó: '${created.distanceLabel}'",
            "",
            created.distanceLabel,
        )
    }

    // ── utilidades ─────────────────────────────────────────────────────

    private fun newCommunity(storage: InMemoryCommunityStorageAdapter) = CommunityModule(
        storageAdapter = storage,
        remote = NoopCommunityRemote,
        scope = TestScope(UnconfinedTestDispatcher())
    )

    private fun activity(id: String) = CommunityActivityItem(
        id = id,
        title = "Huerto en la sede",
        description = "Cuidamos el huerto compartido",
        dateLabel = "Miércoles 11:00",
        locationName = "Sede vecinal",
        organizerName = "Junta de vecinos"
    )

    /**
     * Líneas de código del fuente, sin comentarios: un comentario que mencione
     * el patrón no debe activar la guarda, y un literal en el código sí.
     */
    private fun codeLines(relative: String): List<String> =
        readSource(relative).lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("/*") && !it.startsWith("*") }

    /**
     * Localiza el fuente subiendo desde el directorio de trabajo de Gradle hasta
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
                    "Esta prueba de contrato necesita el fuente de la app; fija " +
                    "-Dfifo.source.root o FIFO_SOURCE_ROOT si el módulo se evalúa desde otro directorio.",
            )
        return file.readText()
    }

    private companion object {
        const val USER_ID = "usr_carmen"
    }
}
