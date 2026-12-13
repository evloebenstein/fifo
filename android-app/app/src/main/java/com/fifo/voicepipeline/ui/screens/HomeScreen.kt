package com.fifo.voicepipeline.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Cake
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.LocationSearching
import androidx.compose.material.icons.filled.MedicalServices
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.fifo.voicepipeline.pipeline.PipelineState
import com.fifo.voicepipeline.ui.components.CallBanner
import com.fifo.voicepipeline.ui.components.FifoDeviceFinderDialog
import com.fifo.voicepipeline.ui.components.FifoFace
import com.fifo.voicepipeline.ui.state.VoiceUiStateHolder
import com.fifo.voicepipeline.ui.state.fifoStateHolder
import com.fifo.voicepipeline.ui.theme.FifoSpacing
import com.fifo.voicepipeline.ui.theme.FifoTheme

/**
 * Saludo cálido según la hora (costura pura, sin Android ni Compose).
 * Solo el saludo: sin frases de relleno. La prueba `HomeGreetingTest` fija los
 * límites de franja. El nombre real lo añade la pantalla.
 */
internal fun homeGreeting(hourOfDay: Int): String = when (hourOfDay) {
    in 6..11 -> "Buenos días"
    in 12..19 -> "Buenas tardes"
    else -> "Buenas noches"
}

/**
 * Inicio de Fifo (issue #19): una columna calmada con una sola acción principal
 * dominante y divulgación progresiva (≤4 elementos por grupo).
 *
 * Grupos:
 * - **Hablar**: saludo (solo nombre) + hero con una acción primaria (≥56dp) y
 *   dos secundarias menores; banners de llamada/escucha de una línea.
 * - **Hoy**: recordatorios reales (estado vacío honesto + siguiente paso) y la
 *   respiración como una fila opcional.
 * - **Recuerdos**: una sola entrada al diálogo de charlas y recuerdos (CRUD).
 *
 * Todo el color/tipografía/radio/espacio sale de los tokens del sistema de diseño
 * (Material 3 + [FifoSpacing] + [FifoTheme.semantic]); resuelve en claro y oscuro. Los tamaños de componente (hero 56dp por PRODUCT, iconos 20/24dp, cara 72dp) son dp idiomáticos, no tokens.
 * El silencio del micrófono vive en la hoja de voz (accesible desde la acción
 * primaria), no aquí.
 */
