package com.fifo.voicepipeline.skills

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.telephony.BackendCallRemote
import com.fifo.voicepipeline.telephony.CallRemotePort
import com.fifo.voicepipeline.telephony.CallStateCoordinator

/**
 * Quién se marca y a qué número: el resultado de [PhoneCallSkill.resolveDialTarget].
 *
 * Nace en el nivel del archivo y no en `data/model` porque no es un modelo de dominio: es el
 * veredicto de una mano sobre sus propios candidatos.
 */
internal data class DialTarget(val name: String, val phone: String)

/**
 * Skill que permite a Fifo gestionar llamadas telefónicas por comandos de voz:
 * - Contestar llamadas entrantes en altavoz ("Fifo contesta", "atiende")
 * - Colgar o rechazar llamadas ("Fifo cuelga", "detener llamada")
 * - Saber quién está llamando ("Fifo quién llama")
 * - Marcar llamadas a contactos ("Fifo llama a mi hija")
 *
 * La acción de llamada sigue siendo del manager de telefonía: la skill solo
 * pide `answer`/`hangup` al coordinador y publica la identificación por
 * [CallRemotePort] (ADR-0051).
 */
class PhoneCallSkill(
    private val context: Context,
    private val telephony: CallStateCoordinator,
    private val identity: UserIdentityModule,
    private val relationalGraph: RelationalGraphModule,
    private val callRemote: CallRemotePort = BackendCallRemote
) : FifoSkill {

    companion object {
        private const val TAG = "PhoneCallSkill"

        /**
         * El número que la persona dictó, o `null` si lo dicho no es marcable. Cualquier letra
         * lo descarta —un nombre con dígitos no puede volverse destino—; se aceptan espacios,
         * puntos, guiones, paréntesis y el `+` inicial, y hacen falta entre 3 dígitos (SAMU 131)
         * y 15. Nada se marca sin pasar por acá.
         */
        fun normalizeDialedNumber(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (trimmed.any { it.isLetter() }) return null
            val cleaned = trimmed.filter { it.isDigit() || it in "+-.() " }
            val digits = cleaned.filter { it.isDigit() }
            if (digits.length < 3 || digits.length > 15) return null
            return cleaned.replace(Regex("\\s+"), " ").trim()
        }

        /**
         * El destino que se va a marcar, o `null` si nada lo resolvió.
         *
         * El orden es el contrato y manda de arriba abajo: lo que la persona dictó, el contacto
         * de emergencia del perfil **cuando lo pidió en voz alta**, los servicios nacionales, el
         * grafo relacional y la libreta del teléfono.
         *
         * Ya no existe el último recurso (#46 5b): antes, un nombre que no se encontraba caía al
         * contacto de emergencia del perfil, así que pedir a "Carmen" podía terminar marcándole a
         * otra persona con una oración que decía el nombre equivocado. Ahora no se resuelve, se
         * devuelve el hecho y quien habla es el modelo.
         */
        internal fun resolveDialTarget(
            contactInput: String,
            dictated: String?,
            emergencyRequested: Boolean,
            profileName: String,
            profilePhone: String,
            fromGraph: DialTarget? = null,
            fromPhonebook: DialTarget? = null
        ): DialTarget? {
            if (dictated != null) return DialTarget(dictated, dictated)
            if (emergencyRequested) {
                return if (profilePhone.isNotBlank()) DialTarget(profileName, profilePhone) else null
            }
            nationalEmergency(contactInput)?.let { return it }
            fromGraph?.let { return it }
            return fromPhonebook
        }

        /** Los servicios de urgencia del país, reconocidos por lo que la persona dijo. */
        internal fun nationalEmergency(contactInput: String): DialTarget? {
            val lower = contactInput.lowercase()
            return when {
                lower.contains("samu") || lower.contains("131") || lower.contains("ambulancia") ->
                    DialTarget("Ambulancia SAMU 131", "131")
                lower.contains("bombero") || lower.contains("132") -> DialTarget("Bomberos 132", "132")
                lower.contains("carabinero") || lower.contains("133") -> DialTarget("Carabineros 133", "133")
                else -> null
            }
        }
    }

    override val name: String = "manage_phone_call"

    override val description: String =
        "Gestiona llamadas telefónicas del celular por voz: contesta llamadas entrantes en altavoz ('answer'), cuelga o rechaza llamadas ('hangup'), consulta quién está llamando ('status') o inicia una llamada hacia un contacto ('call')."

    override val parameterSchemaJson: String = """
    {
        "type": "object",
        "properties": {
            "action": {
                "type": "string",
                "enum": ["answer", "hangup", "status", "call"],
                "description": "Acción a realizar con la llamada: 'answer' (contestar), 'hangup' (colgar/rechazar), 'status' (quién llama), 'call' (iniciar llamada)"
            },
            "contact_name": {
                "type": "string",
                "description": "Nombre de la persona o servicio de emergencia cuando la acción es 'call' (ej: 'hija Carmen', 'SAMU 131')"
            },
            "phone_number": {
                "type": "string",
                "description": "Número dictado por la persona cuando no está en la libreta (ej: '+56 9 8765 4321'). Si viene, es el destino: no se busca ni se cae al contacto de emergencia."
            },
            "emergency_contact": {
                "type": "boolean",
                "description": "True solo cuando la persona autorizó en voz alta marcar al contacto de emergencia guardado en su perfil. No es un último recurso: sin esto no se marca a nadie que no se haya encontrado."
            }
        },
        "required": ["action"]
    }
    """.trimIndent()

    override suspend fun execute(args: Map<String, Any?>): SkillResult {
        val action = args["action"]?.toString()?.lowercase()?.trim() ?: "status"
        val userId = identity.userProfile.value.id
        Log.i(TAG, "Ejecutando PhoneCallSkill con acción: $action")

        return when (action) {
            "answer" -> {
                val callInfo = telephony.incomingCall.value ?: telephony.lastActiveCall
                val answered = telephony.answerCurrentCall()
                if (answered) {
                    val rawCaller = callInfo?.callerName ?: ""
                    val phone = callInfo?.phoneNumber ?: ""

                    // 1. Identificar interlocutor localmente en el grafo relacional
                    val relContact = if (rawCaller.isNotBlank()) relationalGraph.findContactByRoleOrName(rawCaller) else null
                    val contactName = relContact?.contactName ?: rawCaller.ifBlank { "la llamada" }
                    val role = relContact?.relationshipRole ?: ""

                    // 2. Consultar / catalogar en el backend si hay ID de usuario disponible
                    val backendIdentity = if (userId.isNotBlank()) {
                        callRemote.identifyContact(userId, rawCaller, phone)
                    } else null

                    val finalName = backendIdentity?.contactName ?: contactName
                    val finalRole = backendIdentity?.relationshipRole?.takeIf { it.isNotBlank() && it != "Contacto telefónico" } ?: role
                    val recentTopics = backendIdentity?.recentTopics ?: ""
                    val followup = backendIdentity?.suggestedFollowup ?: "Atender tranquilamente la llamada."

                    // 3. Registrar evento en backend de forma asíncrona
                    if (userId.isNotBlank()) {
                        callRemote.logCallEvent(
                            userId = userId,
                            action = "answer",
                            callerName = finalName,
                            phoneNumber = phone,
                            durationSeconds = 0,
                            notes = "Llamada contestada en altavoz por Fifo"
                        )
                    }

                    // 4. Fallback conciso para ejecución offline
                    val spoken = if (finalName != "la llamada" && finalName.isNotBlank()) {
                        "Contestando a $finalName en altavoz."
                    } else {
                        "Contestando la llamada en altavoz."
                    }

                    SkillResult(
                        success = true,
                        spokenFeedback = spoken,
                        data = mapOf(
                            "action" to "answer",
                            "status" to "answered",
                            "caller" to finalName,
                            "caller_name" to finalName,
                            "phone" to phone,
                            "relationship" to finalRole,
                            "recent_context" to recentTopics,
                            "suggested_followup" to followup
                        )
                    )
                } else {
                    SkillResult(
                        success = false,
                        spokenFeedback = "",
                        data = mapOf("action" to "answer", "status" to "no_call", "error" to "no_ringing_call")
                    )
                }
            }

            "hangup" -> {
                val callInfo = telephony.incomingCall.value ?: telephony.lastActiveCall
                telephony.hangupCurrentCall()
                val rawCaller = callInfo?.callerName ?: ""
                val phone = callInfo?.phoneNumber ?: ""

                // 1. Identificar interlocutor localmente
                val relContact = if (rawCaller.isNotBlank()) relationalGraph.findContactByRoleOrName(rawCaller) else null
                val contactName = relContact?.contactName ?: rawCaller.ifBlank { "la llamada" }
                val role = relContact?.relationshipRole ?: ""

                // 2. Consultar o actualizar catalogación en backend
                val backendIdentity = if (userId.isNotBlank() && rawCaller.isNotBlank()) {
                    callRemote.identifyContact(userId, rawCaller, phone)
                } else null

                val finalName = backendIdentity?.contactName ?: contactName
                val finalRole = backendIdentity?.relationshipRole?.takeIf { it.isNotBlank() } ?: role
                val recentTopics = backendIdentity?.recentTopics ?: ""

                // 3. Registrar evento en backend
                if (userId.isNotBlank()) {
                    callRemote.logCallEvent(
                        userId = userId,
                        action = "hangup",
                        callerName = finalName,
                        phoneNumber = phone,
                        durationSeconds = 0,
                        notes = "Llamada finalizada por Fifo"
                    )
                }

                // 4. Fallback conciso
                val spoken = if (finalName != "la llamada" && finalName.isNotBlank()) {
                    "Llamada finalizada con $finalName."
                } else {
                    "Llamada finalizada."
                }

                SkillResult(
                    success = true,
                    spokenFeedback = spoken,
                    data = mapOf(
                        "action" to "hangup",
                        "status" to "hung_up",
                        "caller" to finalName,
                        "caller_name" to finalName,
                        "relationship" to finalRole,
                        "recent_context" to recentTopics,
                        "suggested_followup" to "Preguntar con amabilidad si desea guardar un recordatorio o recado de la llamada"
                    )
                )
            }

            "status" -> {
                val callInfo = telephony.incomingCall.value
                if (callInfo != null && callInfo.isRinging) {
                    val rawCaller = callInfo.callerName
                    val relContact = relationalGraph.findContactByRoleOrName(rawCaller)
                    val backendIdentity = if (userId.isNotBlank()) {
                        callRemote.identifyContact(userId, rawCaller, callInfo.phoneNumber)
                    } else null

                    val finalName = backendIdentity?.contactName ?: (relContact?.contactName ?: rawCaller)
                    val finalRole = backendIdentity?.relationshipRole?.takeIf { it.isNotBlank() && it != "Contacto telefónico" } ?: (relContact?.relationshipRole ?: "")

                    val spoken = if (finalRole.isNotBlank()) {
                        "Tiene una llamada entrante de su $finalRole $finalName. ¿Desea que le conteste en altavoz o que cuelgue?"
                    } else {
                        "Tiene una llamada entrante de $finalName. ¿Desea que conteste en altavoz o prefiere colgar?"
                    }

                    SkillResult(
                        success = true,
                        spokenFeedback = spoken,
                        data = mapOf(
                            "ringing" to true,
                            "caller" to finalName,
                            "caller_name" to finalName,
                            "relationship" to finalRole,
                            "phone" to callInfo.phoneNumber
                        )
                    )
                } else {
                    SkillResult(
                        success = true,
                        spokenFeedback = "En este momento no tiene ninguna llamada sonando.",
                        data = mapOf("ringing" to false)
                    )
                }
            }

            "call" -> {
                val contactInput = args["contact_name"]?.toString()?.trim() ?: "contacto de apoyo"
                val profile = identity.userProfile.value
                val emergencyRequested = args["emergency_contact"] == true ||
                    args["emergency_contact"]?.toString()?.equals("true", ignoreCase = true) == true

                // Lo que la persona dictó es el destino: si hay número marcable no se busca a
                // nadie y, sobre todo, no se cae en el contacto de emergencia del perfil.
                val dictated = normalizeDialedNumber(args["phone_number"]?.toString())

                // El grafo y la libreta solo se consultan cuando el destino todavía no está
                // resuelto: ni lo dictado, ni el contacto de emergencia pedido, ni un servicio
                // nacional cubren ese caso.
                var graphTarget: DialTarget? = null
                var phonebookTarget: DialTarget? = null
                if (dictated == null && !emergencyRequested && nationalEmergency(contactInput) == null) {
                    val relContact = relationalGraph.findContactByRoleOrName(contactInput)
                    if (relContact != null && !relContact.phoneNumber.isNullOrBlank()) {
                        graphTarget = DialTarget(
                            "${relContact.contactName} (${relContact.relationshipRole})",
                            relContact.phoneNumber
                        )
                    }
                    if (graphTarget == null) phonebookTarget = queryPhonebook(contactInput)
                }

                val target = resolveDialTarget(
                    contactInput = contactInput,
                    dictated = dictated,
                    emergencyRequested = emergencyRequested,
                    profileName = profile.emergencyContactName,
                    profilePhone = profile.emergencyContactPhone,
                    fromGraph = graphTarget,
                    fromPhonebook = phonebookTarget
                )

                if (target == null) {
                    Log.w(TAG, "La llamada pedida no tiene destino: $contactInput")
                    return SkillResult(
                        success = false,
                        spokenFeedback = "",
                        data = mapOf(
                            "action" to "call",
                            "status" to "contact_not_found",
                            "error" to "contact_not_found",
                            "detail" to "no se encontró a quién marcar de '$contactInput' y no se marcó a nadie"
                        )
                    )
                }

                val dialerOpened = try {
                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                        data = Uri.parse("tel:${target.phone}")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(dialIntent)
                    true
                } catch (e: Exception) {
                    Log.e(TAG, "Error iniciando llamada: ${e.message}")
                    false
                }

                if (!dialerOpened) {
                    return SkillResult(
                        success = false,
                        spokenFeedback = "",
                        data = mapOf(
                            "action" to "call",
                            "status" to "dialer_unavailable",
                            "error" to "dialer_unavailable",
                            "detail" to "el teléfono no abrió el marcador para ${target.phone}"
                        )
                    )
                }

                if (userId.isNotBlank()) {
                    callRemote.logCallEvent(
                        userId = userId,
                        action = "dialed",
                        callerName = target.name,
                        phoneNumber = target.phone,
                        durationSeconds = 0,
                        notes = "Marcado saliente solicitado por voz: $contactInput"
                    )
                }

                val spoken = if (target.phone.length <= 3) {
                    "Marcando inmediatamente al servicio de urgencia ${target.name}."
                } else {
                    "Marcando a ${target.name} por teléfono. Ya tiene la llamada lista en pantalla."
                }

                SkillResult(
                    success = true,
                    spokenFeedback = spoken,
                    data = mapOf(
                        "action" to "dialed",
                        "status" to if (emergencyRequested) "emergency_contact" else "contact",
                        "name" to target.name,
                        "phone" to target.phone
                    )
                )
            }

            else -> {
                SkillResult(
                    success = false,
                    spokenFeedback = "",
                    data = mapOf("action" to action, "error" to "action_unrecognized")
                )
            }
        }
    }

    /**
     * Lo que haya en la libreta del teléfono con ese nombre. El nombre viaja como argumento
     * parametrizado, nunca pegado al `selection`. Si no hay número legible no hay destino:
     * devolver `null` deja que [resolveDialTarget] decida, y no se inventa un marcador.
     */
    private fun queryPhonebook(contactInput: String): DialTarget? {
        return try {
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val projection = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val selection = "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%$contactInput%")
            context.contentResolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
                val number = if (numIdx >= 0) cursor.getString(numIdx)?.trim() else null
                if (number.isNullOrBlank()) null
                else DialTarget(
                    name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: contactInput else contactInput,
                    phone = number
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error buscando en contactos: ${e.message}")
            null
        }
    }
}
