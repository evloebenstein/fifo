package com.fifo.voicepipeline.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * El número dictado es el destino (#46 3c).
 *
 * [PhoneCallSkill] resolvió siempre por nombre: `manage_phone_call` publicaba
 * `phone_number` en el catálogo y la skill lo ignoraba, así que «llámame al 9 8765 4321»
 * terminaba con `contactInput = "contacto de apoyo"`, sin hallazgo en el grafo ni en la
 * libreta, y caía en `profile.emergencyContactPhone` (`PhoneCallSkill.kt:276` sobre
 * `b26e073`): Fifo abría el marcador con el número del contacto de emergencia.
 *
 * Esta prueba cubre los dos pasos puros de esa decisión —qué texto dictado es un número
 * marcable, y qué candidato se vuelve destino—. No cubre el `startActivity` ni el
 * `ACTION_DIAL`: la skill necesita `Context` y este módulo no tiene Robolectric. Que el
 * número entra por `args["phone_number"]` lo fija `GroqToolCatalogParityTest`.
 *
 * Desde #46 5b el último recurso no existe: [PhoneCallSkill.resolveDialTarget] devuelve
 * `null` cuando nada resolvió, y la skill lo convierte en el hecho `contact_not_found`.
 * El contacto de emergencia del perfil se marca solo con `emergency_contact`, que la
 * persona tiene que haber pedido en voz alta.
 */
class PhoneCallDialTargetTest {

    @Test
    fun `un numero dictado sobrevive a la normalizacion`() {
        assertEquals("+56 9 8765 4321", PhoneCallSkill.normalizeDialedNumber("+56 9 8765 4321"))
        assertEquals("987654321", PhoneCallSkill.normalizeDialedNumber("987654321"))
        assertEquals("9-8765-4321", PhoneCallSkill.normalizeDialedNumber("9-8765-4321"))
        assertEquals("(02) 2345 6789", PhoneCallSkill.normalizeDialedNumber("(02) 2345 6789"))
        assertEquals("131", PhoneCallSkill.normalizeDialedNumber(" 131 "))
    }

    @Test
    fun `un nombre no se convierte en destino`() {
        // Si fuera aceptado, la persona que pidió a Carmen terminarían marcándolo a otro.
        assertNull(PhoneCallSkill.normalizeDialedNumber("Carmen"))
        assertNull(PhoneCallSkill.normalizeDialedNumber("hija Carmen 1234"))
        assertNull(PhoneCallSkill.normalizeDialedNumber("contacto de apoyo"))
        assertNull(PhoneCallSkill.normalizeDialedNumber("llámame a casa"))
    }

    @Test
    fun `lo que no tiene largo de numero no se marca`() {
        assertNull(PhoneCallSkill.normalizeDialedNumber(""))
        assertNull(PhoneCallSkill.normalizeDialedNumber("   "))
        assertNull(PhoneCallSkill.normalizeDialedNumber("*"))
        assertNull(PhoneCallSkill.normalizeDialedNumber("12"))
        assertNull(PhoneCallSkill.normalizeDialedNumber("1234567890123456"))
    }

    @Test
    fun `el contacto de emergencia del perfil no es un ultimo recurso`() {
        // Pedir a Carmen y no encontrarla ya no puede terminar marcándole a otra persona.
        assertNull(
            PhoneCallSkill.resolveDialTarget(
                contactInput = "Carmen",
                dictated = null,
                emergencyRequested = false,
                profileName = "Luis Pérez",
                profilePhone = "+56911110000",
            )
        )
        assertNull(
            PhoneCallSkill.resolveDialTarget(
                contactInput = "contacto de apoyo",
                dictated = null,
                emergencyRequested = false,
                profileName = "Luis Pérez",
                profilePhone = "+56911110000",
            )
        )
    }

    @Test
    fun `con permiso expreso el destino es el contacto del perfil`() {
        val target = PhoneCallSkill.resolveDialTarget(
            contactInput = "mi familiar de confianza",
            dictated = null,
            emergencyRequested = true,
            profileName = "Luis Pérez",
            profilePhone = "+56911110000",
            fromGraph = DialTarget("Alguien más", "+56922220000"),
        )
        assertEquals(DialTarget("Luis Pérez", "+56911110000"), target)
    }

    @Test
    fun `sin numero de emergencia en el perfil no se marca a nadie`() {
        assertNull(
            PhoneCallSkill.resolveDialTarget(
                contactInput = "necesito ayuda",
                dictated = null,
                emergencyRequested = true,
                profileName = "Luis Pérez",
                profilePhone = "   ",
            )
        )
    }

    @Test
    fun `lo que la persona dicto manda sobre el contacto de emergencia`() {
        val target = PhoneCallSkill.resolveDialTarget(
            contactInput = "Carmen",
            dictated = "+56987654321",
            emergencyRequested = true,
            profileName = "Luis Pérez",
            profilePhone = "+56911110000",
        )
        assertEquals(DialTarget("+56987654321", "+56987654321"), target)
    }

    @Test
    fun `el servicio nacional se reconoce por lo que dijo la persona`() {
        assertEquals(
            DialTarget("Ambulancia SAMU 131", "131"),
            PhoneCallSkill.nationalEmergency("llamá al samu"),
        )
        assertEquals(DialTarget("Bomberos 132", "132"), PhoneCallSkill.nationalEmergency("bomberos"))
        assertEquals(DialTarget("Carabineros 133", "133"), PhoneCallSkill.nationalEmergency("133"))
        assertNull(PhoneCallSkill.nationalEmergency("Carmen"))
    }

    @Test
    fun `el grafo se prefiere a la libreta y lo no resuelto no es destino`() {
        val fromGraph = DialTarget("Carmen Pérez (hija)", "+56911112222")
        val fromBook = DialTarget("Carmen", "+56223334444")
        assertEquals(
            fromGraph,
            PhoneCallSkill.resolveDialTarget("Carmen", null, false, "", "", fromGraph, fromBook),
        )
        assertEquals(
            fromBook,
            PhoneCallSkill.resolveDialTarget("Carmen", null, false, "", "", null, fromBook),
        )
    }
}
