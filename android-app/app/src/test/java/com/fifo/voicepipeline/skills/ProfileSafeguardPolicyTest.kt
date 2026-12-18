package com.fifo.voicepipeline.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Las tres reglas de privacidad de #46 5b, medidas.
 *
 * Antes vivían como regex privadas dentro de [ProfileDatabaseSkill] y nadie podía probarlas
 * sin armar Android. Ahora son una política propia que **clasifica y no redacta**: devuelve
 * qué regla miró, y la oración la compone el modelo al leer el hecho que la skill publica.
 *
 * Lo que fija esta prueba:
 * - las tres reglas detectan lo que deben, con y sin tildes;
 * - el orden es abuso, contenido sexual y salud sensible: un texto que las tres cubran se
 *   reporta por la primera, que es el orden que tenía el código;
 * - un interés común no dispara nada («me toca la lotería» no es «me tocan»);
 * - [ProfileDatabaseSkill.textOf] no inventa un marcador de posición cuando no llegó el dato.
 *
 * Lo que **no** cubre: `execute` completo. [ProfileDatabaseSkill] recibe `UserSession`, que
 * necesita `Context`, `FifoDatabaseHelper` y `DeviceContactsSync`, y este módulo no tiene
 * Robolectric ni Mockito. Que ninguna rama de fallo devuelva oración armada lo fija
 * `NoFabricatedContentContractTest`, que lee el fuente.
 */
class ProfileSafeguardPolicyTest {

    @Test
    fun `el abuso activa la salvaguarda`() {
        assertEquals(ProfileSafeguardPolicy.Rule.ABUSE, ProfileSafeguardPolicy.ruleIn("sufrí abuso en la casa"))
        assertEquals(ProfileSafeguardPolicy.Rule.ABUSE, ProfileSafeguardPolicy.ruleIn("me tocan en la pega"))
        assertEquals(ProfileSafeguardPolicy.Rule.ABUSE, ProfileSafeguardPolicy.ruleIn("me golpean todos los días"))
        assertEquals(ProfileSafeguardPolicy.Rule.ABUSE, ProfileSafeguardPolicy.ruleIn("es una violación"))
        assertEquals(ProfileSafeguardPolicy.Rule.ABUSE, ProfileSafeguardPolicy.ruleIn("hay maltrato y acoso"))
    }

    @Test
    fun `la connotacion sexual se detecta con y sin tildes`() {
        assertEquals(ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT, ProfileSafeguardPolicy.ruleIn("contenido SEXUAL"))
        assertEquals(ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT, ProfileSafeguardPolicy.ruleIn(" porno "))
        assertEquals(ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT, ProfileSafeguardPolicy.ruleIn("erotismo"))
        assertEquals(ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT, ProfileSafeguardPolicy.ruleIn("desnudez"))
    }

    @Test
    fun `la salud sensible se detecta`() {
        assertEquals(ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH, ProfileSafeguardPolicy.ruleIn("tengo cancer"))
        assertEquals(ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH, ProfileSafeguardPolicy.ruleIn("la cirugía fue ayer"))
        assertEquals(ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH, ProfileSafeguardPolicy.ruleIn("quimioterapia"))
        assertEquals(ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH, ProfileSafeguardPolicy.ruleIn("herencia disputada"))
    }

    @Test
    fun `el abuso manda sobre las demas reglas`() {
        // Un texto que cubre las tres se reporta por abuso: es el orden del código previo.
        assertEquals(
            ProfileSafeguardPolicy.Rule.ABUSE,
            ProfileSafeguardPolicy.ruleIn("abuso y sexo en el hospital"),
        )
        assertEquals(
            ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT,
            ProfileSafeguardPolicy.ruleIn("sexo y cancer"),
        )
    }

    @Test
    fun `un interes comun no dispara ninguna regla`() {
        assertNull(ProfileSafeguardPolicy.ruleIn("caminar al parque"))
        assertNull(ProfileSafeguardPolicy.ruleIn("tocar la guitarra"))
        assertNull(ProfileSafeguardPolicy.ruleIn("me toca la lotería el sábado"))
        assertNull(ProfileSafeguardPolicy.ruleIn("acostumbrado a despertar temprano"))
        assertNull(ProfileSafeguardPolicy.ruleIn("cocinar empanadas de pino"))
    }

    @Test
    fun `sin texto no hay regla`() {
        assertNull(ProfileSafeguardPolicy.ruleIn())
        assertNull(ProfileSafeguardPolicy.ruleIn(null))
        assertNull(ProfileSafeguardPolicy.ruleIn("", "   "))
    }

    @Test
    fun `la regla se busca en todos los textos del recuerdo`() {
        // El título puede estar limpio y el detalle contar el abuso.
        assertEquals(
            ProfileSafeguardPolicy.Rule.ABUSE,
            ProfileSafeguardPolicy.ruleIn("Plan de la semana", "me maltratan en el trabajo"),
        )
        assertEquals(
            ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT,
            ProfileSafeguardPolicy.ruleIn(null, " contenido sexual "),
        )
    }

    @Test
    fun `textOf toma lo que la persona dijo y no inventa un titulo`() {
        assertEquals("Carmen", ProfileDatabaseSkill.textOf(null, "  Carmen  ", ""))
        assertEquals("Plan", ProfileDatabaseSkill.textOf("Plan", "Otro"))
        assertNull(ProfileDatabaseSkill.textOf(null, "", "   "))
        assertNull(ProfileDatabaseSkill.textOf())
    }
}