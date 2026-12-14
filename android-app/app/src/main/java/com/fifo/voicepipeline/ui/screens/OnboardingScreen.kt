package com.fifo.voicepipeline.ui.screens

import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.fifo.voicepipeline.data.FifoContentFilter
import com.fifo.voicepipeline.data.local.FifoDatabaseHelper
import com.fifo.voicepipeline.service.FifoAccessibilityService
import com.fifo.voicepipeline.ui.components.BackgroundMicGuideDialog
import com.fifo.voicepipeline.ui.components.CallAssistantGuideDialog
import com.fifo.voicepipeline.ui.components.FifoFace
import com.fifo.voicepipeline.ui.components.GoogleIcon
import com.fifo.voicepipeline.ui.components.GoogleSignInButton
import com.fifo.voicepipeline.ui.components.GoogleSignInDialog
import com.fifo.voicepipeline.ui.components.rememberGoogleSignInLauncher
import com.fifo.voicepipeline.ui.theme.FifoColors
import androidx.compose.ui.text.style.TextOverflow

/**
 * Fases del Setup guiado de Fifo:
 * 1. CREATE_ACCOUNT: Crea tu cuenta básica (Nombre, Correo, Contraseña)
 * 2. FIFO_QUESTION_NAME_ID: Recomendación de ID único de Fifo comparando contra usuarios registrados
 * 3. TURN_ON_FIFO: Mensaje para encender el robot Fifo
 * 4. FIFO_QUESTION_BIRTHDAY: Fifo pregunta año de nacimiento y fecha de cumpleaños
 * 5. FIFO_QUESTION_GENDER: Fifo pregunta cómo se identifica (género)
 * 6. FIFO_QUESTION_CITY: Fifo pregunta ciudad / comuna
 * 7. FIFO_QUESTION_TASTES: Fifo pregunta primeros gustos e intereses
 * 8. FIFO_SETUP_READY: Resumen interactivo completado por Fifo
 */
