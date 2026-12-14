package com.fifo.voicepipeline.ui.components

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log

private const val TAG = "MicPermissionSettings"

/**
 * Acceso directo a la pantalla de ajustes de la app de Fifo, donde Android permite
 * cambiar el permiso de micrófono a «Permitir siempre» (issue #36).
 *
 * Existe una sola vez a propósito: antes cada superficie abría Ajustes con su propia
 * copia del `Intent`. El sistema nunca concede ese nivel de permiso por código, así que
 * lo único que puede hacer la app es llevar al usuario al interruptor correcto.
 */
internal fun Context.openFifoAppSettings() {
    val launched = runCatching {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
    }.isSuccess
    if (!launched) {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
            )
        }.onFailure { Log.w(TAG, "No se pudo abrir Ajustes: ${it.message}") }
    }
}
