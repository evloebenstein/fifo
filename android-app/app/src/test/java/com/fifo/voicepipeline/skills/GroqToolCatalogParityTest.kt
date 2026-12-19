package com.fifo.voicepipeline.skills

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Paridad entre el catálogo de herramientas y las manos reales (#46 unidades 3c y 3d).
 *
 * El prompt se arma con [GroqToolCatalog.getCompactToolsJson] (llamado desde
 * `FifoSkillRegistry.getCompactOpenAiToolsJson`, usado en `network/GroqDialogClient.kt:255`), así
 * que lo que ese catálogo declara es literalmente lo que el modelo obedece. Sobre `b26e073` se
 * midieron dos fallas silenciosas: nombres y parámetros escritos a mano que ninguna skill leía
 * (`control_device_hardware(action, level)` contra `feature`/`state`, `manage_reminders`,
 * `manage_calendar_events`, `send_sms_message`) y parámetros que la skill sí leía pero el catálogo
 * nunca publicó, con lo cual la mano estaba invisible (`phone_number`, `navigation_app`, 15 de los
 * 17 argumentos de perfil incluida la puerta `has_explicit_consent`).
 *
 * La unidad 3d quita la causa: la forma sale del `parameterSchemaJson` de cada skill. Estas
 * guardas cortan los dos sentidos de la deriva y el modo de fallo:
 * - `publicado -> leído`: un parámetro que la skill descarta no debe estar en el prompt.
 * - `leído -> publicado`: una mano real no puede quedar invisible para el modelo.
 * - `registrada -> publicada`: toda mano registrada se publica; no hay lista de excepciones.
 *
 * Hasta dónde llegan: se lee el **JSON real** del catálogo y el fuente de cada skill, pero no se
 * instancia nada — las skills necesitan `Context` y el módulo no tiene Robolectric ni Mockito.
 * Prueban nombres y forma, no comportamiento: un acceso a `args` por una vía no literal, o un
 * `startActivity` mal, escapan.
 */
class GroqToolCatalogParityTest {

    private val declared = SkillSchemasFromSource.declared()
    private val byName = declared.associateBy { it.name }
    private val toolsJson = JsonParser
        .parseString(GroqToolCatalog().getCompactToolsJson(SkillSchemasFromSource.skills()))
        .asJsonArray

    private fun function(name: String) = toolsJson.firstOrNull {
        it.asJsonObject.getAsJsonObject("function").get("name").asString == name
    }?.asJsonObject?.getAsJsonObject("function")

    private fun publishedNames() = toolsJson.map {
        it.asJsonObject.getAsJsonObject("function").get("name").asString
    }

    private fun props(name: String): Set<String> =
        function(name)?.getAsJsonObject("parameters")?.getAsJsonObject("properties")?.keySet() ?: emptySet()

    private fun required(name: String): Set<String> =
        function(name)?.getAsJsonObject("parameters")?.get("required")?.asJsonArray
            ?.map { it.asString }?.toSet() ?: emptySet()

    private fun enums(name: String, prop: String): Set<String> =
        function(name)?.getAsJsonObject("parameters")?.getAsJsonObject("properties")
            ?.getAsJsonObject(prop)?.getAsJsonArray("enum")?.map { it.asString }?.toSet() ?: emptySet()

    /** Los argumentos que cada skill lee literalmente de `args`. */
    private fun reads(name: String) = byName[name]?.argsRead ?: emptySet()

    /**
     * El fuente sin comentarios. Las guardas de "una sola mano" miden lo que se ejecuta, no lo
     * que se explica: un KDoc que nombra `SmsManager` o `emergencyContact` para contar por qué no
     * se usa no convierte a ese archivo en dueño de la mano.
     */
    private fun codeWithoutComments(text: String): String =
        text.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    @Test
    fun `el fuente de cada skill esta realmente disponible`() {
        assertTrue(
            "SkillSchemasFromSource no encontró las skills: la paridad pasaría en blanco.",
            declared.size >= 12,
        )
        assertTrue(
            "FifoSkillRegistry no declaró registerSkill(...): la guarda de inventario no mediría nada.",
            declared.count { it.registered } >= 12,
        )
    }

    @Test
    fun `toda herramienta publicada existe como skill`() {
        val inventadas = publishedNames().filter { it !in byName }
        assertTrue(
            "El catálogo publica herramientas que nadie registró: $inventadas. El modelo las llama, " +
                "`FifoSkillRegistry.executeSkill` no las encuentra y Fifo locuta un fallo enlatado.",
            inventadas.isEmpty(),
        )
    }

    @Test
    fun `todo parametro publicado lo lee su skill`() {
        val huerfanos = publishedNames().flatMap { name ->
            val leidos = reads(name)
            props(name).filter { it !in leidos }.map { "$name.$it (la skill lee ${leidos.sorted()})" }
        }
        assertTrue(
            "Parámetros que el modelo enviaría y la skill descarta: $huerfanos. Un nombre equivocado no " +
                "hace fallar la llamada: la skill cae a su default y Fifo ejecuta otra cosa.",
            huerfanos.isEmpty(),
        )
    }

    @Test
    fun `todo parametro que la skill lee esta publicado`() {
        val invisibles = publishedNames().flatMap { name ->
            val leidos = reads(name)
            val publicados = props(name)
            leidos.filter { it !in publicados }.map { "$name.$it" }
        }
        assertTrue(
            "Manos reales que el modelo no puede usar: $invisibles. Si la skill lee un argumento, el " +
                "prompt tiene que declararlo; si no debe usarlo, borre la lectura en la skill. " +
                "Sobre b26e073 esta guarda habría cazado phone_number, navigation_app y los 15 " +
                "parámetros de perfil que dejaban has_explicit_consent inalcanzable.",
            invisibles.isEmpty(),
        )
    }

    @Test
    fun `toda skill registrada se publica`() {
        val registradas = declared.filter { it.registered }.map { it.name }.toSet()
        val invisibles = registradas - publishedNames().toSet()
        assertTrue(
            "Skills registradas que el modelo no ve: $invisibles. Una mano invisible para el modelo es " +
                "una capacidad que no existe. Si solapa con otra, borrá la mano duplicada en vez de " +
                "esconderla: `call_contact` estaba excluida del catálogo por solapar con " +
                "`manage_phone_call`, y se borró (#46).",
            invisibles.isEmpty(),
        )
        val publicadasSinSkill = publishedNames().filter { n -> declared.none { it.name == n && it.registered } }
        assertTrue(
            "El catálogo anuncia herramientas cuya skill no está registrada: $publicadasSinSkill",
            publicadasSinSkill.isEmpty(),
        )
    }

    @Test
    fun `una sola mano marca un numero`() {
        val dianas = SkillSchemasFromSource.skillDir()
            .listFiles { f: File -> f.extension == "kt" }
            ?.filter { it.readText().contains("ACTION_DIAL") }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
        assertEquals(
            "Más de una skill marca un número con `Intent.ACTION_DIAL`: $dianas. Dos manos que marcan " +
                "se reparten el destino y la que pierde trae menos manos: sin la libreta del teléfono, " +
                "sin el número dictado por la persona y sin el registro de la llamada. La dueño es " +
                "`PhoneCallSkill` (`manage_phone_call`); la duplicada `call_contact` se borró por eso.",
            listOf("PhoneCallSkill.kt"),
            dianas,
        )
    }

    @Test
    fun `las acciones con default silencioso siguen siendo obligatorias`() {
        // `args["action"] ?: "set"` en ReminderSkill y `?: "status"` en PhoneCallSkill no son un
        // default inocente: si el modelo omite action, Fifo crea un recordatorio que nadie pidió.
        val exigidas = mapOf("set_reminder" to "action", "manage_phone_call" to "action", "control_device_hardware" to "feature")
        val flojas = exigidas.filterKeys { !required(it).contains(exigidas.getValue(it)) }.keys
        assertTrue(
            "Sin `required` el modelo puede omitir la acción y la skill cae a su default: $flojas. " +
                "El required vive ahora en el parameterSchemaJson de cada skill.",
            flojas.isEmpty(),
        )
    }

    @Test
    fun `toda pista del catalogo nombra un parametro real`() {
        val catalog = GroqToolCatalog()
        val muertas = catalog.publishedNames().flatMap { name ->
            catalog.hintsFor(name).keys.filter { it !in props(name) }.map { "$name.$it" }
        }
        assertTrue(
            "Pistas escritas para parámetros que no existen: $muertas. Se ignoran al publicar, así que " +
                "son texto muerto que engaña a quien lea el catálogo.",
            muertas.isEmpty(),
        )
    }

    @Test
    fun `todo required esta declarado como propiedad`() {
        val roto = publishedNames().flatMap { name ->
            (required(name) - props(name)).map { "$name.required=$it" }
        }
        assertTrue("Entradas `required` que no están en properties: $roto", roto.isEmpty())
    }

    @Test
    fun `la linterna se anuncia con los nombres que la skill lee`() {
        assertEquals(
            "control_device_hardware debe publicar exactamente lo que PhoneDeviceControlSkill lee",
            setOf("feature", "state"),
            props("control_device_hardware"),
        )
        val desc = function("control_device_hardware")!!.get("description").asString
        assertTrue(
            "La descripción debe dejar claro que la única luz de Fifo es la linterna del teléfono: $desc",
            desc.contains("linterna") && desc.contains("única luz"),
        )
        assertTrue(
            "El enum de feature tiene que venir del schema de la skill: " + enums("control_device_hardware", "feature"),
            enums("control_device_hardware", "feature").containsAll(setOf("flashlight", "volume", "battery", "time")),
        )
    }

    @Test
    fun `las acciones de llamada anunciadas son las que la skill atiende`() {
        val desc = function("manage_phone_call")!!.get("description").asString
        val atendida = setOf("call", "answer", "hangup", "status")
        for (inventada in listOf("make_call", "end_call")) {
            assertFalse(
                "manage_phone_call sigue prometiendo $inventada, que PhoneCallSkill no atiende y cae en el " +
                    "`else` de action_unrecognized (#46 5a: el fallo viaja como hecho, lo narra el modelo): $desc",
                desc.contains(inventada),
            )
        }
        assertTrue("La descripción debe nombrar las acciones reales $atendida: $desc", desc.contains("answer"))
        assertEquals(
            "El enum de action sale del schema de PhoneCallSkill",
            atendida,
            enums("manage_phone_call", "action"),
        )
        assertTrue("phone_number tiene que seguir publicado", props("manage_phone_call").contains("phone_number"))
    }

    @Test
    fun `el consentimento de publicar esta al alcance del modelo`() {
        assertTrue(
            "ProfileDatabaseSkill exige has_explicit_consent para temas sensibles; si no se publica, la " +
                "puerta es inalcanzable y Fifo niega lo que la persona acaba de autorizar.",
            props("update_profile_and_tastes").contains("has_explicit_consent"),
        )
        assertTrue(
            "La pista de consentimiento tiene que decir que lo dio la persona en voz alta",
            GroqToolCatalog().hintsFor("update_profile_and_tastes")["has_explicit_consent"]?.contains("voz alta") == true,
        )
    }

    @Test
    fun `la mano del SMS esta publicada y exige consentimiento`() {
        assertTrue(
            "`send_sms` desapareció del catálogo: SendSmsSkill existe y registró, pero el modelo no la " +
                "ve. Una mano invisible para el modelo es una capacidad que no existe.",
            publishedNames().contains("send_sms"),
        )
        assertTrue(
            "El consentimiento del SMS se volvió inalcanzable: si `has_explicit_consent` no se publica, " +
                "la puerta es inatravesable y Fifo nunca manda nada.",
            props("send_sms").contains("has_explicit_consent"),
        )
        assertTrue(
            "La pista de consentimiento tiene que decir que lo pidió la persona en voz alta",
            GroqToolCatalog().hintsFor("send_sms")["has_explicit_consent"]?.contains("voz alta") == true,
        )
        assertEquals(
            "Sin mensaje y sin consentimiento no hay SMS que mandar",
            setOf("message", "has_explicit_consent"),
            required("send_sms"),
        )
    }

    /**
     * La política de salvaguarda tiene que estar pública (#46 5b).
     *
     * Antes las tres reglas viajaban como oración dentro del resultado de la habilidad; ahora la
     * habilidad devuelve su hecho (`error = abuse_safeguard`, payload hablado vacío) y quien
     * redacta es el modelo. Si el catálogo no cuenta las reglas, el modelo recibe un código que no
     * sabe interpretar y rellena el hueco solo —mentira compuesta por él, peor que la frase fija.
     *
     * Y la oferta de contacto necesita su mano: `emergency_contact` en `manage_phone_call` es lo
     * que vuelve real el «¿le marco a su familiar de confianza?». Sin él, la oferta sigue siendo
     * una promesa que el código no cumple.
     */
    @Test
    fun `las reglas de salvaguarda y el contacto de emergencia llegan al modelo`() {
        val description = function("update_profile_and_tastes")?.get("description")?.asString ?: ""
        for (rule in listOf("abuso", "sexual", "salud")) {
            assertTrue(
                "La regla de $rule desapareció del catálogo: la skill dejó de llevar su oración y " +
                    "devuelve solo el hecho, así que un catálogo que no la cuenta deja al modelo sin " +
                    "saber qué hizo la app. Restitúyela en `GroqToolCatalog`.",
                description.contains(rule),
            )
        }
        assertTrue(
            "El catálogo tiene que nombrar la mano y el parámetro de emergencia: es el camino de la " +
                "oferta de contacto que la skill ya no puede promete sola.",
            description.contains("manage_phone_call") && description.contains("emergency_contact"),
        )
        assertTrue(
            "`emergency_contact` no se publica en `manage_phone_call`: el contacto de emergencia del " +
                "perfil queda inalcanzable y la oferta de ayuda vuelve a ser promesa sin mano.",
            props("manage_phone_call").contains("emergency_contact"),
        )
        assertTrue(
            "La pista de emergencia tiene que decir que la persona lo pidió en voz alta",
            GroqToolCatalog().hintsFor("manage_phone_call")["emergency_contact"]?.contains("voz alta") == true,
        )
    }

    @Test
    fun `una sola mano manda un SMS`() {
        val raiz: File = SkillSchemasFromSource.skillDir().parentFile
            ?: throw IllegalStateException("SkillSchemasFromSource no encontró la raíz de fuentes")
        val modems = raiz.walkTopDown()
            .filter { it.extension == "kt" }
            .filter { codeWithoutComments(it.readText()).contains("SmsManager") }
            .map { it.name }
            .sorted()
            .toList()
        assertEquals(
            "Más de una pieza toca `SmsManager`: $modems. El módem tiene un solo dueño, " +
                "`data/sms/AndroidSmsSender.kt`, detrás de `SmsSenderPort`; la skill decide si manda y el " +
                "adaptador decide cómo. Dos manos se repartirían el permiso y el consentimiento.",
            listOf("AndroidSmsSender.kt"),
            modems,
        )
    }

    @Test
    fun `el SMS no tiene ultimo recurso`() {
        val code = codeWithoutComments(SkillSchemasFromSource.sourceOf("skills/SendSmsSkill.kt"))
        assertFalse(
            "SendSmsSkill lee el contacto de emergencia del perfil. Marcar puede caer ahí porque abrir el " +
                "marcador no envía nada por su cuenta; un SMS le llegaría a otra persona de verdad.",
            code.contains("emergencyContact"),
        )
        assertFalse(
            "SendSmsSkill recibe el módulo de identidad: sin perfil no hay último recurso al que caer. Si " +
                "alguien lo vuelve a inyectar, esta guarda y la de arriba son lo único que queda del " +
                "reglamento. El comportamiento lo mide `SendSmsSkillTest`.",
            code.contains("UserIdentityModule"),
        )
    }
}
