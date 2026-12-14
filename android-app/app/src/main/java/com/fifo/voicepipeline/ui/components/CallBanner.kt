package com.fifo.voicepipeline.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.PhoneInTalk
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fifo.voicepipeline.ui.model.IncomingCallInfo
import com.fifo.voicepipeline.ui.theme.FifoSpacing
import com.fifo.voicepipeline.ui.theme.FifoTheme

/**
 * Fase visible del banner de llamada (costura pura, sin Compose ni Android).
 *
 * Una sola fuente de verdad para decidir qué pinta [CallBanner]: sin llamada,
 * timbrando o en curso. La prueba `CallBannerTest` fija este mapeo.
 */
enum class CallBannerPhase { NONE, RINGING, ACTIVE }

/** Mapea la llamada entrante del coordinador a la fase del banner. */
internal fun callBannerPhase(call: IncomingCallInfo?): CallBannerPhase = when {
    call == null -> CallBannerPhase.NONE
    call.isRinging -> CallBannerPhase.RINGING
    else -> CallBannerPhase.ACTIVE
}

/**
 * Banner de llamada compartido por `HomeScreen` y `VoiceInteractionSheet`
 * (issue #19): una sola línea calmada y las acciones reales de telefonía.
 *
 * Consume los roles del esquema Material 3 (error/éxito semántico) para que
 * resuelva igual en claro y en oscuro; no duplica la lógica de contestar/colgar
 * (delega en los callbacks del *state holder*). Los colores de telefonía son
 * semánticos de estado, no un segundo acento de marca.
 */
@Composable
fun CallBanner(
    call: IncomingCallInfo?,
    onAnswer: () -> Unit,
    onHangup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val phase = callBannerPhase(call)
    if (phase == CallBannerPhase.NONE || call == null) return

    val isRinging = phase == CallBannerPhase.RINGING
    val container = if (isRinging) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        FifoTheme.semantic.successContainer
    }
    val onContainer = if (isRinging) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        FifoTheme.semantic.onSuccessContainer
    }
    val accent = if (isRinging) {
        MaterialTheme.colorScheme.error
    } else {
        FifoTheme.semantic.success
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = container,
        contentColor = onContainer,
    ) {
        Column(
            modifier = Modifier.padding(FifoSpacing.md),
            verticalArrangement = Arrangement.spacedBy(FifoSpacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isRinging) Icons.Default.Call else Icons.Default.PhoneInTalk,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(modifier = Modifier.width(FifoSpacing.sm))
                Text(
                    text = if (isRinging) {
                        "Llamada de ${call.callerName}"
                    } else {
                        "En llamada con ${call.callerName}"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = onContainer,
                    modifier = Modifier.weight(1f),
                )
            }

            if (isRinging) {
                Text(
                    text = "Diga 'Fifo contesta' o 'Fifo cuelga'.",
                    style = MaterialTheme.typography.bodySmall,
                    color = onContainer,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(FifoSpacing.touchTargetGap),
                ) {
                    Button(
                        onClick = onAnswer,
                        shape = MaterialTheme.shapes.small,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FifoTheme.semantic.success,
                            contentColor = FifoTheme.semantic.onSuccess,
                        ),
                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                        modifier = Modifier.weight(1f).height(FifoSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Default.PhoneInTalk, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(FifoSpacing.xs))
                        Text("Contestar", style = MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = onHangup,
                        shape = MaterialTheme.shapes.small,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
                        modifier = Modifier.weight(1f).height(FifoSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Default.CallEnd, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(FifoSpacing.xs))
                        Text("Colgar", style = MaterialTheme.typography.labelLarge)
                    }
                }
            } else {
                Button(
                    onClick = onHangup,
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                    modifier = Modifier.fillMaxWidth().height(FifoSpacing.minTouchTarget),
                ) {
                    Icon(Icons.Default.CallEnd, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(FifoSpacing.sm))
                    Text("Colgar", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}