@Composable
fun HomeScreen(
    userName: String,
    onStartVoiceChat: () -> Unit,
    onOpenBreathingExercise: () -> Unit,
    isBleConnected: Boolean = false,
    onConnectBle: () -> Unit = {},
    onTalkFromPhone: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val voiceState = fifoStateHolder { graph ->
        VoiceUiStateHolder(
            memory = graph.memory,
            identity = graph.identity,
            telephony = graph.telephony,
            listening = graph.listening,
        )
    }
    val liveReminders by voiceState.reminders.collectAsState()
    val liveConversations by voiceState.conversations.collectAsState()
    val liveMemories by voiceState.memories.collectAsState()
    val incomingCall by voiceState.incomingCall.collectAsState()
    val isContinuousListening by voiceState.isContinuousListening.collectAsState()

    var isConversationsSheetOpen by remember { mutableStateOf(false) }
    var isAddMemoryOpen by remember { mutableStateOf(false) }
    var isFinderOpen by remember { mutableStateOf(false) }
    var selectedHistoryTab by remember { mutableStateOf(0) } // 0: Charlas, 1: Recuerdos

    val conversations = liveConversations
    val memories = liveMemories
    val darkTheme = isSystemInDarkTheme()
    val hour = remember { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = FifoSpacing.lg, vertical = FifoSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(FifoSpacing.lg),
    ) {
        // ── Grupo HABLAR: saludo (solo nombre, sin relleno) ───────────────
        Text(
            text = "${homeGreeting(hour)}, $userName",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )

        // Banner de llamada (compartido con la hoja de voz): una línea calmada.
        CallBanner(
            call = incomingCall,
            onAnswer = { voiceState.answerCall() },
            onHangup = { voiceState.hangupCall() },
        )

        // Banner de escucha continua: una línea calmada + Pausar real.
        if (isContinuousListening) {
            Surface(
                color = FifoTheme.semantic.successContainer,
                contentColor = FifoTheme.semantic.onSuccessContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = FifoSpacing.md, vertical = FifoSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.RecordVoiceOver,
                        contentDescription = null,
                        tint = FifoTheme.semantic.success,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.width(FifoSpacing.sm))
                    Text(
                        text = "Puede hablar sin decir 'Fifo'.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FifoTheme.semantic.onSuccessContainer,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { voiceState.stopContinuousListening() },
                        modifier = Modifier.height(FifoSpacing.minTouchTarget),
                    ) {
                        Text(
                            text = "Pausar",
                            style = MaterialTheme.typography.labelLarge,
                            color = FifoTheme.semantic.onSuccessContainer,
                        )
                    }
                }
            }
        }

        // Hero: una acción primaria dominante + dos secundarias menores.
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(FifoSpacing.lg),
                verticalArrangement = Arrangement.spacedBy(FifoSpacing.md),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = FifoSpacing.md),
                        verticalArrangement = Arrangement.spacedBy(FifoSpacing.xs),
                    ) {
                        Text(
                            text = if (isBleConnected) "Su Fifo está listo" else "Encienda su Fifo",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        Text(
                            text = if (isBleConnected) {
                                "Diga 'Fifo' cuando quiera hablar, o toque el botón."
                            } else {
                                "Encienda el robot y toque el botón para conversar."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    FifoFace(
                        size = 72.dp,
                        isDarkTheme = darkTheme,
                        state = if (!isBleConnected) PipelineState.DISCONNECTED else PipelineState.IDLE,
                    )
                }

                // Acción principal: grande (≥56dp), llena, a la altura del pulgar.
                Button(
                    onClick = if (!isBleConnected) onConnectBle else onStartVoiceChat,
                    shape = MaterialTheme.shapes.large,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(
                        imageVector = if (!isBleConnected) Icons.Default.Bluetooth else Icons.Default.RecordVoiceOver,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.width(FifoSpacing.sm))
                    Text(
                        text = if (!isBleConnected) "Conectar con Fifo" else "Hablar con Fifo",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }

                // Secundarias (solo sin conectar): menores, mismo acento de marca.
                if (!isBleConnected) {
                    OutlinedButton(
                        onClick = onTalkFromPhone,
                        shape = MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier.fillMaxWidth().height(FifoSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Default.PhoneAndroid, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(FifoSpacing.sm))
                        Text("Por celular", style = MaterialTheme.typography.labelLarge)
                    }
                    OutlinedButton(
                        onClick = { isFinderOpen = true },
                        shape = MaterialTheme.shapes.medium,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier.fillMaxWidth().height(FifoSpacing.minTouchTarget),
                    ) {
                        Icon(Icons.Default.LocationSearching, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(FifoSpacing.sm))
                        Text("¿Dónde está?", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        // ── Grupo HOY: recordatorios reales + respiración opcional ────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Recordatorios",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                shape = MaterialTheme.shapes.extraSmall,
            ) {
                Text(
                    text = "${liveReminders.count { !it.isCompleted }} activos",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = FifoSpacing.sm, vertical = FifoSpacing.xs),
                )
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(FifoSpacing.md),
                verticalArrangement = Arrangement.spacedBy(FifoSpacing.sm),
            ) {
                if (liveReminders.isEmpty()) {
                    Text(
                        text = "Sin recordatorios pendientes. Pídale a Fifo: 'Recuérdame tomar mi medicina'.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    liveReminders.forEach { item ->
                        val icon = when (item.category) {
                            "medication" -> Icons.Default.Favorite
                            "family" -> Icons.Default.Phone
                            "health" -> Icons.Outlined.Air
                            "sport" -> Icons.Default.FitnessCenter
                            else -> Icons.Outlined.Schedule
                        }
                        ReminderRow(
                            icon = icon,
                            title = item.title,
                            subtitle = "${item.timeStr} hrs · ${item.createdAt}",
                            completed = item.isCompleted,
                        )
                    }
                }
            }
        }

        // Respiración: una fila opcional, duración honesta (sin minutos inventados).
        Surface(
            onClick = onOpenBreathingExercise,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(FifoSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Outlined.Air,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(modifier = Modifier.width(FifoSpacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Baje el ritmo",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Respiración guiada para relajarse, a su ritmo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = "Abrir ejercicio de respiración",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
        }

        // ── Grupo RECUERDOS: una sola entrada al diálogo (CRUD completo) ──
        Surface(
            onClick = { isConversationsSheetOpen = true },
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(FifoSpacing.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.BookmarkBorder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(modifier = Modifier.width(FifoSpacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Charlas y recuerdos",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${memories.size} ${if (memories.size == 1) "recuerdo" else "recuerdos"} · " +
                            "${conversations.size} ${if (conversations.size == 1) "charla" else "charlas"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = "Ver charlas y recuerdos",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(24.dp),
                )
            }
        }
    }

    // ══════════════════════════════════════════════════════════
    // ── DIÁLOGO DE CHARLAS Y RECUERDOS (CRUD real, una sola fuente) ──
    // ══════════════════════════════════════════════════════════
    if (isConversationsSheetOpen) {
        Dialog(onDismissRequest = { isConversationsSheetOpen = false }) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.85f)
                    .padding(vertical = FifoSpacing.md),
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(FifoSpacing.lg)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Charlas y recuerdos",
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Su historial con Fifo",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { isConversationsSheetOpen = false },
                            modifier = Modifier.size(FifoSpacing.minTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Cerrar",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(FifoSpacing.md))

                    // Pestañas Charlas / Recuerdos (tonales, sin sombra decorativa).
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.shapes.small)
                            .padding(FifoSpacing.xs),
                    ) {
                        HistoryTab(
                            label = "Charlas (${conversations.size})",
                            selected = selectedHistoryTab == 0,
                            onClick = { selectedHistoryTab = 0 },
                            modifier = Modifier.weight(1f),
                        )
                        HistoryTab(
                            label = "Recuerdos (${memories.size})",
                            selected = selectedHistoryTab == 1,
                            onClick = { selectedHistoryTab = 1 },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(modifier = Modifier.height(FifoSpacing.md))

                    Column(
                        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(FifoSpacing.md),
                    ) {
                        if (selectedHistoryTab == 0) {
                            if (conversations.isEmpty()) {
                                Text(
                                    text = "No tiene charlas guardadas. Converse con Fifo y se guardarán aquí.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                conversations.forEach { conv ->
                                    Column(verticalArrangement = Arrangement.spacedBy(FifoSpacing.xs)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = conv.title,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                                Text(
                                                    text = "${conv.date} · ${conv.duration}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                            IconButton(
                                                onClick = { voiceState.removeConversation(conv.id) },
                                                modifier = Modifier.size(FifoSpacing.minTouchTarget),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.DeleteOutline,
                                                    contentDescription = "Borrar esta charla",
                                                    tint = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        }
                                        Text(
                                            text = conv.summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = conv.tag,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = { isAddMemoryOpen = true },
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth().height(FifoSpacing.minTouchTarget),
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(modifier = Modifier.width(FifoSpacing.sm))
                                Text("Añadir un recuerdo", style = MaterialTheme.typography.labelLarge)
                            }

                            if (memories.isEmpty()) {
                                Text(
                                    text = "Fifo aún no tiene recuerdos. Añada uno o converse con Fifo.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                memories.forEach { mem ->
                                    Row(verticalAlignment = Alignment.Top) {
                                        MemoryVectorIcon(
                                            tagOrEmoji = mem.emoji.ifBlank { mem.title },
                                            modifier = Modifier.size(24.dp),
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                        Spacer(modifier = Modifier.width(FifoSpacing.sm))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = mem.title,
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = mem.detail,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                text = mem.learnedDate,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        IconButton(
                                            onClick = { voiceState.removeMemory(mem.id) },
                                            modifier = Modifier.size(FifoSpacing.minTouchTarget),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Borrar recuerdo",
                                                tint = MaterialTheme.colorScheme.error,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════
    // ── DIÁLOGO PARA AÑADIR UN RECUERDO (addMemory real) ───────
    // ══════════════════════════════════════════════════════════
    if (isAddMemoryOpen) {
        var newTitle by remember { mutableStateOf("") }
        var newDetail by remember { mutableStateOf("") }

        Dialog(onDismissRequest = { isAddMemoryOpen = false }) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth().padding(vertical = FifoSpacing.md),
            ) {
                Column(
                    modifier = Modifier.padding(FifoSpacing.lg),
                    verticalArrangement = Arrangement.spacedBy(FifoSpacing.md),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Nuevo recuerdo",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        IconButton(
                            onClick = { isAddMemoryOpen = false },
                            modifier = Modifier.size(FifoSpacing.minTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Salir sin guardar",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    Text(
                        text = "Fifo guardará este dato para sus conversaciones.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(FifoSpacing.xs)) {
                        Text(
                            text = "Título del recuerdo",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        OutlinedTextField(
                            value = newTitle,
                            onValueChange = { newTitle = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(FifoSpacing.xs)) {
                        Text(
                            text = "Detalle (opcional)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        OutlinedTextField(
                            value = newDetail,
                            onValueChange = { newDetail = it },
                            textStyle = MaterialTheme.typography.bodyMedium,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().height(120.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(FifoSpacing.touchTargetGap),
                    ) {
                        OutlinedButton(
                            onClick = { isAddMemoryOpen = false },
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.weight(1f).height(FifoSpacing.minTouchTarget),
                        ) {
                            Text("Cancelar", style = MaterialTheme.typography.labelLarge)
                        }
                        Button(
                            onClick = {
                                if (newTitle.isNotBlank()) {
                                    voiceState.addMemory(
                                        emoji = "idea",
                                        title = newTitle.trim(),
                                        detail = newDetail.trim().ifEmpty { newTitle.trim() },
                                    )
                                    isAddMemoryOpen = false
                                }
                            },
                            shape = MaterialTheme.shapes.small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp),
                            modifier = Modifier.weight(1f).height(FifoSpacing.minTouchTarget),
                        ) {
                            Text("Guardar", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }

    // Buscador del robot Fifo (diálogo real, sin cambios).
    if (isFinderOpen) {
        FifoDeviceFinderDialog(
            onDismiss = { isFinderOpen = false },
            onScanBle = {
                isFinderOpen = false
                onStartVoiceChat()
            },
        )
    }
}

/** Pestaña tonal del historial (sin sombra decorativa). */
@Composable
private fun HistoryTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.extraSmall,
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        contentColor = if (selected) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = modifier,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(vertical = FifoSpacing.sm),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

/** Fila de recordatorio plana (sin tarjeta anidada): icono + texto + estado. */
@Composable
private fun ReminderRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    completed: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(FifoSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(FifoSpacing.sm))
        Text(
            text = if (completed) "Listo" else "Pendiente",
            style = MaterialTheme.typography.bodySmall,
            color = if (completed) {
                FifoTheme.semantic.success
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
    }
}

/**
 * Icono vectorial accesible para recuerdos en lugar de emojis de sistema.
 * (El residuo de copy fabricado de artes marciales se eliminó en issue #19.)
 */
@Composable
private fun MemoryVectorIcon(
    tagOrEmoji: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
) {
    val low = tagOrEmoji.lowercase()
    val icon = when {
        low.contains("deport") || low.contains("entren") || low.contains("ejercic") || low.contains("🥋") -> Icons.Default.FitnessCenter
        low.contains("salud") || low.contains("medic") || low.contains("pastill") || low.contains("remedi") || low.contains("💊") -> Icons.Default.MedicalServices
        low.contains("idea") || low.contains("pensam") || low.contains("💡") -> Icons.Default.Lightbulb
        low.contains("lugar") || low.contains("ciudad") || low.contains("viaje") || low.contains("📍") -> Icons.Default.LocationOn
        low.contains("cocin") || low.contains("comid") || low.contains("recet") || low.contains("pan") || low.contains("🥐") -> Icons.Default.Restaurant
        low.contains("musica") || low.contains("canto") || low.contains("radio") -> Icons.Default.MusicNote
        low.contains("cumple") || low.contains("fiest") || low.contains("🎂") -> Icons.Default.Cake
        else -> Icons.Default.BookmarkBorder
    }
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint,
        modifier = modifier,
    )
}