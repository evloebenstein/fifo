package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.data.model.UserProfileData
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.InMemoryMemoryStorageAdapter
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.modules.RelationalRemotePort
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.model.RelationalContact
import com.fifo.voicepipeline.network.ToolPayloadFilter
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Los recordatorios (#46 5c).
 *
 * `ReminderSkill` no necesita `Context`, así que esta prueba ejecuta `execute` completo
 * sobre módulos reales en memoria —el mismo montaje que `SendSmsSkillTest`—. Lo que fija:
 *
 * - el recordatorio que no existe devuelve su hecho con `spokenFeedback` vacío, y no se
 *   completa ni se borra nada;
 * - el título y la hora que faltan **no se inventan**: antes se guardaba «Recordatorio»
 *   «en un momento», una cita que la persona nunca dijo y que además se locutaba;
 * - el orden de resolución (id → título pendiente → título → primer pendiente) sigue igual,
 *   porque convertir el fallo en hecho no puede cambiar a quién se completa.
 */
class ReminderSkillTest {

    private lateinit var memory: EpisodicMemoryModule
    private lateinit var skill: ReminderSkill

    @Before
    fun setUp() {
        memory = EpisodicMemoryModule(InMemoryMemoryStorageAdapter())
        memory.loadUserData(USER_ID)
        val graph = RelationalGraphModule(
            memory = memory,
            database = { null },
            scope = TestScope(UnconfinedTestDispatcher()),
            userId = { USER_ID },
            remote = NoopRelationalRemote,
            nowIso = { "2026-12-19T12:00:00Z" },
        )
        skill = ReminderSkill(
            identity = UserIdentityModule(initialUser = UserProfileData(id = USER_ID)),
            memory = memory,
            relationalGraph = graph,
        )
    }

    @Test
    fun `completar un recordatorio que no existe devuelve el hecho`() = runTest {
        val result = skill.execute(mapOf("action" to "complete"))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("reminder_not_found", result.data["error"])
        assertEquals("complete", result.data["action"])
        assertTrue(memory.reminders.value.isEmpty())
    }

    @Test
    fun `eliminar un recordatorio que no existe devuelve el hecho`() = runTest {
        val existente = memory.addReminder(USER_ID, "Llamar a Carmen", "18:00")

        val result = skill.execute(mapOf("action" to "delete", "title" to "pastilla de la presión"))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("reminder_not_found", result.data["error"])
        assertEquals("delete", result.data["action"])
        assertEquals("pastilla de la presión", result.data["title"])
        assertEquals(
            "Un recordatorio que no coincide no se borra",
            listOf(existente.id),
            memory.reminders.value.map { it.id },
        )
    }

    @Test
    fun `borrar sin id ni titulo no borra el primero que encuentre`() = runTest {
        memory.addReminder(USER_ID, "Llamar a Carmen", "18:00")

        val result = skill.execute(mapOf("action" to "delete"))

        assertFalse(result.success)
        assertEquals("reminder_not_found", result.data["error"])
        assertEquals(1, memory.reminders.value.size)
    }

    @Test
    fun `el titulo que falta no se inventa`() = runTest {
        val result = skill.execute(mapOf("action" to "set", "time_str" to "20:00"))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_reminder_title", result.data["error"])
        assertTrue(
            "Sin asunto no se guarda un recordatorio llamado «Recordatorio»",
            memory.reminders.value.isEmpty(),
        )
    }

    @Test
    fun `la hora que falta no se inventa`() = runTest {
        val result = skill.execute(mapOf("action" to "set", "title" to "Tomar la pastilla"))

        assertFalse(result.success)
        assertEquals("", result.spokenFeedback)
        assertEquals("missing_reminder_time", result.data["error"])
        assertEquals("Tomar la pastilla", result.data["title"])
        assertTrue(
            "Sin hora no se guarda un recordatorio «en un momento»",
            memory.reminders.value.isEmpty(),
        )
    }

    @Test
    fun `el recordatorio guarda las palabras de la persona`() = runTest {
        val result = skill.execute(
            mapOf("action" to "set", "title" to "Tomar la pastilla", "time_str" to "20:00")
        )

        assertTrue(result.success)
        val guardado = memory.reminders.value.single()
        assertEquals("Tomar la pastilla", guardado.title)
        assertEquals("20:00", guardado.timeStr)
        assertEquals("Tomar la pastilla", result.data["title"])
        assertEquals("20:00", result.data["time"])
    }

    @Test
    fun `el id manda sobre el titulo al completar`() = runTest {
        val viejo = memory.addReminder(USER_ID, "Pastilla de la presión", "08:00")
        val nuevo = memory.addReminder(USER_ID, "Pastilla de la tarde", "20:00")

        val result = skill.execute(
            mapOf("action" to "complete", "reminder_id" to viejo.id, "title" to "pastilla")
        )

        assertTrue(result.success)
        assertTrue(memory.reminders.value.first { it.id == viejo.id }.isCompleted)
        assertFalse(memory.reminders.value.first { it.id == nuevo.id }.isCompleted)
    }

    @Test
    fun `sin id ni titulo se completa el primer pendiente`() = runTest {
        memory.addReminder(USER_ID, "Caminata", "10:00")
        val ultimo = memory.addReminder(USER_ID, "Llamar a Carmen", "18:00")

        val result = skill.execute(mapOf("action" to "complete"))

        assertTrue(result.success)
        assertEquals(ultimo.id, result.data["reminder_id"])
        assertTrue(memory.reminders.value.first { it.id == ultimo.id }.isCompleted)
    }

    @Test
    fun `un titulo sin pendiente busca el que ya esta completado`() = runTest {
        val item = memory.addReminder(USER_ID, "Pastilla", "08:00")
        memory.completeReminder(USER_ID, item.id)

        val result = skill.execute(mapOf("action" to "complete", "title" to "pastilla"))

        assertTrue(result.success)
        assertEquals(item.id, result.data["reminder_id"])
    }

    /**
     * El id que el catálogo publica como parámetro tiene que ser obtenible (#46 5e).
     *
     * `manage_reminders` acepta `reminder_id` y lo lee antes que el título, pero el listado
     * era el único sitio donde un id aparece y `reminders` estaba fuera del filtro: el modelo
     * recibía la frase enlatada y ningún id, así que la rama por id era inalcanzable desde él.
     * Esta prueba recorre el camino completo con el filtro real: listar → obtener el id →
     * completar por id.
     */
    @Test
    fun `el id del listado llega al modelo y sirve para completar`() = runTest {
        val pastilla = memory.addReminder(USER_ID, "Pastilla de la presión", "08:00")
        memory.addReminder(USER_ID, "Caminata", "10:00")

        val listado = ToolPayloadFilter.compact(skill.execute(mapOf("action" to "list")).data)
        assertTrue("el listado no llegó al modelo: $listado", listado.containsKey("reminders"))
        @Suppress("UNCHECKED_CAST")
        val pendientes = listado["reminders"] as List<Map<String, Any?>>
        assertEquals(2, pendientes.size)
        val id = pendientes.first { it["title"] == "Pastilla de la presión" }["id"]
        assertEquals(pastilla.id, id)

        val completado = skill.execute(mapOf("action" to "complete", "reminder_id" to id))
        assertTrue(completado.success)
        assertEquals(
            "el id del alta tampoco llega: el modelo no puede encadenar por id",
            pastilla.id,
            ToolPayloadFilter.compact(completado.data)["reminder_id"],
        )
        assertTrue(memory.reminders.value.first { it.id == pastilla.id }.isCompleted)
    }

    /**
     * El veredicto de la acción llega al modelo por el sobre real (#46 5f).
     *
     * `completed` y `deleted` estaban fuera del filtro: el modelo recibía `success = true`,
     * un id que no puede nombrar y la frase enlatada, así que lo más barato era repetirla.
     * Borrar tampoco mandaba el título, así que ni con la frase delante podía decir qué borró.
     */
    @Test
    fun `el veredicto de completar y borrar llega al modelo con su titulo`() = runTest {
        val pastilla = memory.addReminder(USER_ID, "Pastilla de la presión", "08:00")
        val caminata = memory.addReminder(USER_ID, "Caminata", "10:00")

        val completado = ToolPayloadFilter.toolPayload(
            skill.execute(mapOf("action" to "complete", "reminder_id" to pastilla.id))
        )
        @Suppress("UNCHECKED_CAST")
        val hechosCompletar = completado["data"] as Map<String, Any?>
        assertEquals(
            "el modelo no puede decir que quedó hecho: el veredicto no llegó: $hechosCompletar",
            true,
            hechosCompletar["completed"],
        )
        assertEquals("Pastilla de la presión", hechosCompletar["title"])

        val borrado = ToolPayloadFilter.toolPayload(
            skill.execute(mapOf("action" to "delete", "reminder_id" to caminata.id))
        )
        @Suppress("UNCHECKED_CAST")
        val hechosBorrar = borrado["data"] as Map<String, Any?>
        assertEquals("el veredicto de borrar no llegó: $hechosBorrar", true, hechosBorrar["deleted"])
        assertEquals(
            "sin el título el modelo sabe que borró algo pero no puede decir qué",
            "Caminata",
            hechosBorrar["title"],
        )
        assertEquals(
            "la frase de la habilidad tiene que viajar como respaldo, no como respuesta",
            "Recordatorio eliminado: Caminata.",
            borrado["fallback_phrase"],
        )
    }

    private object NoopRelationalRemote : RelationalRemotePort {
        override suspend fun postContact(userId: String, contact: RelationalContact) = Unit
        override suspend fun syncContacts(userId: String, contacts: List<RelationalContact>) = Unit
    }

    companion object {
        private const val USER_ID = "usr_carmen"
    }
}