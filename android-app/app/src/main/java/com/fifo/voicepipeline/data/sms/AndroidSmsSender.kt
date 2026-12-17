package com.fifo.voicepipeline.data.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import androidx.core.content.ContextCompat

/**
 * Qué pasó al intentar un envío. Es un hecho para el modelo, no una frase: la
 * skill lo entrega como payload y quien lo redacta es el LLM (#46 4d).
 */
enum class SmsSendOutcome {
    /** El módem aceptó el mensaje completo. */
    SENT,

    /** Falta el permiso `SEND_SMS`: no se intentó nada. */
    PERMISSION_DENIED,

    /** El destino o el texto venían vacíos: no hay mensaje que mandar. */
    INVALID_ARGUMENT,

    /** El teléfono no expuso módem de SMS. */
    NO_MODEM,

    /** El módem rechazó el envío. */
    FAILED,
}

/**
 * Costura de envío de SMS.
 *
 * No es la dueño de la decisión de mandar: solo entrega el mensaje al teléfono y
 * devuelve qué pasó. Producción usa [AndroidSmsSender]; las pruebas inyectan un
 * doble que registra el destino sin tocar Android (ADR-0051).
 */
fun interface SmsSenderPort {
    /** Intenta el envío. Nunca lanza: el fallo vuelve como [SmsSendOutcome]. */
    fun send(phoneNumber: String, message: String): SmsSendOutcome
}

/**
 * Envía por `SmsManager`, el único módem de mensajes del teléfono.
 *
 * Un mensaje largo se parte en tramos como hace el propio `SmsManager`: lo que
 * importa es que el texto completo salga, no cuántos tramos lleva. Sin permiso no
 * se intenta nada: devuelve [SmsSendOutcome.PERMISSION_DENIED] en vez de fallar en
 * silencio dentro del módem.
 */
class AndroidSmsSender(
    private val context: Context,
    private val permissionChecker: () -> Boolean = {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
    }
) : SmsSenderPort {

    override fun send(phoneNumber: String, message: String): SmsSendOutcome {
        if (phoneNumber.isBlank() || message.isBlank()) return SmsSendOutcome.INVALID_ARGUMENT
        if (!permissionChecker()) return SmsSendOutcome.PERMISSION_DENIED

        val manager = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
        } catch (e: Exception) {
            null
        }
        if (manager == null) return SmsSendOutcome.NO_MODEM

        return try {
            val parts = manager.divideMessage(message)
            if (parts.size <= 1) {
                manager.sendTextMessage(phoneNumber, null, message, null, null)
            } else {
                manager.sendMultipartTextMessage(phoneNumber, null, parts, null, null)
            }
            SmsSendOutcome.SENT
        } catch (e: Exception) {
            SmsSendOutcome.FAILED
        }
    }
}