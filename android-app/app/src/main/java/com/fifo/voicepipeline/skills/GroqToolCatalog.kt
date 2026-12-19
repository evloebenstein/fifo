package com.fifo.voicepipeline.skills

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser

/**
 * Catálogo de Herramientas para Groq LPU (GroqToolCatalog).
 *
 * Responsabilidad:
 * - Publica las manos del agente durante el diálogo. La **forma** de cada herramienta —
 *   parámetros, tipos, `enum` y `required`— no se escribe acá: se lee del `parameterSchemaJson`
 *   de la skill registrada (#46 unidad 3d). El catálogo las copiaba a mano y las dos listas
 *   divergían sin ruido: `manage_phone_call` publicaba parámetros que ya no existían y
 *   `update_profile_and_tastes` exponía 3 de sus 17 argumentos, con lo cual la puerta de
 *   consentimiento `has_explicit_consent` era inalcanzable para el modelo.
 * - La **prosa** sí vive acá: la descripción de la herramienta y las pistas cortas por
 *   parámetro. Ahí se decide cómo habla Fifo con el modelo, y por eso se cura a mano. Una pista
 *   que nombre un parámetro que la skill no declara se ignora; `GroqToolCatalogParityTest` la
 *   reporta para que no quede como texto muerto.
 * - Una entrada sin skill registrada **no se publica**: llamar una mano que no existe termina en
 *   `Skill no encontrada` y en una locución de fallo, así que es mejor no ofrecerla.
 * - Mantiene el bloque por debajo del presupuesto medido (`GroqToolCatalogBudgetTest`) para no
 *   rebasar los 7.000 ITPM de Groq. Las descripciones de propiedad largas del schema se quedan
 *   fuera a propósito: duplican la descripción de la herramienta y cuestan ~2x el bloque.
 *
 * Toda mano registrada se publica: no hay excepciones. La que solapaba (`call_contact`, que
 * marcaba un número con menos manos que `manage_phone_call`) se borró en vez de esconderse.
 * Si alguien añade una skill y se olvida de publicarla, `GroqToolCatalogParityTest` revienta:
 * una mano invisible para el modelo es una capacidad que no existe.
 */
class GroqToolCatalog {

    companion object {
        private const val TAG = "GroqToolCatalog"
    }

    private val gson = Gson()

    /**
     * Una herramienta publicada: con qué nombre la ve el modelo, qué le dice y qué pistas cortas
     * le da por parámetro. Los parámetros reales vienen de la skill.
     */
    private class Spec(
        val name: String,
        val description: String,
        val hints: Map<String, String> = emptyMap(),
    )