private enum class SetupPhase {
    CREATE_ACCOUNT,
    FIFO_QUESTION_NAME_ID,
    TURN_ON_FIFO,
    FIFO_QUESTION_BIRTHDAY,
    FIFO_QUESTION_GENDER,
    FIFO_QUESTION_CITY,
    FIFO_QUESTION_TASTES,
    SETUP_PERMISSIONS,
    FIFO_SETUP_READY
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnboardingScreen(
    onComplete: (
        name: String,
        username: String,
        age: String,
        interests: List<String>,
        birthDate: String,
        birthYear: String,
        gender: String,
        city: String,
        email: String
    ) -> Unit,
    onBack: () -> Unit,
    initialGoogleUser: com.fifo.voicepipeline.ui.components.GoogleUserData? = null
) {
    val context = LocalContext.current
    var currentPhase by remember {
        mutableStateOf(
            if (initialGoogleUser != null) SetupPhase.FIFO_QUESTION_NAME_ID else SetupPhase.CREATE_ACCOUNT
        )
    }
    var showCallGuideDialogInSetup by remember { mutableStateOf(false) }
    var showMicGuideDialogInSetup by remember { mutableStateOf(false) }

    // Datos recopilados en el Setup
    var fullName by remember {
        val googleName = initialGoogleUser?.fullName?.trim()?.takeIf {
            it.isNotBlank() && !it.equals("Usuario", ignoreCase = true) && !it.contains("@")
        }
        val emailPrefixName = initialGoogleUser?.email?.substringBefore('@')?.let { prefix ->
            prefix.split(".", "_", "-")
                .filter { it.isNotBlank() && it.length > 1 }
                .joinToString(" ") { word ->
                    word.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
                .takeIf { it.isNotBlank() && !it.equals("Usuario", ignoreCase = true) }
        }
        mutableStateOf(googleName ?: emailPrefixName ?: "")
    }
    var email by remember { mutableStateOf(initialGoogleUser?.email ?: "") }
    var usernameHandle by remember {
        val dbHelper = FifoDatabaseHelper.getInstance(context)
        val initialRec = if (fullName.isNotBlank()) {
            dbHelper.userProfile.recommendAvailableUsernames(fullName, email).firstOrNull()
        } else null
        val base = initialGoogleUser?.email?.substringBefore('@')?.filter { it.isLetterOrDigit() || it == '_' }
            ?: ""
        mutableStateOf(initialRec ?: if (base.isNotBlank()) "@${base.lowercase()}" else "")
    }
    var password by remember { mutableStateOf("") }

    val launchNativeGoogleSignIn = rememberGoogleSignInLauncher(
        onSuccess = { gUser ->
            email = gUser.email
            val parsedName = gUser.fullName.trim().takeIf {
                it.isNotBlank() && !it.equals("Usuario", ignoreCase = true) && !it.contains("@")
            } ?: gUser.email.substringBefore('@').split(".", "_", "-")
                .filter { it.isNotBlank() && it.length > 1 }
                .joinToString(" ") { word ->
                    word.lowercase().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                }
                .takeIf { it.isNotBlank() && !it.equals("Usuario", ignoreCase = true) }
                ?: ""
            fullName = parsedName
            val recs = FifoDatabaseHelper.getInstance(context).userProfile.recommendAvailableUsernames(if (fullName.isNotBlank()) fullName else "amigo", gUser.email)
            usernameHandle = recs.firstOrNull() ?: ("@" + gUser.email.substringBefore('@').filter { it.isLetterOrDigit() || it == '_' }.lowercase().ifBlank { "amigo" })
            currentPhase = SetupPhase.FIFO_QUESTION_NAME_ID
            android.widget.Toast.makeText(context, "¡Cuenta de Google vinculada!", android.widget.Toast.LENGTH_SHORT).show()
        },
        onError = { err ->
            android.widget.Toast.makeText(context, err, android.widget.Toast.LENGTH_SHORT).show()
        }
    )

    var birthDayMonth by remember { mutableStateOf("") }
    var birthYear by remember { mutableStateOf("") }
    var ageCalculated by remember { mutableStateOf("") }

    var gender by remember { mutableStateOf("") }
    var city by remember { mutableStateOf("") }

    val defaultInterests = listOf(
        "Lectura histórica",
        "Música clásica",
        "Paseos en el parque",
        "Jardinería",
        "Cocina tradicional",
        "Pintura y arte"
    )
    var selectedInterests by remember {
        mutableStateOf(emptySet<String>())
    }

    // Actualizar edad estimada cuando cambia el año
    LaunchedEffect(birthYear) {
        val yearNum = birthYear.trim().toIntOrNull()
        if (yearNum != null && yearNum in 1900..2026) {
            ageCalculated = (2026 - yearNum).toString()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(FifoColors.LightBackground)
            .padding(horizontal = 22.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(modifier = Modifier.height(28.dp))

        // ── Header: Botón Volver y Paso Actual ───
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clickable {
                    when (currentPhase) {
                        SetupPhase.CREATE_ACCOUNT -> onBack()
                        SetupPhase.FIFO_QUESTION_NAME_ID -> {
                            if (initialGoogleUser != null) onBack() else currentPhase = SetupPhase.CREATE_ACCOUNT
                        }
                        SetupPhase.TURN_ON_FIFO -> currentPhase = SetupPhase.FIFO_QUESTION_NAME_ID
                        SetupPhase.FIFO_QUESTION_BIRTHDAY -> currentPhase = SetupPhase.TURN_ON_FIFO
                        SetupPhase.FIFO_QUESTION_GENDER -> currentPhase = SetupPhase.FIFO_QUESTION_BIRTHDAY
                        SetupPhase.FIFO_QUESTION_CITY -> currentPhase = SetupPhase.FIFO_QUESTION_GENDER
                        SetupPhase.FIFO_QUESTION_TASTES -> currentPhase = SetupPhase.FIFO_QUESTION_CITY
                        SetupPhase.SETUP_PERMISSIONS -> currentPhase = SetupPhase.FIFO_QUESTION_TASTES
                        SetupPhase.FIFO_SETUP_READY -> currentPhase = SetupPhase.SETUP_PERMISSIONS
                    }
                }
            ) {
                Icon(
                    imageVector = Icons.Default.ArrowBack,
                    contentDescription = "Volver",
                    tint = FifoColors.LightTextPrimary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Atrás",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = FifoColors.LightTextPrimary
                )
            }

            Surface(
                color = FifoColors.BlueSoftPill,
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = when (currentPhase) {
                        SetupPhase.CREATE_ACCOUNT -> "Paso 1 · Cuenta"
                        SetupPhase.FIFO_QUESTION_NAME_ID -> "Pregunta 1 de 5 · Tu Identidad e ID"
                        SetupPhase.TURN_ON_FIFO -> "Conectar robot Fifo"
                        SetupPhase.FIFO_QUESTION_BIRTHDAY -> "Pregunta 2 de 5 · Cumpleaños"
                        SetupPhase.FIFO_QUESTION_GENDER -> "Pregunta 3 de 5 · Identidad"
                        SetupPhase.FIFO_QUESTION_CITY -> "Pregunta 4 de 5 · Ciudad"
                        SetupPhase.FIFO_QUESTION_TASTES -> "Pregunta 5 de 5 · Gustos"
                        SetupPhase.SETUP_PERMISSIONS -> "Permisos del teléfono"
                        SetupPhase.FIFO_SETUP_READY -> "Setup completado"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = FifoColors.NavyPrimary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        // ══════════════════════════════════════════════════════════════
        // ── FASE 1: CREA TU CUENTA BÁSICA ────────────────────────────
        // ══════════════════════════════════════════════════════════════
        if (currentPhase == SetupPhase.CREATE_ACCOUNT) {
            Surface(
                color = FifoColors.HeroBlueCard,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FifoFace(size = 54.dp, isDarkTheme = false)
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = "tu amigo fifo",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Text(
                            text = "A tu ritmo, sin prisa.",
                            style = MaterialTheme.typography.bodySmall,
                            color = FifoColors.SlateStrong
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Crea tu cuenta",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Ingresa tus datos básicos. Fifo hará el resto del setup hablando contigo.",
                style = MaterialTheme.typography.bodyMedium,
                color = FifoColors.SlateStrong
            )

            Spacer(modifier = Modifier.height(20.dp))

            GoogleSignInButton(
                onClick = launchNativeGoogleSignIn,
                text = "Registrarme rápido con Google"
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HorizontalDivider(modifier = Modifier.weight(1f), color = FifoColors.SlateBorder)
                Text(
                    text = "O completa el formulario",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = FifoColors.SlateStrong,
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
                HorizontalDivider(modifier = Modifier.weight(1f), color = FifoColors.SlateBorder)
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text("Nombre completo", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = fullName,
                onValueChange = { fullName = it },
                placeholder = { Text("Ej. María González", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text("Correo electrónico", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = email,
                onValueChange = { email = it },
                placeholder = { Text("tu.correo@ejemplo.cl", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text("Contraseña", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(30.dp))

            Button(
                onClick = {
                    val emailMod = FifoContentFilter.validateEmail(email)
                    if (!emailMod.isValid) {
                        android.widget.Toast.makeText(context, emailMod.message ?: "Correo inválido", android.widget.Toast.LENGTH_SHORT).show()
                        return@Button
                    }
                    val nameMod = FifoContentFilter.validateFullName(fullName)
                    if (!nameMod.isValid) {
                        android.widget.Toast.makeText(context, nameMod.message ?: "Por favor ingresa un nombre y apellido válido", android.widget.Toast.LENGTH_SHORT).show()
                        return@Button
                    }
                    val recs = FifoDatabaseHelper.getInstance(context).userProfile.recommendAvailableUsernames(fullName, email)
                    if (recs.isNotEmpty()) {
                        usernameHandle = recs.first()
                    } else {
                        val base = email.substringBefore('@').filter { it.isLetterOrDigit() || it == '_' }.lowercase()
                        usernameHandle = "@" + base.ifBlank { "amigo" }
                    }
                    currentPhase = SetupPhase.FIFO_QUESTION_NAME_ID
                },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Continuar con este correo", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(Icons.Default.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── PREGUNTA 1 DE FIFO: RECOMENDACIÓN DE @ID ÚNICO EN FIFO ────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_QUESTION_NAME_ID) {
            val dbHelper = remember { FifoDatabaseHelper.getInstance(context) }
            var suggestionBatch by remember { mutableStateOf(0) }
            val recommendedUsernames = remember(fullName, email, suggestionBatch) {
                if (fullName.isNotBlank() && !fullName.equals("Usuario", ignoreCase = true)) {
                    dbHelper.userProfile.recommendAvailableUsernames(fullName, email, suggestionBatch)
                } else emptyList()
            }

            LaunchedEffect(recommendedUsernames) {
                if (recommendedUsernames.isNotEmpty() && (usernameHandle.isBlank() || usernameHandle == "@" || usernameHandle.equals("@usuario", ignoreCase = true))) {
                    usernameHandle = recommendedUsernames.first()
                }
            }

            val cleanHandle = usernameHandle.trim().removePrefix("@").lowercase()
            val isHandleTaken = remember(cleanHandle) { dbHelper.userProfile.isUsernameTaken(cleanHandle) }
            val firstName = fullName.trim().split("\\s+".toRegex()).firstOrNull()?.replaceFirstChar { it.uppercase() } ?: ""

            val nameModeration = remember(fullName) {
                if (fullName.isNotBlank()) FifoContentFilter.validateFullName(fullName) else FifoContentFilter.ModerationResult.VALID
            }
            val handleModeration = remember(cleanHandle) {
                if (cleanHandle.isNotBlank()) FifoContentFilter.validateUsername(usernameHandle) else FifoContentFilter.ModerationResult.VALID
            }

            FifoConversationHeader(
                questionTitle = "¿Cómo te llamas y cuál será tu @ID?",
                questionSpeech = when {
                    !nameModeration.isValid ->
                        "« Fifo cuida un espacio amigable y seguro para todos. Por favor escribe un nombre o apellido respetuoso para continuar: »"
                    !handleModeration.isValid ->
                        "« El @ID ingresado contiene términos reservados o no permitidos. Puedes elegir una de mis sugerencias o escribir otro @ID: »"
                    firstName.isNotBlank() && !firstName.equals("Usuario", ignoreCase = true) ->
                        "¡Mucho gusto, $firstName! He revisado los nombres registrados en Fifo y te sugiero este @ID único para que tus familiares y amigos te encuentren. Puedes cambiar tu nombre o tu @ID a tu gusto:"
                    else ->
                        "¡Qué alegría conocerte! Escribe tu nombre real para que sepa cómo llamarte y te recomendaré un @ID único para que tus amigos te encuentren:"
                }
            )

            // Si se inició sesión con Google, mostrar badge informativo de vinculación
            if (initialGoogleUser != null && initialGoogleUser.email.isNotBlank()) {
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    color = Color(0xFFF0FDF4),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBBF7D0)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        GoogleIcon(modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Cuenta de Google conectada",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.SuccessInk
                            )
                            Text(
                                text = initialGoogleUser.email,
                                style = MaterialTheme.typography.bodySmall,
                                color = FifoColors.SuccessStrong,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // ── Campo 1: Tu Nombre y Apellido (100% editable) ──
            Text("Tu Nombre y Apellido", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            Text("Así te llamará Fifo y te reconocerán tus amigos:", style = MaterialTheme.typography.bodySmall, color = FifoColors.SlateStrong)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = fullName,
                onValueChange = { newName ->
                    val oldRecs = recommendedUsernames
                    fullName = newName
                    val newRecs = if (newName.isNotBlank() && !newName.equals("Usuario", ignoreCase = true)) {
                        dbHelper.userProfile.recommendAvailableUsernames(newName, email, suggestionBatch)
                    } else emptyList()
                    if (newRecs.isNotEmpty() && (usernameHandle.isBlank() || usernameHandle == "@" || usernameHandle.equals("@usuario", ignoreCase = true) || oldRecs.contains(usernameHandle))) {
                        usernameHandle = newRecs.first()
                    }
                },
                placeholder = { Text("Ej. María González", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                isError = !nameModeration.isValid && fullName.isNotBlank(),
                leadingIcon = {
                    Icon(
                        Icons.Default.Person,
                        contentDescription = null,
                        tint = if (!nameModeration.isValid && fullName.isNotBlank()) Color(0xFFDC2626) else Color(0xFF0284C7)
                    )
                },
                trailingIcon = {
                    if (fullName.isNotBlank()) {
                        IconButton(onClick = { fullName = "" }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Borrar",
                                tint = FifoColors.LightTextMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = if (!nameModeration.isValid && fullName.isNotBlank()) Color(0xFFDC2626) else FifoColors.BlueAccentDark,
                    unfocusedBorderColor = if (!nameModeration.isValid && fullName.isNotBlank()) Color(0xFFFCA5A5) else FifoColors.LightCardBorder,
                    errorBorderColor = Color(0xFFDC2626)
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            if (!nameModeration.isValid && fullName.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 4.dp)
                ) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = "Aviso de moderación",
                        tint = Color(0xFFDC2626),
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = nameModeration.message ?: "Nombre no permitido por seguridad o respeto",
                        style = MaterialTheme.typography.bodySmall,
                        color = FifoColors.ErrorStrong,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // ── Campo 2: Tu @ID de usuario en Fifo (100% editable) ──
            Text("Tu @ID de usuario en Fifo", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(4.dp))
            Text("Tus amigos y familiares podrán buscarte escribiendo este @ID", style = MaterialTheme.typography.bodySmall, color = FifoColors.SlateStrong)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = usernameHandle,
                onValueChange = { newVal ->
                    val stripped = newVal.removePrefix("@").filter { it.isLetterOrDigit() || it == '_' || it == '.' }.lowercase()
                    usernameHandle = "@$stripped"
                },
                placeholder = {
                    val pName = if (firstName.isNotBlank() && !firstName.equals("Usuario", ignoreCase = true)) firstName.lowercase() else "amigo"
                    Text("Ej. @${pName}_real", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong)
                },
                isError = (!handleModeration.isValid || isHandleTaken) && cleanHandle.isNotBlank(),
                leadingIcon = { Icon(Icons.Default.AlternateEmail, contentDescription = null, tint = Color(0xFF0284C7)) },
                trailingIcon = {
                    if (cleanHandle.isNotBlank()) {
                        if (!handleModeration.isValid) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = "No permitido",
                                    tint = Color(0xFFDC2626),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "No permitido",
                                    color = FifoColors.ErrorStrong,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        } else if (isHandleTaken) {
                            Text(
                                text = "Ocupado",
                                color = FifoColors.ErrorStrong,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(end = 12.dp)
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Icon(
                                    Icons.Default.Check,
                                    contentDescription = "Disponible",
                                    tint = Color(0xFF16A34A),
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Disponible",
                                    color = FifoColors.SuccessStrong,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = if (!handleModeration.isValid || isHandleTaken) Color(0xFFDC2626) else FifoColors.BlueAccentDark,
                    unfocusedBorderColor = if (!handleModeration.isValid || isHandleTaken) Color(0xFFFCA5A5) else FifoColors.LightCardBorder,
                    errorBorderColor = Color(0xFFDC2626)
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            if (!handleModeration.isValid && cleanHandle.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 4.dp)
                ) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = "Aviso de ID",
                        tint = Color(0xFFDC2626),
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = handleModeration.message ?: "Este @ID no está permitido por seguridad o respeto",
                        style = MaterialTheme.typography.bodySmall,
                        color = FifoColors.ErrorStrong,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Chips interactivos con las sugerencias diversas de Fifo
            if (recommendedUsernames.isNotEmpty()) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Lightbulb, contentDescription = null, tint = FifoColors.NavyPrimary, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Sugerencias de Fifo según tu nombre:",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = FifoColors.NavyPrimary
                        )
                    }
                    TextButton(
                        onClick = { suggestionBatch++ },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = "Otras opciones",
                            tint = FifoColors.NavyPrimary,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Ver más",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = FifoColors.NavyPrimary
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    recommendedUsernames.forEach { sug ->
                        val isSelected = usernameHandle.equals(sug, ignoreCase = true)
                        Surface(
                            onClick = { usernameHandle = sug },
                            shape = RoundedCornerShape(18.dp),
                            color = if (isSelected) FifoColors.NavyPrimary else FifoColors.SlateSurface,
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (isSelected) FifoColors.NavyPrimary else Color(0xFFCBD5E1)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = sug,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) Color.White else FifoColors.LightTextPrimary
                                )
                                if (isSelected) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Button(
                onClick = {
                    val cleanName = fullName.trim()
                    val clean = usernameHandle.trim().removePrefix("@")
                    val nameMod = FifoContentFilter.validateFullName(cleanName)
                    val handleMod = FifoContentFilter.validateUsername(clean)

                    if (cleanName.isBlank() || cleanName.equals("Usuario", ignoreCase = true)) {
                        android.widget.Toast.makeText(context, "Por favor escribe tu nombre y apellido", android.widget.Toast.LENGTH_SHORT).show()
                    } else if (!nameMod.isValid) {
                        android.widget.Toast.makeText(context, nameMod.message ?: "El nombre contiene términos no permitidos", android.widget.Toast.LENGTH_LONG).show()
                    } else if (clean.isBlank()) {
                        android.widget.Toast.makeText(context, "Por favor elige un @ID para tu perfil", android.widget.Toast.LENGTH_SHORT).show()
                    } else if (!handleMod.isValid) {
                        android.widget.Toast.makeText(context, handleMod.message ?: "El @ID no está permitido por seguridad", android.widget.Toast.LENGTH_LONG).show()
                    } else if (isHandleTaken) {
                        android.widget.Toast.makeText(context, "Ese @ID ya está en uso. Por favor elige una de las sugerencias de Fifo.", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        currentPhase = SetupPhase.TURN_ON_FIFO
                    }
                },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Guardar @ID y continuar", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.width(8.dp))
                    Icon(Icons.Default.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── FASE 2: PRENDE A FIFO PARA TERMINAR EL SETUP ─────────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.TURN_ON_FIFO) {
            Spacer(modifier = Modifier.height(10.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(26.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .background(FifoColors.HeroBlueCard, CircleShape)
                            .border(2.dp, Color(0xFFBAE6FD), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        FifoFace(size = 76.dp, isDarkTheme = false)
                    }

                    Spacer(modifier = Modifier.height(20.dp))

                    Text(
                        text = "¡Ahora prende a tu robot Fifo!",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.NavyPrimary,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Presiona el botón de encendido de tu Fifo. Fifo te hará las preguntas restantes.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FifoColors.SlateStrong,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(22.dp))

                    // Tarjeta explicativa amigable
                    Surface(
                        color = FifoColors.HeroBlueCard,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.SmartToy, contentDescription = null, tint = FifoColors.NavyPrimary, modifier = Modifier.size(24.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = "Fifo se encargará del resto",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = FifoColors.NavyPrimary
                                )
                                Text(
                                    text = "Te preguntará tu cumpleaños, cómo te identificas y qué cosas te gustan.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = FifoColors.NavyPrimary.copy(alpha = 0.85f)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(26.dp))

                    Button(
                        onClick = { currentPhase = SetupPhase.FIFO_QUESTION_BIRTHDAY },
                        shape = RoundedCornerShape(22.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                    ) {
                        Text("Ya encendí a Fifo", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── PREGUNTA 1 DE FIFO: AÑO Y FECHA DE NACIMIENTO (CUMPLEAÑOS) ──
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_QUESTION_BIRTHDAY) {
            FifoConversationHeader(
                questionTitle = "¿En qué año naciste y tu cumpleaños?",
                questionSpeech = "¡Hola $fullName! Qué gran alegría conocerte. Para empezar a celebrar tus momentos especiales... ¿En qué año naciste y qué día celebras tu cumpleaños?"
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text("Día y mes de cumpleaños", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = birthDayMonth,
                onValueChange = { birthDayMonth = it },
                placeholder = { Text("Ej. 14 de Mayo", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text("Año de nacimiento", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = birthYear,
                onValueChange = { birthYear = it },
                placeholder = { Text("Ej. 1958", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Tarjeta de cálculo y empatía de Fifo
            Surface(
                color = FifoColors.HeroBlueCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Cake, contentDescription = null, tint = FifoColors.NavyPrimary, modifier = Modifier.size(22.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = if (ageCalculated.isNotBlank()) "Edad estimada: $ageCalculated años" else "Ingresa tu año de nacimiento",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Text(
                            text = if (birthDayMonth.isNotBlank() && birthYear.isNotBlank()) {
                                "Fifo guardará tu fecha ($birthDayMonth de $birthYear) para saludarte con cariño."
                            } else {
                                "Fifo recordará tu cumpleaños para felicitarte y celebrar contigo."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = FifoColors.NavyPrimary.copy(alpha = 0.85f)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Button(
                onClick = { currentPhase = SetupPhase.FIFO_QUESTION_GENDER },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Siguiente pregunta de Fifo →", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── PREGUNTA 2 DE FIFO: GÉNERO E IDENTIDAD ───────────────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_QUESTION_GENDER) {
            FifoConversationHeader(
                questionTitle = "¿Cómo te identificas?",
                questionSpeech = "¿Cómo te identificas? Así sabré siempre cómo dirigirme a ti con el mayor cariño y respeto."
            )

            Spacer(modifier = Modifier.height(24.dp))

            val genderOptions = listOf(
                "Mujer" to "Dirigirse como doña, amiga o por tu nombre femenino",
                "Hombre" to "Dirigirse como don, amigo o por tu nombre masculino",
                "No binario" to "Dirigirse de forma neutra y personalizada",
                "Prefiero no decirlo" to "Dirigirse únicamente por tu nombre"
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                genderOptions.forEach { (option, desc) ->
                    val isSelected = gender == option
                    Surface(
                        onClick = { gender = option },
                        shape = RoundedCornerShape(18.dp),
                        color = if (isSelected) FifoColors.BlueSoftPill else Color.White,
                        border = androidx.compose.foundation.BorderStroke(
                            1.5.dp,
                            if (isSelected) FifoColors.BlueAccentDark else FifoColors.LightCardBorder
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .background(if (isSelected) FifoColors.NavyPrimary else Color.Transparent, CircleShape)
                                    .border(1.5.dp, if (isSelected) FifoColors.NavyPrimary else Color(0xFFCBD5E1), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isSelected) {
                                    Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                                }
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column {
                                Text(
                                    text = option,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isSelected) FifoColors.NavyPrimary else FifoColors.LightTextPrimary
                                )
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = FifoColors.SlateStrong
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Button(
                onClick = { currentPhase = SetupPhase.FIFO_QUESTION_CITY },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Siguiente pregunta de Fifo →", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── PREGUNTA 3 DE FIFO: CIUDAD O COMUNA ──────────────────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_QUESTION_CITY) {
            FifoConversationHeader(
                questionTitle = "¿En qué ciudad vives?",
                questionSpeech = "¿En qué ciudad o comuna vives? Me servirá para saber el clima de tus mañanas y actividades de tu zona."
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text("Ciudad o lugar de residencia", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = FifoColors.LightTextPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(
                value = city,
                onValueChange = { city = it },
                placeholder = { Text("Ej. Santiago, Chile", style = MaterialTheme.typography.bodyMedium, color = FifoColors.SlateStrong) },
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedBorderColor = FifoColors.BlueAccentDark,
                    unfocusedBorderColor = FifoColors.LightCardBorder
                ),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Spacer(modifier = Modifier.height(14.dp))

            Text("Sugerencias rápidas:", style = MaterialTheme.typography.labelLarge, color = FifoColors.SlateStrong)
            Spacer(modifier = Modifier.height(8.dp))

            val quickCities = listOf("Santiago, Chile", "Valparaíso", "Concepción", "La Serena", "Viña del Mar")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                quickCities.forEach { item ->
                    Surface(
                        onClick = { city = item },
                        shape = RoundedCornerShape(12.dp),
                        color = if (city == item) FifoColors.BlueSoftPill else Color.White,
                        border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder)
                    ) {
                        Text(
                            text = item,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = FifoColors.NavyPrimary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Button(
                onClick = { currentPhase = SetupPhase.FIFO_QUESTION_TASTES },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Siguiente pregunta de Fifo →", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── PREGUNTA 4 DE FIFO: PRIMEROS GUSTOS E INTERESES ───────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_QUESTION_TASTES) {
            FifoConversationHeader(
                questionTitle = "¿Cuáles son tus pasatiempos favoritos?",
                questionSpeech = "Y para empezar nuestras charlas cotidianas... ¿Qué temas o pasatiempos te alegran el día? Elige los que más disfrutes:"
            )

            Spacer(modifier = Modifier.height(20.dp))

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                defaultInterests.chunked(2).forEach { rowPair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowPair.forEach { item ->
                            val isSelected = item in selectedInterests
                            Surface(
                                onClick = {
                                    selectedInterests = if (isSelected) {
                                        selectedInterests - item
                                    } else {
                                        selectedInterests + item
                                    }
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = if (isSelected) FifoColors.BlueSoftPill else Color.White,
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    if (isSelected) FifoColors.BlueAccentDark else FifoColors.LightCardBorder
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(18.dp)
                                            .background(
                                                if (isSelected) FifoColors.NavyPrimary else Color.Transparent,
                                                CircleShape
                                            )
                                            .border(
                                                1.dp,
                                                if (isSelected) FifoColors.NavyPrimary else Color(0xFFCBD5E1),
                                                CircleShape
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (isSelected) {
                                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                        }
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = item,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isSelected) FifoColors.NavyPrimary else FifoColors.LightTextPrimary
                                    )
                                }
                            }
                        }
                        if (rowPair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Tarjeta recordatoria empática
            Surface(
                color = FifoColors.HeroBlueCard,
                shape = RoundedCornerShape(16.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FifoFace(size = 28.dp, isDarkTheme = false)
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Si falta algún gusto, Fifo lo irá sumando en sus charlas contigo.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FifoColors.NavyPrimary.copy(alpha = 0.85f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            Button(
                onClick = { currentPhase = SetupPhase.FIFO_SETUP_READY },
                shape = RoundedCornerShape(22.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Siguiente: Permisos y Llamadas →", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── FASE 5: PERMISOS Y ASISTENTE EN LLAMADAS ─────────────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.SETUP_PERMISSIONS) {
            val context = LocalContext.current
            var isA11yActive by remember { mutableStateOf(FifoAccessibilityService.isEnabled(context)) }

            LaunchedEffect(Unit) {
                while (true) {
                    isA11yActive = FifoAccessibilityService.isEnabled(context)
                    kotlinx.coroutines.delay(1000)
                }
            }

            Surface(
                color = FifoColors.HeroBlueCard,
                shape = RoundedCornerShape(22.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .background(Color.White, CircleShape)
                            .border(1.5.dp, Color(0xFFBAE6FD), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        FifoFace(size = 40.dp, isDarkTheme = false)
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = "Permisos de Fifo",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = FifoColors.NavyPrimary
                        )
                        Text(
                            text = "Para escucharte y ayudarte con tus llamadas.",
                            style = MaterialTheme.typography.bodySmall,
                            color = FifoColors.SlateStrong
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = "Configuración del celular",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = FifoColors.LightTextPrimary
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Para que tu experiencia sea completa, Fifo necesita acceso a las funciones del teléfono.",
                style = MaterialTheme.typography.bodyMedium,
                color = FifoColors.SlateStrong,
            )

            Spacer(modifier = Modifier.height(16.dp))

            // ── Tarjeta 1: Micrófono Continuo 24/7 (Permitir Siempre) ──
            Surface(
                color = Color(0xFFF0F9FF),
                shape = RoundedCornerShape(22.dp),
                border = androidx.compose.foundation.BorderStroke(1.5.dp, Color(0xFF38BDF8)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(FifoColors.BluePrimary, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "1. Micrófono Continuo 24/7",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = FifoColors.NavyPrimary
                            )
                            Text(
                                text = "CLAVE · Configurar en 'Permitir siempre'",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = FifoColors.BluePrimary
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Para escucharte con la pantalla apagada o usando otras apps, Fifo necesita el micrófono en «Permitir siempre».",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FifoColors.NavyPrimary,
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        color = Color(0xFFFEF3C7),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Aviso para celulares Xiaomi / POCO: El sistema silencia el micrófono al salir de la app si no configuras «Permitir siempre» e «Inicio automático».",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF92400E),
                            modifier = Modifier.padding(8.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { showMicGuideDialogInSetup = true },
                        colors = ButtonDefaults.buttonColors(containerColor = FifoColors.BluePrimary),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Configurar Micrófono 'Permitir siempre' →",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // ── Tarjeta 2: Otras funciones básicas (Llamadas, GPS, Bluetooth) ──
            Surface(
                color = Color.White,
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.PhoneAndroid, contentDescription = null, tint = FifoColors.LightTextSecondary, modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("2. Otras funciones básicas del teléfono", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = FifoColors.NavyPrimary)
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "• Llamadas y Contactos: Para saber quién llama y contestar por voz.\n• Bluetooth: Para conectar con tu robot Fifo.\n• Ubicación: Para decirte dónde estás o guiarte a locales.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FifoColors.SlateStrong,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = {
                            try {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:com.fifo.voicepipeline")
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                // Ignore
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().height(44.dp)
                    ) {
                        Text("Revisar Permisos de la App", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Tarjeta 2: Asistente en Llamadas (Accesibilidad)
            Surface(
                color = if (isA11yActive) Color(0xFFF0FDF4) else Color(0xFFFFFBEB),
                shape = RoundedCornerShape(20.dp),
                border = androidx.compose.foundation.BorderStroke(1.5.dp, if (isA11yActive) Color(0xFF86EFAC) else Color(0xFFFDE68A)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (isA11yActive) Icons.Default.CheckCircle else Icons.Default.PhoneInTalk,
                            contentDescription = null,
                            tint = if (isA11yActive) Color(0xFF16A34A) else Color(0xFFD97706),
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "3. Asistente en Llamadas",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = FifoColors.NavyPrimary
                            )
                            Text(
                                text = if (isA11yActive) "¡Activo y listo!" else "Recomendado para llamadas",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = if (isA11yActive) FifoColors.SuccessStrong else FifoColors.SlateStrong
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Fifo contesta y cuelga en llamadas de celular, WhatsApp, WeChat y videollamadas.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FifoColors.SlateStrong,
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    if (!isA11yActive) {
                        Button(
                            onClick = { showCallGuideDialogInSetup = true },
                            colors = ButtonDefaults.buttonColors(containerColor = FifoColors.BluePrimary),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) {
                            Text("Ver pasos de activación (Xiaomi / Android)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = Color.White)
                        }
                    } else {
                        Surface(
                            color = FifoColors.SuccessContainerLight,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Fifo podrá asistirte durante cualquier llamada o videollamada.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = FifoColors.SuccessInk,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Button(
                onClick = { currentPhase = SetupPhase.FIFO_SETUP_READY },
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
            ) {
                Text("Continuar a Resumen Final →", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        // ══════════════════════════════════════════════════════════════
        // ── FASE FINAL: SETUP COMPLETADO POR FIFO ────────────────────
        // ══════════════════════════════════════════════════════════════
        else if (currentPhase == SetupPhase.FIFO_SETUP_READY) {
            Surface(
                color = Color.White,
                shape = RoundedCornerShape(26.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.LightCardBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(90.dp)
                            .background(FifoColors.HeroBlueCard, CircleShape)
                            .border(2.dp, FifoColors.BlueAccentDark, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        FifoFace(size = 70.dp, isDarkTheme = false)
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Text(
                        text = "¡Setup completado por Fifo!",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.NavyPrimary,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "Fifo registró tus datos y preparó tu perfil a partir de tus respuestas.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FifoColors.SlateStrong,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    // Tarjeta Resumen del Perfil creado por Fifo
                    Surface(
                        color = Color(0xFFF8FAFC),
                        shape = RoundedCornerShape(18.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, FifoColors.SlateBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = "Resumen de tu perfil:",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = FifoColors.NavyPrimary
                            )
                            Spacer(modifier = Modifier.height(10.dp))

                            SetupSummaryRow(icon = Icons.Default.Person, label = "Nombre y Apellido:", value = fullName.ifBlank { "No especificado" })
                            SetupSummaryRow(icon = Icons.Default.AlternateEmail, label = "ID en Fifo Amigos:", value = usernameHandle.ifBlank { "@usuario" })
                            SetupSummaryRow(icon = Icons.Default.Cake, label = "Cumpleaños:", value = if (birthYear.isNotBlank()) "$birthDayMonth ($birthYear) · $ageCalculated años" else "No especificado")
                            SetupSummaryRow(icon = Icons.Default.Face, label = "Identidad:", value = gender.ifBlank { "No especificado" })
                            SetupSummaryRow(icon = Icons.Default.LocationOn, label = "Ciudad:", value = city.ifBlank { "No especificado" })

                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Gustos que Fifo recordará:",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = FifoColors.LightTextPrimary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                selectedInterests.forEach { item ->
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = FifoColors.BlueSoftPill
                                    ) {
                                        Text(
                                            text = item,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = FifoColors.NavyPrimary,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))

                    Button(
                        onClick = {
                            onComplete(
                                fullName.ifBlank { email.substringBefore("@").ifBlank { "Usuario" } },
                                usernameHandle.removePrefix("@").ifBlank { email.substringBefore("@").ifBlank { "usuario" } },
                                ageCalculated,
                                selectedInterests.toList(),
                                "$birthDayMonth ($birthYear)",
                                birthYear,
                                gender,
                                city,
                                email
                            )
                        },
                        shape = RoundedCornerShape(22.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = FifoColors.NavyPrimary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("¡Empezar a hablar con Fifo!", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                            Spacer(modifier = Modifier.width(8.dp))
                            Icon(Icons.Default.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(36.dp))
        }

        if (showCallGuideDialogInSetup) {
            CallAssistantGuideDialog(
                onDismiss = { showCallGuideDialogInSetup = false }
            )
        }

        if (showMicGuideDialogInSetup) {
            BackgroundMicGuideDialog(
                onDismiss = { showMicGuideDialogInSetup = false }
            )
        }
    }
}

/**
 * Cabecera con globo de diálogo conversacional animado de Fifo
 */
@Composable
private fun FifoConversationHeader(
    questionTitle: String,
    questionSpeech: String
) {
    Surface(
        color = FifoColors.HeroBlueCard,
        shape = RoundedCornerShape(22.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFBAE6FD)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .background(Color.White, CircleShape)
                        .border(1.5.dp, Color(0xFFBAE6FD), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    FifoFace(size = 34.dp, isDarkTheme = false)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Fifo pregunta:",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.BluePrimary
                    )
                    Text(
                        text = questionTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = FifoColors.NavyPrimary
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Surface(
                color = Color.White,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "« $questionSpeech »",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = FifoColors.NavyPrimary,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
    }
}

@Composable
private fun SetupSummaryRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = FifoColors.NavyPrimary, modifier = Modifier.size(15.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = FifoColors.SlateStrong
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
            color = FifoColors.LightTextPrimary
        )
    }
}
