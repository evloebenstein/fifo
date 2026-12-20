package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.data.contacts.ContactSourcePort
import com.fifo.voicepipeline.data.model.RelationalContact
import com.fifo.voicepipeline.data.model.SmsDestination
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.InMemoryMemoryStorageAdapter
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.modules.RelationalRemotePort
import com.fifo.voicepipeline.data.sms.SmsSendOutcome
import com.fifo.voicepipeline.data.sms.SmsSenderPort
import com.fifo.voicepipeline.network.ToolPayloadFilter
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * La mano del SMS (#46).
 *
 * `SendSmsSkill` no necesita `Context`, así que a diferencia de `PhoneCallDialTargetTest`
 * esta prueba sí ejecuta `execute` completo: el grafo relacional real (en memoria),
 * una libreta fija y un módem que registra el destino en vez de tocar Android.
 *
 * Lo que fija:
 * - sin consentimiento explícito no sale nada, ni se intenta el envío;
 * - el número dictado por la persona es el destino y manda sobre los demás;
 * - si nadie tiene número, **no hay último recurso**: no se manda al contacto de
 *   emergencia del perfil, porque un SMS le llegaría a otra persona de verdad;
 * - el fallo del módem y la falta de permiso viajan como payload con `spokenFeedback`
 *   vacío: quien redacta es el modelo (#46 4d);
 * - ese payload **sobrevive al filtro** que arma el mensaje de herramienta: antes el
 *   modelo recibía `data = {}` lo mismo si el mensaje salió que si faltó consentimiento
 *   (#46 5d).
 */
class SendSmsSkillTest {

    private lateinit var memory: EpisodicMemoryModule
    private lateinit var graph: RelationalGraphModule

    @Before
    fun setUp() {
        memory = EpisodicMemoryModule(InMemoryMemoryStorageAdapter())
        memory.loadUserData(USER_ID)
        graph = RelationalGraphModule(
            memory = memory,
            database = { null },
            scope = TestScope(UnconfinedTestDispatcher()),
            userId = { USER_ID },
            remote = NoopRelationalRemote,
            nowIso = { "2026-12-16T12:00:00Z" },
        )
        graph.ingestContacts(
            listOf(
                contact("ctc_hija_carmen", "Carmen Pérez", "+56911112222", "hija"),
                contact("ctc_doctor_salas", "Doctor Salas", "+56223334444", "doctor"),
            )
        )
    }

    private fun contact(id: String, name: String, phone: String, role: String) = RelationalContact(
        id = id,
        contactName = name,
        phoneNumber = phone,
        relationshipRole = role,
    )

    private fun skill(
        phonebook: List<RelationalContact> = emptyList(),
        outcome: SmsSendOutcome = SmsSendOutcome.SENT,
    ): Triple<SendSmsSkill, RecordingSmsSender, FixedContacts> {
        val sender = RecordingSmsSender(outcome)
        val contacts = FixedContacts(phonebook)
        return Triple(SendSmsSkill(graph, contacts, sender), sender, contacts)
    }

    private val consent = mapOf("has_explicit_consent" to true)

    @Test
    fun `sin consentimiento no se intenta ningún envío`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "Hola hija, llego tarde",
                "has_explicit_consent" to false,
            )
        )
        assertFalse("Un SMS sin consentimiento no es un éxito", result.success)
        assertEquals("consent_missing", result.data["error"])
        assertTrue("El módem no se toca sin consentimiento", sender.sent.isEmpty())
        assertEquals("", result.spokenFeedback)
    }

    @Test
    fun `el consentimiento es lo que la persona dijo, no lo que se supone`() {
        assertTrue(SendSmsSkill.hasExplicitConsent(consent))
        assertTrue(SendSmsSkill.hasExplicitConsent(mapOf("has_explicit_consent" to "true")))
        assertTrue(SendSmsSkill.hasExplicitConsent(mapOf("has_explicit_consent" to "TRUE")))
        assertFalse(SendSmsSkill.hasExplicitConsent(emptyMap()))
        assertFalse(SendSmsSkill.hasExplicitConsent(mapOf("has_explicit_consent" to false)))
        assertFalse(SendSmsSkill.hasExplicitConsent(mapOf("has_explicit_consent" to "no")))
    }

    @Test
    fun `el numero dictado es el destino y manda sobre el grafo`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "phone_number" to "+56987654321",
                "message" to "Estoy bien",
                "has_explicit_consent" to true,
            )
        )
        assertTrue("El SMS debió salir", result.success)
        assertEquals("+56987654321", sender.sent.single().first)
        assertEquals("+56987654321", result.data["destination_number"])
        assertEquals("Estoy bien", sender.sent.single().second)
    }

    @Test
    fun `el destino se busca en el grafo relacional`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "Te quiero",
                "has_explicit_consent" to true,
            )
        )
        assertTrue("El SMS debió salir", result.success)
        assertEquals("+56911112222", sender.sent.single().first)
    }

    @Test
    fun `la libreta resuelve lo que el grafo no tiene`() = runTest {
        val (skill, sender, _) = skill(phonebook = listOf(contact("ctc_mama", "Mama Elena", "+56955556666", "mamá")))
        val result = skill.execute(
            mapOf(
                "contact_name" to "mama",
                "message" to "Vengo temprano",
                "has_explicit_consent" to true,
            )
        )
        assertTrue("El SMS debió salir", result.success)
        assertEquals("+56955556666", sender.sent.single().first)
    }

    @Test
    fun `un numero ilegible no se marca y se cae a la busqueda por nombre`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "phone_number" to "no-es-un-numero",
                "message" to "Hola",
                "has_explicit_consent" to true,
            )
        )
        assertTrue("Un texto con letras no es un destino: la resolución sigue por nombre", result.success)
        assertEquals("+56911112222", sender.sent.single().first)
    }

    @Test
    fun `si nadie tiene número no se manda a nadie`() = runTest {
        val (skill, sender, contacts) = skill(phonebook = listOf(contact("ctc_mama", "Mama Elena", "+56955556666", "mamá")))
        val result = skill.execute(
            mapOf(
                "contact_name" to "vecino nunca visto",
                "message" to "Hola",
                "has_explicit_consent" to true,
            )
        )
        assertFalse(
            "Enviar a otro destino cuando no se encuentra a nadie es el hueco que esta guarda cierra: " +
                "un SMS le llegaría a una persona de verdad.",
            result.success,
        )
        assertEquals("destination_unresolved", result.data["error"])
        assertTrue("El módem no se toca sin destino", sender.sent.isEmpty())
        assertEquals("La libreta se leyó y no aportó a nadie", 1, contacts.reads)
        assertEquals("", result.spokenFeedback)
    }

    @Test
    fun `el mensaje vacío no se manda`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "   ",
                "has_explicit_consent" to true,
            )
        )
        assertEquals("message_missing", result.data["error"])
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `el fallo del módem viaja como payload y no como frase`() = runTest {
        val (skill, sender, _) = skill(outcome = SmsSendOutcome.FAILED)
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "Hola hija",
                "has_explicit_consent" to true,
            )
        )
        assertFalse(result.success)
        assertEquals("failed", result.data["error"])
        assertEquals("+56911112222", sender.sent.single().first)
        assertEquals("El payload no es la respuesta: lo redacta el modelo", "", result.spokenFeedback)
    }

    @Test
    fun `el permiso faltante viaja como payload y no como frase`() = runTest {
        val (skill, sender, _) = skill(outcome = SmsSendOutcome.PERMISSION_DENIED)
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "Hola hija",
                "has_explicit_consent" to true,
            )
        )
        assertEquals("permission_denied", result.data["error"])
        assertEquals("", result.spokenFeedback)
    }

    /**
     * El filtro real sobre el payload real (#46 5d).
     *
     * Hasta aquí la prueba miraba `result.data`, que es lo que la skill devuelve, no
     * lo que el modelo recibe: `compactData` descartaba las cinco claves del SMS y el
     * payload visible quedaba vacío. Esta corre el filtro de verdad.
     */
    @Test
    fun `el fallo del módem sobrevive al filtro que ve el modelo`() = runTest {
        for (outcome in listOf(
            SmsSendOutcome.FAILED,
            SmsSendOutcome.PERMISSION_DENIED,
            SmsSendOutcome.NO_MODEM,
            SmsSendOutcome.INVALID_ARGUMENT,
        )) {
            val (skill, _, _) = skill(outcome = outcome)
            val result = skill.execute(
                consent + mapOf("contact_name" to "hija Carmen", "message" to "Hola hija")
            )
            val visible = ToolPayloadFilter.compact(result.data)
            assertFalse(
                "El modelo recibe un payload vacío y tiene que inventar el motivo: $outcome",
                visible.isEmpty(),
            )
            assertEquals(outcome.name.lowercase(), visible["error"])
            assertEquals("Carmen Pérez", visible["destination_name"])
            assertEquals("+56911112222", visible["destination_number"])
            assertEquals("", result.spokenFeedback)
        }
    }

    @Test
    fun `el éxito del SMS también llega al modelo`() = runTest {
        val (skill, _, _) = skill()
        val result = skill.execute(
            consent + mapOf("contact_name" to "hija Carmen", "message" to "Llego tarde")
        )
        val visible = ToolPayloadFilter.compact(result.data)
        assertTrue(result.success)
        assertEquals("sent", visible["status"])
        assertEquals("Carmen Pérez", visible["destination_name"])
        assertEquals("+56911112222", visible["destination_number"])
    }

    @Test
    fun `sin consentimiento el modelo sabe qué faltó, no que se mandó`() = runTest {
        val (skill, sender, _) = skill()
        val result = skill.execute(
            mapOf(
                "contact_name" to "hija Carmen",
                "message" to "Hola",
                "has_explicit_consent" to false,
            )
        )
        val visible = ToolPayloadFilter.compact(result.data)
        assertEquals("consent_missing", visible["error"])
        assertFalse(
            "Sin destino resuelto no se nombra a nadie: la clave no viaja, no viaja en null",
            visible.containsKey("destination_name"),
        )
        assertTrue(sender.sent.isEmpty())
    }

    @Test
    fun `sin candidatos usables no hay destino`() {
        assertNull(SendSmsSkill.resolveDestination(emptyList()))
        assertNull(
            SendSmsSkill.resolveDestination(
                listOf(
                    SmsDestination("", "Carmen"),
                    SmsDestination("   ", "Doctor"),
                )
            )
        )
        assertEquals(
            "+56911112222",
            SendSmsSkill.resolveDestination(
                listOf(
                    SmsDestination("", "Carmen"),
                    SmsDestination("+56911112222", "Carmen"),
                )
            )?.number,
        )
    }

    @Test
    fun `la libreta se busca sin mayúsculas y un contacto sin número no es destino`() {
        val phonebook = listOf(
            contact("ctc_sin_numero", "Mama Elena", "", "mamá"),
            contact("ctc_mama", "Mama Elena", "+56955556666", "mamá"),
        )
        assertEquals("+56955556666", SendSmsSkill.findInPhonebook(phonebook, "MAMA")?.number)
        assertNull(SendSmsSkill.findInPhonebook(listOf(contact("ctc_x", "Pedro", "+569", "amigo")), ""))
    }

    private class RecordingSmsSender(private val outcome: SmsSendOutcome) : SmsSenderPort {
        val sent = mutableListOf<Pair<String, String>>()
        override fun send(phoneNumber: String, message: String): SmsSendOutcome {
            sent += phoneNumber to message
            return outcome
        }
    }

    private class FixedContacts(private val list: List<RelationalContact>) : ContactSourcePort {
        var reads = 0
        override fun read(): List<RelationalContact> {
            reads++
            return list
        }
    }

    private object NoopRelationalRemote : RelationalRemotePort {
        override suspend fun postContact(userId: String, contact: RelationalContact) = Unit
        override suspend fun syncContacts(userId: String, contacts: List<RelationalContact>) = Unit
    }

    companion object {
        private const val USER_ID = "usr_carmen"
    }
}