    /** Orden de publicación: es también el orden en que el modelo ve las herramientas. */
    private val specs = listOf(
        Spec(
            name = "recall_past_context",
            description = "Consulta la memoria profunda y el grafo de conocimiento del usuario: anécdotas, " +
                "conversaciones pasadas, qué dijo una persona (familia, doctora), vestimentas, recetas médicas, " +
                "nombres de locales olvidados o temas. Permite identificar lagunas o confirmar que nunca se " +
                "habló de un tema.",
            hints = mapOf(
                "query" to "Término, persona, lugar, receta o pista temporal a buscar en la memoria profunda",
                "context_hint" to "opcional: 'persona', 'receta_medica', 'lugar', 'vestimenta', 'fecha'",
            ),
        ),
        Spec(
            name = "web_search",
            description = "Busca en internet en tiempo real: noticias recientes, clima actual, o verifica si " +
                "un local/restaurante sigue abierto o cambió de dirección.",
        ),
        Spec(
            name = "search_nearby_places",
            description = "Busca comercios o locales cercanos por GPS (oxxo, farmacia, minimarket)",
            hints = mapOf("place_type" to "rubro en español (ej: 'farmacia', 'panadería')"),
        ),
        Spec(
            name = "open_navigation_directions",
            description = "Guía navegación a un destino o confirma destino sugerido (destination=confirm_pending)",
            hints = mapOf(
                "open_screen_map" to "default false; true solo si pide ver el mapa",
                "navigation_app" to "solo si la persona nombra la aplicación",
            ),
        ),
        Spec(
            name = "manage_navigation_session",
            description = "Estado de una ruta activa: anota encargos/paradas en el camino (add_stop), pausa o " +
                "pide más tiempo (pause), reanuda cuando el usuario está listo (resume), corrige la ruta si el " +
                "usuario dice que está mal (correct).",
            hints = mapOf(
                "label" to "Encargo o parada (ej: comprar pan)",
                "reason" to "Motivo de la pausa",
                "minutes" to "Minutos de pausa; omitir si es indefinida",
                "correction" to "Corrección de ruta del usuario",
            ),
        ),
        Spec(
            name = "get_current_location",
            description = "Obtiene ubicación GPS actual y dirección física",
        ),
        Spec(
            name = "manage_phone_call",
            description = "Llamadas del teléfono: call, answer, hangup, status. Si la persona dictó un " +
                "número va en phone_number, que manda sobre contact_name. El contacto de emergencia del " +
                "perfil solo se marca con emergency_contact=true y cuando la persona lo pidió en voz alta; " +
                "no es un último recurso.",
            hints = mapOf(
                "phone_number" to "Número tal como lo dictó la persona, con o sin espacios",
                "emergency_contact" to "true solo si la persona lo pidió en voz alta; nunca presuponerlo",
            ),
        ),
        Spec(
            name = "send_sms",
            description = "Envía un SMS desde el teléfono: contact_name o phone_number es el destino y " +
                "message el texto exacto a enviar. Solo con consentimiento explícito de la persona.",
            hints = mapOf(
                "has_explicit_consent" to "true solo si la persona pidió enviar este mensaje en voz alta; nunca presuponerlo",
                "message" to "Texto tal como la persona lo pidió, sin agregar nada",
            ),
        ),
        Spec(
            name = "read_phone_contacts",
            description = "Contactos del celular: search, list, dictate",
            hints = mapOf("query" to "Nombre o parentesco (ej: 'Carmen', 'mamá', 'doctor')"),
        ),
        Spec(
            name = "control_device_hardware",
            description = "Manos de Fifo sobre el teléfono: linterna (feature=flashlight, state=on/off), " +
                "volumen del teléfono (feature=volume, state=up/down/max/min), batería (feature=battery) y " +
                "hora/fecha (feature=time). La linterna del teléfono es la única luz que Fifo puede encender: " +
                "si la persona dice que está oscuro, ofrece la linterna y espera la confirmación.",
            hints = mapOf("state" to "'on'/'off' linterna; 'up'/'down'/'max'/'min' volumen; vacío para battery/time"),
        ),
        Spec(
            name = "set_reminder",
            description = "Recordatorios: programar (set), marcar como tomado (complete), borrar (delete), " +
                "listar (list)",
            hints = mapOf("time_str" to "'20:00' o 'en 15 minutos'"),
        ),
        Spec(
            name = "add_calendar_event",
            description = "Agrega una cita o compromiso al calendario del teléfono (solo agrega: no lista ni " +
                "borra)",
            hints = mapOf("date_str" to "'martes próximo', '15 de Octubre', 'mañana'"),
        ),
        Spec(
            name = "find_fifo_device",
            description = "Hace sonar el robot Fifo para encontrarlo",
        ),
        Spec(
            name = "update_profile_and_tastes",
            description = "Perfil y memoria del usuario: update_demographics (nombre, cumpleaños, ciudad, " +
                "trato), add_taste / remove_taste, add_memory (recuerdos o planes), add_taste_story y " +
                "publish_post para Fifo Amigos. Publicar un tema sensible exige que la persona lo haya " +
                "dicho explícitamente. Tres reglas son de la app y no se discuten: un tema de abuso o " +
                "violencia no se guarda ni se publica; un tema de connotación sexual no se guarda ni se " +
                "publica; la salud sensible solo se publica con consentimiento. Cuando una regla se " +
                "activa la skill devuelve su hecho con error y detail: narras ese hecho, ofreces apoyo y, " +
                "solo con un sí explícito de la persona, marcas su contacto de emergencia con " +
                "manage_phone_call(emergency_contact=true). No guardes lo que la skill rechazó, no " +
                "invents su motivo y no prometas una ayuda que no ejecutaste.",
            hints = mapOf(
                "has_explicit_consent" to "true solo si la persona lo dijo en voz alta; nunca presuponerlo",
                "memory_description" to "Detalle completo del recuerdo o plan, tal como lo contó",
                "memory_icon" to "El emoji que resume el recuerdo; la skill no lo adivina",
            ),
        ),
    )

