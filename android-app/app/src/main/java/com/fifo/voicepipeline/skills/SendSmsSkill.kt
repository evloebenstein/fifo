package com.fifo.voicepipeline.skills

import com.fifo.voicepipeline.data.contacts.ContactSourcePort
import com.fifo.voicepipeline.data.model.RelationalContact
import com.fifo.voicepipeline.data.model.SmsDestination
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.sms.SmsSendOutcome
import com.fifo.voicepipeline.data.sms.SmsSenderPort

/**
 * Manda un SMS desde el teléfono (#46).
 *
 * Es la única mano que manda mensajes: `send_checkin_sms` se documentó durante
 * un rato en el mapa de base de datos pero nunca tuvo implementación. Esta skill
 * sí manda, por `SmsManager` a través de [SmsSenderPort].
 *
 * Tres reglas la sostienen:
 *
 * 1. **Sin consentimiento no se manda.** `has_explicit_consent` tiene que venir
 *    de la persona en voz alta; nunca se presupone.
 * 2. **No hay último recurso.** [PhoneCallSkill] cae en el contacto de emergencia
 *    del perfil cuando marcar no encuentra a nadie. Un SMS no puede hacer eso: el
 *    texto le llegaría a otra persona de verdad. Por eso esta skill ni siquiera
 *    recibe `UserIdentityModule` — no tiene de dónde leer
 *    `profile.emergencyContactPhone`.
 * 3. **El payload no es la respuesta, y tiene que llegar.** `spokenFeedback` queda
 *    vacío en todos los caminos, también en el fallo: el modelo recibe el hecho y lo
 *    redacta (#46 4d). La razón va en `error` y el veredicto del módem en `status`,
 *    que son las claves que `ToolPayloadFilter` publica: con `outcome` y `sent` el
 *    filtro descartaba el payload entero y el modelo recibía `data = {}` lo mismo si
 *    el mensaje salió que si faltó consentimiento (#46 5d).
 */
class SendSmsSkill(
    private val relationalGraph: RelationalGraphModule,
    private val contacts: ContactSourcePort,
    private val smsSender: SmsSenderPort
) : FifoSkill {

    companion object {
        /**
         * El consentimiento es un hecho que trae la persona, no una suposición del
         * modelo. Se acepta el booleano y el `"true"` textual, como en
         * `ProfileDatabaseSkill`; cualquier otra cosa es "no".
         */
        fun hasExplicitConsent(args: Map<String, Any?>): Boolean =
            args["has_explicit_consent"] == true ||
                args["has_explicit_consent"]?.toString()?.equals("true", ignoreCase = true) == true

        /**
         * El destino es el primer candidato con número usable, en orden: lo que la
         * persona dictó, el grafo relacional y la libreta del teléfono. Si ninguno
         * tiene número, el resultado es `null` y no se manda nada.
         */
        fun resolveDestination(candidates: List<SmsDestination>): SmsDestination? =
            candidates.firstOrNull { it.number.isNotBlank() }

        /**
         * Busca a la persona en la libreta del teléfono. Es una búsqueda por nombre
         * sin acentos ni mayúsculas: «mama» tiene que hallar «Mama Elena».
         */
        fun findInPhonebook(contacts: List<RelationalContact>, query: String): SmsDestination? {
            val needle = query.trim().lowercase()
            if (needle.isEmpty()) return null
            val hit = contacts.firstOrNull {
                it.contactName.lowercase().contains(needle) && !it.phoneNumber.isNullOrBlank()
            } ?: return null
            val number = hit.phoneNumber?.trim().orEmpty()
            if (number.isEmpty()) return null
            return SmsDestination(number, hit.contactName.trim())
        }
    }

    override val name: String = "send_sms"

    override val description: String =
        "Envía un mensaje de texto (SMS) desde el teléfono a una persona: el destino es el número " +
            "dictado por la persona o un nombre buscado en el grafo relacional y en la libreta. " +
            "Exige consentimiento explícito de la persona."

    override val parameterSchemaJson: String = """
    {
        "type": "object",
        "properties": {
            "contact_name": {
                "type": "string",
                "description": "Persona a la que se envia el mensaje (ej: 'hija Carmen', 'mama', 'doctor'). Se busca en el grafo relacional y en la libreta del telefono."
            },
            "phone_number": {
                "type": "string",
                "description": "Numero dictado por la persona. Si viene, es el destino: no se busca a nadie y no se cae a otro numero."
            },
            "message": {
                "type": "string",
                "description": "Texto exacto del mensaje a enviar, tal como la persona lo pidio. No se agrega ni se quita nada."
            },
            "has_explicit_consent": {
                "type": "boolean",
                "description": "true solo si la persona pidio enviar este mensaje en voz alta; nunca presuponerlo"
            }
        },
        "required": ["message", "has_explicit_consent"]
    }
    """.trimIndent()

    override suspend fun execute(args: Map<String, Any?>): SkillResult {
        val message = args["message"]?.toString()?.trim().orEmpty()
        val contactName = args["contact_name"]?.toString()?.trim().orEmpty()

        if (!hasExplicitConsent(args)) return refused("consent_missing", destinationName = null)
        if (message.isEmpty()) return refused("message_missing", destinationName = null)

        val dictated = PhoneCallSkill.normalizeDialedNumber(args["phone_number"]?.toString())
        val candidates = mutableListOf<SmsDestination>()
        if (dictated != null) {
            candidates += SmsDestination(dictated, contactName.ifBlank { dictated })
        } else if (contactName.isNotBlank()) {
            relationalGraph.findContactByRoleOrName(contactName)?.let { graphContact ->
                candidates += SmsDestination(graphContact.phoneNumber.orEmpty(), graphContact.contactName)
            }
            findInPhonebook(contacts.read(), contactName)?.let { candidates += it }
        }

        val destination = resolveDestination(candidates)
            ?: return refused("destination_unresolved", destinationName = contactName.ifBlank { null })

        val outcome = smsSender.send(destination.number, message)
        if (outcome != SmsSendOutcome.SENT) {
            return SkillResult(
                success = false,
                spokenFeedback = "",
                data = mapOf(
                    "error" to outcome.name.lowercase(),
                    "destination_name" to destination.name,
                    "destination_number" to destination.number,
                ),
            )
        }

        return SkillResult(
            success = true,
            spokenFeedback = "",
            data = mapOf(
                "status" to outcome.name.lowercase(),
                "destination_name" to destination.name,
                "destination_number" to destination.number,
            ),
        )
    }

    /**
     * Un hecho para el modelo, nunca una frase: dice qué faltó y no inventa que se
     * mandó algo. La razón va en `error`, que es la clave que el filtro publica para
     * cualquier fallo; el nombre solo viaja si se supo a quién se buscaba (#46 5d).
     */
    private fun refused(reason: String, destinationName: String?) = SkillResult(
        success = false,
        spokenFeedback = "",
        data = if (destinationName.isNullOrBlank()) {
            mapOf("error" to reason)
        } else {
            mapOf("error" to reason, "destination_name" to destinationName)
        },
    )
}