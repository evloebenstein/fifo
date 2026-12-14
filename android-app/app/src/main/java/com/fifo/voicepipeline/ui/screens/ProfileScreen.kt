package com.fifo.voicepipeline.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.fifo.voicepipeline.pipeline.session.VoiceIdentitySettings
import com.fifo.voicepipeline.pipeline.session.VoiceProfile
import com.fifo.voicepipeline.proactive.ProactiveIdeationSettings
import com.fifo.voicepipeline.ui.components.FifoFace
import com.fifo.voicepipeline.ui.components.openFifoAppSettings
import com.fifo.voicepipeline.ui.copy.FifoMicPermissionCopy
import com.fifo.voicepipeline.ui.state.ProfileStateHolder
import com.fifo.voicepipeline.ui.state.fifoStateHolder
import com.fifo.voicepipeline.ui.theme.FifoColors
import com.fifo.voicepipeline.ui.model.UserSocialPost
import com.fifo.voicepipeline.ui.model.FifoTasteStory
import kotlinx.coroutines.launch

/** Pestañas de contenido estilo Instagram en el perfil */
private enum class ProfileTab {
    POSTS,
    TASTES
}

/**
 * Pantalla de Perfil estilo Instagram para "Tu Amigo Fifo":
 * - Encabezado estilo Instagram con métricas de bienestar (Charlas, Días juntos, Recuerdos).
 * - Biografía cálida generada y actualizada automáticamente por Fifo a partir de las charlas.
 * - Gustos e intereses reconocidos por Fifo en pastillas interactivas.
 * - Botón "Editar perfil" grande y táctil (para cambiar datos o gustos).
 * - Botón "Configurar app" grande y accesible.
 * - Pestañas de "Conversaciones pasadas" y "Recuerdos de Fifo" para ver cómo se adapta a ti.
 * - Pantalla de configuraciones simplificada al 100% para personas adultas mayores.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileScreen(
    currentName: String,
    onLogout: () -> Unit,
    onReopenSetup: () -> Unit = {},
    isBleConnected: Boolean = false,
    onConnectBle: () -> Unit = {},
    isAwake: Boolean = false,
    onWakeUp: () -> Unit = {},
    onSleep: () -> Unit = {},
    currentGroqKey: String = "",
    onSaveGroqKey: (String) -> Unit = {},
    onTestGroqKey: (suspend (String) -> Pair<Boolean, String>)? = null,
    isMicMuted: Boolean = false,
    onToggleMicMute: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var isSettingsOpen by remember { mutableStateOf(false) }
    var isEditProfileOpen by remember { mutableStateOf(false) }
    var isCreatePostOpen by remember { mutableStateOf(false) }
    var postToDelete by remember { mutableStateOf<UserSocialPost?>(null) }
    // Issue #36: quitar un gusto es reversible (Fifo lo vuelve a aprender de las charlas),
    // así que el ✕ lo quita directo y deja una línea para devolverlo. Sin diálogo.
    var tasteUndo by remember { mutableStateOf<FifoTasteStory?>(null) }

    // Proyección de solo lectura de los módulos de identidad, memoria y comunidad
    val profileState = fifoStateHolder { graph ->
        ProfileStateHolder(
            session = graph.session,
            identity = graph.identity,
            memory = graph.memory,
            community = graph.community
        )
    }
    val userProfileState by profileState.userProfile.collectAsState()
    val tastesState by profileState.tastes.collectAsState()
    val storiesState by profileState.tasteStories.collectAsState()
    val postsState by profileState.socialPosts.collectAsState()

    // Datos del perfil (se inicializan con el repositorio o parámetro)
    var name by remember { mutableStateOf(userProfileState.fullName) }
    var username by remember { mutableStateOf(userProfileState.username) }
    var birthDate by remember { mutableStateOf(userProfileState.birthDate) }
    var age by remember { mutableStateOf(userProfileState.estimatedAge.toString()) }
    var gender by remember { mutableStateOf(userProfileState.genderIdentity) }
    var location by remember { mutableStateOf(userProfileState.city) }

    // Gustos reconocidos
    var interests by remember { mutableStateOf(tastesState) }

    // Biografía generada por Fifo
    var bioText by remember { mutableStateOf(userProfileState.bioAi) }

    // Sincronización en vivo: cuando el robot Fifo ejecuta cambios por voz o BD, la UI se actualiza sola
    LaunchedEffect(userProfileState) {
        name = userProfileState.fullName
        username = userProfileState.username
        birthDate = userProfileState.birthDate
        age = userProfileState.estimatedAge.toString()
        gender = userProfileState.genderIdentity
        location = userProfileState.city
        bioText = userProfileState.bioAi
    }

    LaunchedEffect(tastesState) {
        interests = tastesState
    }

    // Pestaña activa en el perfil (Mis Publicaciones vs Gustos en Detalle)
    var selectedTab by remember { mutableStateOf(ProfileTab.POSTS) }

    val displayName = userProfileState.fullName.split(" ").firstOrNull()?.ifBlank { null }
        ?: currentName.split(" ").firstOrNull()?.ifBlank { null }
        ?: "Tú"
    val displayAge = userProfileState.estimatedAge.takeIf { it > 0 } ?: (age.toIntOrNull() ?: 0)

    val myName = userProfileState.fullName.ifBlank { currentName }
    val myPosts = remember(postsState, myName) {
        if (myName.isBlank()) emptyList()
        else postsState.filter { it.author.equals(myName, ignoreCase = true) }
    }

    // Publicaciones realizadas por el usuario (se ven en su perfil y en Fifo Amigos)
    var userPosts by remember(myPosts) {
        mutableStateOf(myPosts)
    }

    // Historias y gustos en detalle curados por Fifo a partir de las charlas cotidianas (sin datos sensibles)
    var tasteStories by remember(storiesState) {
        mutableStateOf(storiesState)
    }

    LaunchedEffect(myPosts) {
        userPosts = myPosts
    }

    LaunchedEffect(storiesState) {
        tasteStories = storiesState
    }

    // Configuraciones amigables para personas mayores
    var fifoVolume by remember { mutableStateOf("Normal") }
    var fifoSpeechRate by remember { mutableStateOf("Pausado") }
    var textSizeSelection by remember { mutableStateOf("Grande") }
    var highContrast by remember { mutableStateOf(false) }
    var nightQuietHours by remember { mutableStateOf(true) }

    // Opciones técnicas avanzadas colapsables
    var isAdvancedTechOpen by remember { mutableStateOf(false) }
    var groqInput by remember { mutableStateOf(currentGroqKey) }
    var isTestingKey by remember { mutableStateOf(false) }
    var testResultText by remember { mutableStateOf<String?>(null) }
    var testResultSuccess by remember { mutableStateOf(false) }
    var keySavedSuccess by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()

    // ── Reconocimiento de voz (ADR-0048) ─────────────────────────
    val identityContext = androidx.compose.ui.platform.LocalContext.current
    var voiceConsent by remember { mutableStateOf(VoiceIdentitySettings.hasConsent(identityContext)) }
    var voiceProfiles by remember { mutableStateOf<List<VoiceProfile>>(emptyList()) }
    var isVoiceBusy by remember { mutableStateOf(false) }
    var voiceDeleteDone by remember { mutableStateOf(false) }
    var showVoiceDeleteDialog by remember { mutableStateOf(false) }
    val isVoiceModelReady = VoiceIdentitySettings.isEnrollmentAvailable

    // Compañía espontánea (issue #23): opt-in, apagado por defecto. Misma
    // SharedPreferences y mismo estilo que el consentimiento de voz.
    var proactiveIdeasConsent by remember { mutableStateOf(ProactiveIdeationSettings.hasConsent(identityContext)) }

    LaunchedEffect(voiceConsent) {
        isVoiceBusy = true
        voiceProfiles = if (voiceConsent) {
            runCatching { VoiceIdentitySettings.store(identityContext).loadAll() }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }
        isVoiceBusy = false
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(FifoColors.LightBackground)
            .padding(horizontal = 20.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(modifier = Modifier.height(24.dp))

        if (isSettingsOpen) {
            // ══════════════════════════════════════════════════════════
            // ── VISTA DE CONFIGURACIONES SENCILLA PARA PERSONAS ADULTAS ──
            // ══════════════════════════════════════════════════════════
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { isSettingsOpen = false },
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowBack,
                        contentDescription = "Volver al perfil",
                        tint = FifoColors.NavyPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column {
                    Text(
                        text = "Configuración fácil",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.LightTextPrimary
                    )
                    Text(
                        text = "Ajusta Fifo para que te sientas muy a gusto.",
                        fontSize = 13.sp,
                        color = FifoColors.LightTextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 1. Tarjeta Robot Fifo (Estado claro sin tecnicismos)
            Surface(
                color = FifoColors.HeroBlueCard,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FifoFace(size = 54.dp, isDarkTheme = false)
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isBleConnected) "Tu robot Fifo está conectado" else "Tu robot Fifo está en reposo",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (isBleConnected) "Listo para escucharte y conversar." else "Enciende tu robot y conéctalo para hablar.",
                            fontSize = 13.sp,
                            color = FifoColors.NavyPrimary.copy(alpha = 0.85f)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = onConnectBle,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isBleConnected) FifoColors.NavyPrimary else FifoColors.BlueAccentDark
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = if (isBleConnected) Icons.Default.Check else Icons.Default.Bluetooth,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (isBleConnected) "Robot Conectado" else "Conectar Robot",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Acceso al Asistente de configuración de Fifo
            Surface(
                onClick = onReopenSetup,
                color = FifoColors.BlueSoftPill,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FifoFace(size = 36.dp, isDarkTheme = false)
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Asistente de configuración de Fifo",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Preguntas sobre cumpleaños, identidad y primeros gustos.",
                            fontSize = 12.sp,
                            color = FifoColors.LightTextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ArrowForward,
                        contentDescription = null,
                        tint = FifoColors.NavyPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 2. Volumen y Sonido de Fifo
            Text(
                text = "Sonido y Voz de Fifo",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(
                        text = "¿Qué tan fuerte quieres escuchar a Fifo?",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Suave", "Normal", "Alto").forEach { volOpt ->
                            val isSel = fifoVolume == volOpt
                            Surface(
                                onClick = { fifoVolume = volOpt },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSel) FifoColors.BlueSoftPill else Color(0xFFF8FAFC),
                                border = androidx.compose.foundation.BorderStroke(
                                    if (isSel) 2.dp else 1.dp,
                                    if (isSel) FifoColors.NavyPrimary else FifoColors.LightCardBorder
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                ) {
                                    Text(
                                        text = volOpt,
                                        fontSize = 14.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) FifoColors.NavyPrimary else FifoColors.LightTextPrimary
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = Color(0xFFF1F5F9))
                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "Velocidad de habla de Fifo",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Pausado y claro", "Velocidad normal").forEach { rateOpt ->
                            val isSel = fifoSpeechRate.startsWith(rateOpt.take(7))
                            Surface(
                                onClick = { fifoSpeechRate = rateOpt },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSel) FifoColors.BlueSoftPill else Color(0xFFF8FAFC),
                                border = androidx.compose.foundation.BorderStroke(
                                    if (isSel) 2.dp else 1.dp,
                                    if (isSel) FifoColors.NavyPrimary else FifoColors.LightCardBorder
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                ) {
                                    Text(
                                        text = rateOpt,
                                        fontSize = 13.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) FifoColors.NavyPrimary else FifoColors.LightTextPrimary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 3. Vista y Lectura Fácil
            Text(
                text = "Pantalla y Lectura",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(
                        text = "Tamaño de las letras en pantalla",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Normal", "Grande", "Muy grande").forEach { sizeOpt ->
                            val isSel = textSizeSelection == sizeOpt
                            Surface(
                                onClick = { textSizeSelection = sizeOpt },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSel) FifoColors.BlueSoftPill else Color(0xFFF8FAFC),
                                border = androidx.compose.foundation.BorderStroke(
                                    if (isSel) 2.dp else 1.dp,
                                    if (isSel) FifoColors.NavyPrimary else FifoColors.LightCardBorder
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                ) {
                                    Text(
                                        text = sizeOpt,
                                        fontSize = 13.sp,
                                        fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSel) FifoColors.NavyPrimary else FifoColors.LightTextPrimary
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = Color(0xFFF1F5F9))
                    Spacer(modifier = Modifier.height(16.dp))

                    // Horario de descanso nocturno
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Silencio nocturno",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary
                            )
                            Text(
                                text = "Fifo no emitirá sonidos entre las 22:00 y las 08:00 para cuidar tu descanso.",
                                fontSize = 12.sp,
                                color = FifoColors.LightTextSecondary,
                                lineHeight = 16.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Switch(
                            checked = nightQuietHours,
                            onCheckedChange = { nightQuietHours = it }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 3.4 Reconocimiento de voz (ADR-0048)
            Text(
                text = "Reconocimiento de voz",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.RecordVoiceOver,
                            contentDescription = null,
                            tint = FifoColors.BlueAccentDark,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Permitir que Fifo reconozca mi voz",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary
                            )
                            Text(
                                text = "Así puede tratarte por tu nombre y distinguir tu voz de la de un invitado.",
                                fontSize = 12.sp,
                                color = FifoColors.LightTextSecondary,
                                lineHeight = 16.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Switch(
                            checked = voiceConsent,
                            onCheckedChange = { granted ->
                                VoiceIdentitySettings.setConsent(identityContext, granted)
                                voiceConsent = granted
                                voiceDeleteDone = false
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Se guarda una huella matemática cifrada, nunca una grabación. " +
                            "Tu voz no autoriza llamadas, pagos ni datos privados: eso sigue pidiendo tu confirmación.",
                        fontSize = 11.sp,
                        color = FifoColors.LightTextSecondary,
                        lineHeight = 15.sp
                    )

                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = Color(0xFFF1F5F9))
                    Spacer(modifier = Modifier.height(14.dp))

                    if (!isVoiceModelReady) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.HourglassEmpty,
                                contentDescription = null,
                                tint = Color(0xFFB45309),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Motor de voz pendiente",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFB45309)
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Todavía no hay un modelo validado para este teléfono, así que no se " +
                                "enrola ninguna voz ni se guarda audio. Cuando esté listo, aparecerá aquí.",
                            fontSize = 12.sp,
                            color = FifoColors.LightTextSecondary,
                            lineHeight = 16.sp
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Enrolar mi voz (próximamente)", fontSize = 13.sp)
                        }
                    }

                    if (voiceConsent && voiceProfiles.isNotEmpty()) {
                        if (!isVoiceModelReady) Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (voiceProfiles.size == 1) "1 voz guardada" else "${voiceProfiles.size} voces guardadas",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = FifoColors.LightTextPrimary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        voiceProfiles.forEach { profile ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    tint = FifoColors.LightTextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.displayName,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = FifoColors.LightTextPrimary
                                    )
                                    Text(
                                        text = "${profile.sampleCount} muestras · huella cifrada",
                                        fontSize = 11.sp,
                                        color = FifoColors.LightTextSecondary
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        coroutineScope.launch {
                                            runCatching {
                                                val store = VoiceIdentitySettings.store(identityContext)
                                                store.delete(profile.id)
                                                store.loadAll()
                                            }.onSuccess { remaining ->
                                                voiceProfiles = remaining
                                                voiceDeleteDone = true
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Borrar la voz de ${profile.displayName}",
                                        tint = Color(0xFFEF4444),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (voiceConsent && voiceProfiles.isEmpty() && isVoiceModelReady) {
                        Text(
                            text = "Aún no hay voces guardadas.",
                            fontSize = 12.sp,
                            color = FifoColors.LightTextSecondary
                        )
                    }

                    if (voiceDeleteDone) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Listo: se borraron los datos de voz.",
                            fontSize = 12.sp,
                            color = Color(0xFF15803D)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { showVoiceDeleteDialog = true },
                        // Borrar siempre se permite: sin consentimiento los perfiles
                        // no se leen, pero la revocación debe poder eliminarlos.
                        enabled = !isVoiceBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteForever,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Borrar todos mis datos de voz", fontSize = 13.sp)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Borrar siempre está disponible, incluso si retiras el permiso.",
                        fontSize = 11.sp,
                        color = FifoColors.LightTextSecondary
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 3.4b Compañía espontánea (issue #23)
            Text(
                text = "Compañía espontánea",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Insights,
                            contentDescription = null,
                            tint = FifoColors.BlueAccentDark,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Que Fifo proponga temas por su cuenta",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary,
                                lineHeight = 24.sp
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Switch(
                            checked = proactiveIdeasConsent,
                            onCheckedChange = { granted ->
                                ProactiveIdeationSettings.setConsent(identityContext, granted)
                                proactiveIdeasConsent = granted
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Piensa una vez al día algo que puede venirte bien y te lo comenta " +
                            "al saludarte o al empezar una ruta. Si no tiene nada fresco, guarda silencio.",
                        fontSize = 18.sp,
                        color = FifoColors.LightTextSecondary,
                        lineHeight = 26.sp
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 3.5 Asistente en Llamadas y Videollamadas
            val context = androidx.compose.ui.platform.LocalContext.current
            var showCallGuideInProfile by remember { mutableStateOf(false) }
            val isA11yActive = com.fifo.voicepipeline.service.FifoAccessibilityService.isEnabled(context)

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (isA11yActive) Color(0xFFF0FDF4) else Color(0xFFFFFBEB),
                border = androidx.compose.foundation.BorderStroke(1.dp, if (isA11yActive) Color(0xFF86EFAC) else Color(0xFFFDE68A)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showCallGuideInProfile = true }
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (isA11yActive) Icons.Default.CheckCircle else Icons.Default.PhoneInTalk,
                        contentDescription = null,
                        tint = if (isA11yActive) Color(0xFF16A34A) else Color(0xFFD97706),
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Asistente en Llamadas y Videollamadas",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.LightTextPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (isA11yActive)
                                "Activo · Fifo te escucha y cuelga en llamadas de celular, WhatsApp o WeChat."
                            else
                                "Pendiente · Toca aquí para ver los pasos de activación en tu teléfono.",
                            fontSize = 12.sp,
                            color = if (isA11yActive) Color(0xFF15803D) else Color(0xFFB45309),
                            lineHeight = 16.sp
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = FifoColors.LightTextMuted
                    )
                }
            }

            if (showCallGuideInProfile) {
                com.fifo.voicepipeline.ui.components.CallAssistantGuideDialog(
                    onDismiss = { showCallGuideInProfile = false }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Micrófono continuo: una sola línea + acción directa a Ajustes (issue #36).
            // El diálogo `BackgroundMicGuideDialog` se borró: repetía el onboarding.
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color(0xFFF0F9FF),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { identityContext.openFifoAppSettings() }
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = null,
                        tint = Color(0xFF0284C7),
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = FifoMicPermissionCopy.TITLE,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = FifoMicPermissionCopy.INSTRUCTION,
                            style = MaterialTheme.typography.bodySmall,
                            color = FifoColors.BluePrimary
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = FifoMicPermissionCopy.OPEN_SETTINGS_ACTION,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.BluePrimary,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(max = 96.dp)
                    )
                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = Color(0xFF0284C7),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 4. Opciones técnicas avanzadas (colapsables para no abrumar a personas mayores)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.White,
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { isAdvancedTechOpen = !isAdvancedTechOpen }
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = null,
                                tint = FifoColors.LightTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "Ajustes avanzados para familiares / técnicos",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary
                            )
                        }
                        Icon(
                            imageVector = if (isAdvancedTechOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = FifoColors.LightTextMuted
                        )
                    }

                    AnimatedVisibility(visible = isAdvancedTechOpen) {
                        Column(modifier = Modifier.padding(top = 16.dp)) {
                            Text(
                                text = "Cerebro de Inteligencia Artificial (Groq LPU)",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Motor gratuito y ultrarrápido (Qwen 27B) y transcripción Whisper.",
                                fontSize = 12.sp,
                                color = FifoColors.LightTextSecondary
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            OutlinedTextField(
                                value = groqInput,
                                onValueChange = {
                                    groqInput = it
                                    keySavedSuccess = false
                                    testResultText = null
                                },
                                placeholder = { Text("gsk_...", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            if (keySavedSuccess) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = FifoColors.StatusListening, modifier = Modifier.size(14.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Clave guardada con éxito", fontSize = 12.sp, color = FifoColors.StatusListening, fontWeight = FontWeight.Bold)
                                }
                            }

                            if (testResultText != null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = testResultText!!,
                                    fontSize = 12.sp,
                                    color = if (testResultSuccess) FifoColors.StatusListening else Color(0xFFEF4444),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        val keyToTest = groqInput.trim()
                                        if (keyToTest.isBlank()) {
                                            testResultText = "Ingresa tu clave de Groq primero."
                                            testResultSuccess = false
                                            return@OutlinedButton
                                        }
                                        isTestingKey = true
                                        testResultText = null
                                        coroutineScope.launch {
                                            val result = onTestGroqKey?.invoke(keyToTest) ?: Pair(false, "Prueba no disponible")
                                            isTestingKey = false
                                            testResultSuccess = result.first
                                            testResultText = result.second
                                        }
                                    },
                                    enabled = !isTestingKey,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (isTestingKey) "Probando..." else "Probar Groq", fontSize = 12.sp)
                                }

                                Button(
                                    onClick = {
                                        onSaveGroqKey(groqInput.trim())
                                        keySavedSuccess = true
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Guardar", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Cerrar sesión
            Surface(
                onClick = onLogout,
                shape = RoundedCornerShape(16.dp),
                color = Color.White,
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFFCA5A5)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(vertical = 14.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.ExitToApp, contentDescription = null, tint = Color(0xFFDC2626), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Cerrar sesión", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color(0xFFDC2626))
                }
            }

            Spacer(modifier = Modifier.height(100.dp))

        } else {
            // ══════════════════════════════════════════════════════════
            // ── VISTA PRINCIPAL: PERFIL ESTILO INSTAGRAM PARA FIFO ──
            // ══════════════════════════════════════════════════════════

            // Cabecera superior
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "@${username.removePrefix("@")}",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Surface(
                            color = FifoColors.BlueSoftPill,
                            shape = CircleShape
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = "Verificado",
                                tint = FifoColors.BlueAccentDark,
                                modifier = Modifier.size(16.dp).padding(2.dp)
                            )
                        }
                    }
                    Text(
                        text = "Perfil oficial en Fifo Amigos",
                        fontSize = 12.sp,
                        color = FifoColors.LightTextSecondary
                    )
                }

                IconButton(
                    onClick = { isSettingsOpen = true },
                    modifier = Modifier
                        .size(44.dp)
                        .background(Color.White, CircleShape)
                        .border(1.dp, FifoColors.LightCardBorder, CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Configuración",
                        tint = FifoColors.NavyPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── 1. BLOQUE SUPERIOR ESTILO INSTAGRAM (Avatar + Métricas) ───
            Surface(
                color = Color.White,
                shape = RoundedCornerShape(26.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Avatar del usuario con anillo de gradiente cálido y badge de Fifo
                        Box(contentAlignment = Alignment.BottomEnd) {
                            Box(
                                modifier = Modifier
                                    .size(76.dp)
                                    .background(
                                        brush = Brush.sweepGradient(
                                            listOf(
                                                Color(0xFF38BDF8),
                                                Color(0xFF818CF8),
                                                Color(0xFFF472B6),
                                                Color(0xFF38BDF8)
                                            )
                                        ),
                                        shape = CircleShape
                                    )
                                    .padding(3.dp)
                                    .clip(CircleShape)
                                    .background(Color.White)
                                    .padding(3.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                // Inicial decorativa elegante
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(FifoColors.BlueSoftPill, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = name.take(1).uppercase(),
                                        fontSize = 32.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.NavyPrimary
                                    )
                                }
                            }

                            // Badge pequeño de Fifo compañero en la esquina
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .background(Color.White, CircleShape)
                                    .border(1.5.dp, Color(0xFFE2E8F0), CircleShape)
                                    .padding(2.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                FifoFace(size = 24.dp, isDarkTheme = false)
                            }
                        }

                        Spacer(modifier = Modifier.width(20.dp))

                        // Tres columnas de métricas estilo Instagram adaptadas al bienestar
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.SpaceAround
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "${userPosts.size}",
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                                Text(
                                    text = "Publicaciones",
                                    fontSize = 12.sp,
                                    color = FifoColors.LightTextSecondary
                                )
                            }

                            val daysTogether = if (displayName != "Tú" && displayName.isNotBlank()) 1 else 0
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "$daysTogether",
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                                Text(
                                    text = "Días juntos",
                                    fontSize = 12.sp,
                                    color = FifoColors.LightTextSecondary
                                )
                            }

                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "${interests.size}",
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                                Text(
                                    text = "Gustos",
                                    fontSize = 12.sp,
                                    color = FifoColors.LightTextSecondary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Nombre y datos demográficos estilo Instagram (Nombre real en negrita + @ID)
                    Text(
                        text = name,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "@${username.removePrefix("@")}",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF0284C7)
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            color = Color(0xFFF1F5F9),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "$age años",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }

                        Surface(
                            color = Color(0xFFF1F5F9),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = gender,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }

                        Surface(
                            color = Color(0xFFF1F5F9),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = location,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextSecondary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // Información extra y cumpleaños recordado por Fifo
                    Surface(
                        color = Color(0xFFF8FAFC),
                        shape = RoundedCornerShape(12.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE2E8F0)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Cake, contentDescription = null, tint = FifoColors.NavyPrimary, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = "Cumpleaños: $birthDate",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FifoColors.LightTextPrimary
                                )
                                Text(
                                    text = "Fifo te saludará y recordará tus anécdotas en tu día especial",
                                    fontSize = 11.sp,
                                    color = FifoColors.LightTextSecondary
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // ── 2. BIOGRAFÍA GENERADA POR FIFO (Magia de IA empática) ───
                    Surface(
                        color = FifoColors.HeroBlueCard,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Star,
                                        contentDescription = null,
                                        tint = FifoColors.BlueAccentDark,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Biografía creada por Fifo",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.NavyPrimary
                                    )
                                }
                                Surface(
                                    color = Color.White.copy(alpha = 0.8f),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(
                                        text = "Actualizada por IA",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.NavyPrimary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = bioText,
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = FifoColors.NavyPrimary.copy(alpha = 0.90f)
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = "Fifo aprende de cada charla y redacta tu biografía automáticamente.",
                                fontSize = 11.sp,
                                color = FifoColors.LightTextSecondary,
                                lineHeight = 15.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // ── 3. TUS GUSTOS RECONOCIDOS POR FIFO ───
                    Text(
                        text = "Gustos que Fifo recuerda de ti",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        interests.forEach { gusto ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = FifoColors.BlueSoftPill,
                                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.NavyPrimary.copy(alpha = 0.2f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = gusto,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = FifoColors.NavyPrimary
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    // ── 4. BOTONES ESTILO INSTAGRAM (Grandes y accesibles) ───
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // Botón "Editar perfil"
                        Surface(
                            onClick = { isEditProfileOpen = true },
                            shape = RoundedCornerShape(16.dp),
                            color = Color.White,
                            border = androidx.compose.foundation.BorderStroke(1.5.dp, FifoColors.LightCardBorder),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = null,
                                    tint = FifoColors.LightTextPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Editar perfil",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.LightTextPrimary
                                )
                            }
                        }

                        // Botón "Configurar app"
                        Surface(
                            onClick = { isSettingsOpen = true },
                            shape = RoundedCornerShape(16.dp),
                            color = FifoColors.BlueSoftPill,
                            border = androidx.compose.foundation.BorderStroke(1.5.dp, FifoColors.NavyPrimary.copy(alpha = 0.3f)),
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Settings,
                                    contentDescription = null,
                                    tint = FifoColors.NavyPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Configurar app",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── 5. PESTAÑAS ESTILO INSTAGRAM (Mis Publicaciones vs Gustos en Detalle) ───
            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    // Pestaña Mis Publicaciones
                    val isPostsSel = selectedTab == ProfileTab.POSTS
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedTab = ProfileTab.POSTS }
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.GridOn,
                                    contentDescription = null,
                                    tint = if (isPostsSel) FifoColors.NavyPrimary else FifoColors.LightTextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Mis publicaciones (${userPosts.size})",
                                    fontSize = 13.sp,
                                    fontWeight = if (isPostsSel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isPostsSel) FifoColors.NavyPrimary else FifoColors.LightTextSecondary
                                )
                            }
                            if (isPostsSel) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier
                                        .width(48.dp)
                                        .height(3.dp)
                                        .background(FifoColors.NavyPrimary, CircleShape)
                                )
                            }
                        }
                    }

                    // Pestaña Gustos en Detalle
                    val isTastesSel = selectedTab == ProfileTab.TASTES
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedTab = ProfileTab.TASTES }
                            .padding(vertical = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = if (isTastesSel) FifoColors.NavyPrimary else FifoColors.LightTextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Gustos en detalle (${tasteStories.size})",
                                    fontSize = 13.sp,
                                    fontWeight = if (isTastesSel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isTastesSel) FifoColors.NavyPrimary else FifoColors.LightTextSecondary
                                )
                            }
                            if (isTastesSel) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier
                                        .width(48.dp)
                                        .height(3.dp)
                                        .background(FifoColors.NavyPrimary, CircleShape)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // ── 6. CONTENIDO SEGÚN LA PESTAÑA SELECCIONADA ───
            when (selectedTab) {
                ProfileTab.POSTS -> {
                    // Vista de publicaciones de la usuaria
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        // Botón para crear nueva publicación
                        Surface(
                            onClick = { isCreatePostOpen = true },
                            shape = RoundedCornerShape(18.dp),
                            color = FifoColors.BlueSoftPill,
                            border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.NavyPrimary.copy(alpha = 0.3f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .background(Color.White, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, tint = FifoColors.NavyPrimary)
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Crear nueva publicación",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.NavyPrimary
                                    )
                                    Text(
                                        text = "Comparte un momento o anécdota con tus amigos.",
                                        fontSize = 12.sp,
                                        color = FifoColors.NavyPrimary.copy(alpha = 0.8f)
                                    )
                                }
                            }
                        }

                        if (userPosts.isEmpty()) {
                            Surface(
                                color = Color.White,
                                shape = RoundedCornerShape(20.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.EditNote,
                                        contentDescription = null,
                                        tint = FifoColors.NavyPrimary,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Aún no tienes publicaciones en tu perfil",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.LightTextPrimary,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Toca el botón 'Crear nueva publicación' para compartir algo lindo con tus amigos.",
                                        fontSize = 12.sp,
                                        color = FifoColors.LightTextSecondary,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        } else {
                            userPosts.forEach { post ->
                                Surface(
                                    color = Color.White,
                                    shape = RoundedCornerShape(22.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(18.dp)) {
                                        // Encabezado del post
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                modifier = Modifier.weight(1f),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(40.dp)
                                                        .background(FifoColors.BlueSoftPill, CircleShape),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(
                                                        text = post.author.take(1).uppercase(),
                                                        fontSize = 16.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = FifoColors.NavyPrimary
                                                    )
                                                }
                                                Spacer(modifier = Modifier.width(10.dp))
                                                Column {
                                                    Text(
                                                        text = "${post.author}, ${post.age} años",
                                                        fontSize = 14.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = FifoColors.LightTextPrimary
                                                    )
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Text(
                                                            text = post.category,
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = FifoColors.BlueAccentDark
                                                        )
                                                        Text(
                                                            text = " · ${post.timeAgo}",
                                                            fontSize = 11.sp,
                                                            color = FifoColors.LightTextMuted
                                                        )
                                                    }
                                                }
                                            }

                                            // Botón para borrar publicación
                                            IconButton(
                                                onClick = { postToDelete = post },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Outlined.DeleteOutline,
                                                    contentDescription = "Eliminar publicación",
                                                    tint = Color(0xFFEF4444),
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(12.dp))

                                        // Contenido del post
                                        Text(
                                            text = post.content,
                                            fontSize = 14.sp,
                                            lineHeight = 20.sp,
                                            color = FifoColors.LightTextPrimary
                                        )

                                        Spacer(modifier = Modifier.height(14.dp))

                                        // Barra de interacciones
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                // Likes interactivos
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier
                                                        .clickable {
                                                            userPosts = userPosts.map {
                                                                if (it.id == post.id) it.copy(likes = it.likes + 1) else it
                                                            }
                                                        }
                                                        .padding(vertical = 4.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Favorite,
                                                        contentDescription = "Me gusta",
                                                        tint = Color(0xFFF43F5E),
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Text(
                                                        text = "${post.likes}",
                                                        fontSize = 13.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = FifoColors.LightTextPrimary
                                                    )
                                                }

                                                // Comentarios
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.padding(vertical = 4.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Outlined.ChatBubbleOutline,
                                                        contentDescription = "Comentarios",
                                                        tint = FifoColors.NavyPrimary,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Text(
                                                        text = "${post.commentsCount}",
                                                        fontSize = 13.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = FifoColors.LightTextPrimary
                                                    )
                                                }
                                            }

                                            Surface(
                                                color = Color(0xFFF1F5F9),
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Text(
                                                    text = "Visible en Fifo Amigos",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = FifoColors.LightTextSecondary,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                ProfileTab.TASTES -> {
                    // Vista de gustos detallados estilo blog generados por Fifo
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        // Banner de privacidad y confidencialidad garantizada
                        Surface(
                            color = Color(0xFFF0FDF4),
                            shape = RoundedCornerShape(18.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF86EFAC).copy(alpha = 0.6f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    tint = Color(0xFF16A34A),
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Privacidad Protegida: Registro Positivo",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF15803D)
                                    )
                                    Text(
                                        text = "Fifo solo registra tus pasatiempos, intereses y recuerdos positivos. Todo dato sensible de salud requiere tu consentimiento explícito y jamás se publican contenidos inapropiados.",
                                        fontSize = 11.sp,
                                        color = Color(0xFF166534),
                                        lineHeight = 15.sp
                                    )
                                }
                            }
                        }

                        if (tasteStories.isEmpty()) {
                            Surface(
                                color = Color.White,
                                shape = RoundedCornerShape(20.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Psychology,
                                        contentDescription = null,
                                        tint = FifoColors.NavyPrimary,
                                        modifier = Modifier.size(36.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Sin gustos guardados",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = FifoColors.LightTextPrimary
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Habla con Fifo para que identifique tus pasatiempos favoritos y prepare tus historias.",
                                        fontSize = 12.sp,
                                        color = FifoColors.LightTextSecondary,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        } else {
                            tasteStories.forEach { story ->
                                Surface(
                                    color = Color.White,
                                    shape = RoundedCornerShape(22.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(18.dp)) {
                                        // Encabezado del artículo de gusto
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.Top
                                        ) {
                                            Row(
                                                modifier = Modifier.weight(1f),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                val tasteIcon = when (story.iconCategory) {
                                                    "music" -> Icons.Outlined.MusicNote
                                                    "gardening" -> Icons.Outlined.Park
                                                    "cooking" -> Icons.Outlined.Restaurant
                                                    "book" -> Icons.Outlined.MenuBook
                                                    "walk" -> Icons.Outlined.DirectionsWalk
                                                    else -> Icons.Outlined.FavoriteBorder
                                                }

                                                Box(
                                                    modifier = Modifier
                                                        .size(42.dp)
                                                        .background(FifoColors.BlueSoftPill, CircleShape),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        imageVector = tasteIcon,
                                                        contentDescription = null,
                                                        tint = FifoColors.NavyPrimary,
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                }
                                                Spacer(modifier = Modifier.width(12.dp))
                                                Column {
                                                    Text(
                                                        text = story.title,
                                                        fontSize = 16.sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = FifoColors.LightTextPrimary
                                                    )
                                                    Text(
                                                        text = story.subtitle,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        color = FifoColors.BlueAccentDark
                                                    )
                                                }
                                            }

                                            // Botón para borrar gusto del perfil: acción
                                            // directa + deshacer, sin confirmación (issue #36)
                                            IconButton(
                                                onClick = {
                                                    tasteStories = tasteStories.filter { it.id != story.id }
                                                    tasteUndo = story
                                                },
                                                modifier = Modifier.size(36.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Outlined.DeleteOutline,
                                                    contentDescription = "Eliminar gusto",
                                                    tint = Color(0xFFEF4444),
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(12.dp))

                                        // Redacción empática de Fifo sobre este gusto
                                        Text(
                                            text = story.description,
                                            fontSize = 13.sp,
                                            lineHeight = 19.sp,
                                            color = FifoColors.LightTextSecondary
                                        )

                                        Spacer(modifier = Modifier.height(12.dp))

                                        // Etiquetas temáticas
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            story.tags.forEach { tag ->
                                                Surface(
                                                    shape = RoundedCornerShape(8.dp),
                                                    color = FifoColors.BlueSoftPill
                                                ) {
                                                    Text(
                                                        text = tag,
                                                        fontSize = 11.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = FifoColors.NavyPrimary,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                    )
                                                }
                                            }
                                        }

                                        Spacer(modifier = Modifier.height(12.dp))
                                        HorizontalDivider(color = Color(0xFFF1F5F9))
                                        Spacer(modifier = Modifier.height(8.dp))

                                        Row(
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.CheckCircle,
                                                contentDescription = null,
                                                tint = Color(0xFF16A34A),
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = story.learnedFrom,
                                                fontSize = 11.sp,
                                                color = FifoColors.LightTextMuted
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Una línea de deshacer reemplaza al diálogo de confirmación (issue #36)
                        tasteUndo?.let { removed ->
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(FifoColors.SlateSurface)
                                    .clickable {
                                        tasteStories = listOf(removed) +
                                            tasteStories.filter { it.id != removed.id }
                                        tasteUndo = null
                                    }
                                    .padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Quitado: ${removed.title}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = FifoColors.LightTextPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = "Devolver",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.BluePrimary
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(100.dp))
        }
    }

    // ══════════════════════════════════════════════════════════
    // ── DIÁLOGO GRANDE Y ACCESIBLE DE EDITAR PERFIL ───────────
    // ══════════════════════════════════════════════════════════
    if (isEditProfileOpen) {
        var editName by remember { mutableStateOf(name) }
        var editUsername by remember { mutableStateOf("@" + username.removePrefix("@")) }
        var editBirthDate by remember { mutableStateOf(birthDate) }
        var editAge by remember { mutableStateOf(age) }
        var editGender by remember { mutableStateOf(gender) }
        var editInterests by remember { mutableStateOf(interests) }

        Dialog(onDismissRequest = { isEditProfileOpen = false }) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 20.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Editar Perfil",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        IconButton(onClick = { isEditProfileOpen = false }) {
                            Icon(Icons.Default.Close, contentDescription = "Cerrar")
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text("Nombre y Apellido real", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = editName,
                        onValueChange = { editName = it },
                        placeholder = { Text("Ej. María González", color = FifoColors.LightTextMuted) },
                        leadingIcon = { Icon(Icons.Default.Person, contentDescription = null, tint = FifoColors.LightTextMuted) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Text("Tu @ID de usuario en Fifo", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = editUsername,
                        onValueChange = { newVal ->
                            val stripped = newVal.removePrefix("@").filter { it.isLetterOrDigit() || it == '_' }.lowercase()
                            editUsername = "@$stripped"
                        },
                        placeholder = { Text("Ej. @maria_g", color = FifoColors.LightTextMuted) },
                        leadingIcon = { Icon(Icons.Default.AlternateEmail, contentDescription = null, tint = Color(0xFF0284C7)) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Text("Fecha de nacimiento / Cumpleaños", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = editBirthDate,
                        onValueChange = { editBirthDate = it },
                        placeholder = { Text("Ej. 14 de Mayo, 1958", color = FifoColors.LightTextMuted) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Edad", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = editAge,
                                onValueChange = { editAge = it },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text("Género / Identidad", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                            Spacer(modifier = Modifier.height(6.dp))
                            OutlinedTextField(
                                value = editGender,
                                onValueChange = { editGender = it },
                                singleLine = true,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text("Gustos e intereses", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
                    Spacer(modifier = Modifier.height(8.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        editInterests.forEach { gusto ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = FifoColors.BlueSoftPill
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(gusto, fontSize = 12.sp, color = FifoColors.NavyPrimary)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Eliminar",
                                        tint = FifoColors.NavyPrimary,
                                        modifier = Modifier
                                            .size(12.dp)
                                            .clickable { editInterests = editInterests - gusto }
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Tarjeta explicativa cálida: Fifo aprende tus gustos hablando contigo
                    Surface(
                        color = FifoColors.HeroBlueCard,
                        shape = RoundedCornerShape(16.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .background(Color.White, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                FifoFace(size = 24.dp, isDarkTheme = false)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "¿Falta algún gusto tuyo?",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                                Spacer(modifier = Modifier.height(3.dp))
                                Text(
                                    text = "Explícale a Fifo tus otros gustos durante sus charlas para que aparezcan aquí. Si uno no aparece, solo dale el detalle a él y Fifo lo pondrá en tu perfil.",
                                    fontSize = 12.sp,
                                    lineHeight = 17.sp,
                                    color = FifoColors.NavyPrimary.copy(alpha = 0.85f)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    Button(
                        onClick = {
                            name = editName
                            username = editUsername.removePrefix("@").ifBlank { "usuario" }
                            birthDate = editBirthDate
                            age = editAge
                            gender = editGender
                            interests = editInterests
                            // Regenerar biografía adaptada
                            bioText = if (editInterests.isNotEmpty()) {
                                "Amante de ${editInterests.take(3).joinToString(", ")}. Le gusta conversar con Fifo sobre sus pasatiempos favoritos y compartir anécdotas de su día a día."
                            } else {
                                "Disfruta conversar con calma con Fifo sobre sus pasatiempos favoritos y su día a día."
                            }
                            profileState.updateDemographics(
                                fullName = editName,
                                username = editUsername.removePrefix("@").ifBlank { "usuario" },
                                birthDate = editBirthDate,
                                birthYear = editBirthDate.takeLast(4).toIntOrNull(),
                                gender = editGender
                            )
                            isEditProfileOpen = false
                        },
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Text("Guardar cambios", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════
    // ── DIÁLOGO PARA CREAR NUEVA PUBLICACIÓN ──────────────────
    // ══════════════════════════════════════════════════════════
    if (isCreatePostOpen) {
        var postCategory by remember { mutableStateOf("Lectura & Naturaleza") }
        var postContent by remember { mutableStateOf("") }
        val categoryOptions = listOf(
            "Lectura & Naturaleza",
            "Jardinería & Balcón",
            "Cocina tradicional",
            "Música clásica",
            "Paseos y bienestar"
        )

        Dialog(onDismissRequest = { isCreatePostOpen = false }) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Nueva publicación",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        IconButton(
                            onClick = { isCreatePostOpen = false },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = FifoColors.LightTextSecondary)
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Comparte tus vivencias e historias favoritas con tus amigos en Fifo Amigos.",
                        fontSize = 12.sp,
                        color = FifoColors.LightTextSecondary,
                        lineHeight = 16.sp
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "Elige un tema o categoría",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        categoryOptions.forEach { cat ->
                            val isSel = postCategory == cat
                            Surface(
                                onClick = { postCategory = cat },
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSel) FifoColors.NavyPrimary else FifoColors.BlueSoftPill,
                                border = if (isSel) null else androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE2E8F0))
                            ) {
                                Text(
                                    text = cat,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSel) Color.White else FifoColors.NavyPrimary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "¿Qué te gustaría compartir hoy?",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = FifoColors.LightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedTextField(
                        value = postContent,
                        onValueChange = { postContent = it },
                        placeholder = {
                            Text(
                                "Ej: Hoy terminé de leer una novela hermosa y salí a caminar por el parque con una tarde soleada...",
                                fontSize = 13.sp,
                                color = FifoColors.LightTextMuted
                            )
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(130.dp)
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Surface(
                        color = FifoColors.HeroBlueCard,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = FifoColors.BlueAccentDark,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Aparecerá en tu perfil y también en el muro de Fifo Amigos.",
                                fontSize = 11.sp,
                                color = FifoColors.NavyPrimary
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { isCreatePostOpen = false },
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("Cancelar", fontSize = 14.sp)
                        }

                        Button(
                            onClick = {
                                if (postContent.isNotBlank()) {
                                    val newPost = UserSocialPost(
                                        id = System.currentTimeMillis().toString(),
                                        author = name,
                                        age = age.toIntOrNull() ?: 68,
                                        category = postCategory,
                                        timeAgo = "Recién publicado",
                                        content = postContent.trim(),
                                        likes = 0,
                                        commentsCount = 0,
                                        accentColorHex = 0xFF38BDF8
                                    )
                                    userPosts = listOf(newPost) + userPosts
                                    isCreatePostOpen = false
                                }
                            },
                            enabled = postContent.isNotBlank(),
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("Publicar", fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    // ── DIÁLOGO PARA CONFIRMAR EL BORRADO DE DATOS DE VOZ ─────
    if (showVoiceDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showVoiceDeleteDialog = false },
            title = {
                Text(
                    text = "Borrar datos de voz",
                    fontWeight = FontWeight.Bold,
                    color = FifoColors.NavyPrimary
                )
            },
            text = {
                Text(
                    text = "Se borran las huellas de voz de este teléfono.\n" +
                        "Fifo dejará de reconocer esas voces y no se puede deshacer.",
                    color = FifoColors.LightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showVoiceDeleteDialog = false
                        coroutineScope.launch {
                            runCatching {
                                VoiceIdentitySettings.store(identityContext).clear()
                            }.onSuccess {
                                voiceProfiles = emptyList()
                                voiceDeleteDone = true
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) {
                    Text("Borrar", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showVoiceDeleteDialog = false }) {
                    Text("Cancelar")
                }
            }
        )
    }

    // ── DIÁLOGO PARA CONFIRMAR ELIMINACIÓN DE PUBLICACIÓN ─────
    if (postToDelete != null) {
        val target = postToDelete!!
        AlertDialog(
            onDismissRequest = { postToDelete = null },
            title = {
                Text(
                    text = "Eliminar publicación",
                    fontWeight = FontWeight.Bold,
                    color = FifoColors.NavyPrimary
                )
            },
            text = {
                Text(
                    text = "Se quita de tu perfil y de Fifo Amigos.\nNo se puede recuperar.",
                    color = FifoColors.LightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        userPosts = userPosts.filter { it.id != target.id }
                        postToDelete = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                ) {
                    Text("Eliminar", color = Color.White, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { postToDelete = null }) {
                    Text("Cancelar")
                }
            }
        )
    }
}
