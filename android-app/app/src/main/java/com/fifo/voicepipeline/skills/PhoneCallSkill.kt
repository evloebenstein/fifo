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
                val lower = contactInput.lowercase()

                // Lo que la persona dictó es el destino: si hay número marcable no se busca a
                // nadie y, sobre todo, no se cae en el contacto de emergencia del perfil.
                val dictated = normalizeDialedNumber(args["phone_number"]?.toString())

                var resolvedContactName = dictated ?: profile.emergencyContactName
                var phoneNumber = dictated ?: when {
                    lower.contains("samu") || lower.contains("131") || lower.contains("ambulancia") -> {
                        resolvedContactName = "Ambulancia SAMU 131"
                        "131"
                    }
                    lower.contains("bombero") || lower.contains("132") -> {
                        resolvedContactName = "Bomberos 132"
                        "132"
                    }
                    lower.contains("carabinero") || lower.contains("133") -> {
                        resolvedContactName = "Carabineros 133"
                        "133"
                    }
                    else -> ""
                }

                // Si no es un servicio de emergencia nacional, consultar el Grafo Relacional de Fifo
                if (phoneNumber.isBlank()) {
                    val relContact = relationalGraph.findContactByRoleOrName(contactInput)
                    if (relContact != null && !relContact.phoneNumber.isNullOrBlank()) {
                        resolvedContactName = "${relContact.contactName} (${relContact.relationshipRole})"
                        phoneNumber = relContact.phoneNumber
                    }
                }

                // Si no se encontró en el grafo relacional, buscar en la libreta del sistema telefónico
                if (phoneNumber.isBlank()) {
                    try {
                        val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                        val projection = arrayOf(
                            android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                        )
                        val selection = "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
                        val selectionArgs = arrayOf("%$contactInput%")
                        context.contentResolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val nameIdx = cursor.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                                val numIdx = cursor.getColumnIndex(android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER)
                                if (nameIdx >= 0) resolvedContactName = cursor.getString(nameIdx)
                                if (numIdx >= 0) phoneNumber = cursor.getString(numIdx)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Error buscando en contactos: ${e.message}")
                    }

                    if (phoneNumber.isBlank()) {
                        resolvedContactName = profile.emergencyContactName
                        phoneNumber = profile.emergencyContactPhone
                    }
                }

                try {
                    val dialIntent = Intent(Intent.ACTION_DIAL).apply {
                        data = Uri.parse("tel:$phoneNumber")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(dialIntent)
                } catch (e: Exception) {
                    Log.e(TAG, "Error iniciando llamada: ${e.message}")
                }

                if (userId.isNotBlank()) {
                    callRemote.logCallEvent(
                        userId = userId,
                        action = "dialed",
                        callerName = resolvedContactName,
                        phoneNumber = phoneNumber,
                        durationSeconds = 0,
                        notes = "Marcado saliente solicitado por voz: $contactInput"
                    )
                }

                val spoken = if (phoneNumber.length <= 3) {
                    "Marcando inmediatamente al servicio de urgencia $resolvedContactName."
                } else {
                    "Marcando a $resolvedContactName por teléfono. Ya tiene la llamada lista en pantalla."
                }

                SkillResult(
                    success = true,
                    spokenFeedback = spoken,
                    data = mapOf(
                        "action" to "dialed",
                        "target" to contactInput,
                        "name" to resolvedContactName,
                        "phone" to phoneNumber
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
}