    /**
     * Catálogo compacto para el prompt. La forma sale de cada skill; si una entrada no tiene
     * skill registrada se suelta y se avisa, porque ofrecer una mano inexistente le cuesta a Fifo
     * una locución de fallo.
     */
    fun getCompactToolsJson(skills: Collection<FifoSkill>): String {
        val byName = skills.associateBy { it.name }
        val tools = ArrayList<Map<String, Any?>>(specs.size)
        for (spec in specs) {
            val skill = byName[spec.name]
            if (skill == null) {
                runCatching { Log.w(TAG, "Herramienta ${spec.name} sin skill registrada: no se publica") }
                continue
            }
            tools.add(
                mapOf(
                    "type" to "function",
                    "function" to mapOf(
                        "name" to skill.name,
                        "description" to spec.description,
                        "parameters" to compactParameters(skill, spec.hints),
                    ),
                ),
            )
        }
        return gson.toJson(tools)
    }

    /** Nombres de herramienta que este catálogo ofrece al modelo, en orden de publicación. */
    fun publishedNames(): List<String> = specs.map { it.name }

    /** Pistas por parámetro de una herramienta publicada; vacío si la entrada no existe. */
    fun hintsFor(name: String): Map<String, String> = specs.firstOrNull { it.name == name }?.hints ?: emptyMap()

    /**
     * Reduce el schema de la skill a lo que el modelo necesita: nombre, tipo, `enum` y
     * `required`. Los tipos escritos como `["string","null"]` se colapsan al tipo real y el
     * `null` se sale del `enum`: el catálogo compacto nunca mandó tipos compuestos.
     */
    private fun compactParameters(skill: FifoSkill, hints: Map<String, String>): Map<String, Any?> {
        val root = try {
            JsonParser.parseString(skill.parameterSchemaJson).takeIf { it.isJsonObject }?.asJsonObject
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Schema ilegible en ${skill.name}: ${e.message}") }
            null
        }
        val declared = root?.getAsJsonObject("properties")
        if (root == null || declared == null) {
            return mapOf("type" to "object", "properties" to emptyMap<String, Any>())
        }
        val muertos = hints.keys - declared.keySet()
        if (muertos.isNotEmpty()) {
            runCatching { Log.w(TAG, "Pistas del catálogo sin parámetro en ${skill.name}: $muertos") }
        }
        val properties = LinkedHashMap<String, Map<String, Any?>>()
        for ((key, element) in declared.entrySet()) {
            if (!element.isJsonObject) continue
            val source = element.asJsonObject
            val property = LinkedHashMap<String, Any?>()
            property["type"] = simpleType(source.get("type")) ?: "string"
            val enumerated = toStringList(source.get("enum")).distinct().takeIf { it.isNotEmpty() }
            if (enumerated != null) property["enum"] = enumerated
            hints[key]?.let { property["description"] = it }
            properties[key] = property
        }
        val parameters = LinkedHashMap<String, Any?>()
        parameters["type"] = "object"
        parameters["properties"] = properties
        val required = toStringList(root.get("required")).filter { properties.containsKey(it) }
        if (required.isNotEmpty()) parameters["required"] = required
        return parameters
    }

    private fun simpleType(element: JsonElement?): String? = when {
        element == null || !element.isJsonArray && !element.isJsonPrimitive -> null
        element.isJsonPrimitive -> element.asString.takeIf { it != "null" }
        else -> element.asJsonArray
            .filter { it.isJsonPrimitive && it.asString != "null" }
            .map { it.asString }
            .firstOrNull()
    }

    private fun toStringList(element: JsonElement?): List<String> {
        if (element == null || !element.isJsonArray) return emptyList()
        return element.asJsonArray
            .filter { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString != "null" }
            .map { it.asString }
    }
}
