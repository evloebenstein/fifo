package com.fifo.voicepipeline.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.fifo.voicepipeline.network.ProvisioningState
import com.fifo.voicepipeline.ui.theme.FifoColors

@Composable
fun BleProvisioningDialog(
    provisioningState: ProvisioningState,
    defaultSsid: String,
    defaultPass: String,
    onDismiss: () -> Unit,
    onStartProvisioning: (String, String) -> Unit
) {
    var ssid by remember { mutableStateOf(defaultSsid) }
    var pass by remember { mutableStateOf(defaultPass) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = FifoColors.DarkBackground,
            modifier = Modifier.padding(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Configurar ESP32 por Bluetooth",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "El teléfono buscará 'FIFO-ESP32' y le enviará el nombre y clave de tu red o hotspot.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8),
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(20.dp))

                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("Nombre Wi-Fi / Hotspot (SSID)", color = Color(0xFF94A3B8)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = FifoColors.DarkInputBg,
                        unfocusedContainerColor = FifoColors.DarkInputBg,
                        focusedBorderColor = FifoColors.BlueAccent,
                        unfocusedBorderColor = FifoColors.DarkInputBorder,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it },
                    label = { Text("Contraseña", color = Color(0xFF94A3B8)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = FifoColors.DarkInputBg,
                        unfocusedContainerColor = FifoColors.DarkInputBg,
                        focusedBorderColor = FifoColors.BlueAccent,
                        unfocusedBorderColor = FifoColors.DarkInputBorder,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(16.dp))

                // Estado del proceso: una sola fila por etapa y un solo indicador (issue #36).
                // `Scanning` sí tiene un fin conocido (BleProvisioner.SCAN_TIMEOUT_MS = 10 s),
                // así que se anuncia con texto y plazo en lugar de rueda. `Connecting` y
                // `Sending` esperan al ESP32 sin plazo: ahí el indicador es honesto.
                when (provisioningState) {
                    is ProvisioningState.Scanning -> ProvisioningStage(
                        label = "Buscando FIFO-ESP32 por Bluetooth (hasta 10 s)",
                        color = FifoColors.BlueAccent,
                        spinner = false
                    )
                    is ProvisioningState.Connecting -> ProvisioningStage(
                        label = "Conectando al ESP32",
                        color = FifoColors.StatusProcessing,
                        spinner = true
                    )
                    is ProvisioningState.Sending -> ProvisioningStage(
                        label = "Enviando credenciales por Bluetooth",
                        color = FifoColors.StatusListening,
                        spinner = true
                    )
                    is ProvisioningState.Success -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = FifoColors.StatusListening, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("¡Credenciales guardadas con éxito!", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = FifoColors.StatusListening)
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("El ESP32 se está conectando a tu red.", fontSize = 11.sp, color = Color(0xFF94A3B8))
                    }
                    is ProvisioningState.Error -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Error, contentDescription = null, tint = FifoColors.StatusError, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(provisioningState.message, fontSize = 12.sp, color = FifoColors.StatusError, textAlign = TextAlign.Center)
                        }
                    }
                    ProvisioningState.Idle -> {}
                }

                Spacer(modifier = Modifier.height(20.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(if (provisioningState is ProvisioningState.Success) "Cerrar" else "Cancelar", color = Color(0xFF94A3B8))
                    }
                    if (provisioningState !is ProvisioningState.Success) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { onStartProvisioning(ssid, pass) },
                            enabled = ssid.isNotBlank() &&
                                    provisioningState !is ProvisioningState.Scanning &&
                                    provisioningState !is ProvisioningState.Connecting &&
                                    provisioningState !is ProvisioningState.Sending,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FifoColors.DarkButtonPrimary,
                                contentColor = FifoColors.DarkButtonText
                            )
                        ) {
                            Text("Enviar al ESP32", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Fila de etapa del aprovisionamiento: la etiqueta dice qué está pasando y la rueda solo
 * aparece cuando el trabajo no tiene un fin conocido. Única llamada a
 * `CircularProgressIndicator` del diálogo.
 */
@Composable
private fun ProvisioningStage(
    label: String,
    color: Color,
    spinner: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        if (spinner) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                color = color,
                strokeWidth = 2.dp
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            textAlign = TextAlign.Center
        )
    }
}
