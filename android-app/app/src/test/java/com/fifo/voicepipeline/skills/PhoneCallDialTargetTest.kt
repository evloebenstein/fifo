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
 * Esta prueba cubre el único paso puro de esa decisión —qué texto dictado es un número
 * marcable—. No cubre el `startActivity` ni el `ACTION_DIAL`: la skill necesita `Context`
 * y este módulo no tiene Robolectric. Que el número entra por `args["phone_number"]` lo
 * fija `GroqToolCatalogParityTest`.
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
}
