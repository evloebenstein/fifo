package com.fifo.voicepipeline.ui.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.fifo.voicepipeline.data.AppGraph
import com.fifo.voicepipeline.data.device.DeviceState
import com.fifo.voicepipeline.data.modules.CommunityModule
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.RelationalGraphModule
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.session.ContinuousListeningState
import com.fifo.voicepipeline.data.session.SessionPort
import com.fifo.voicepipeline.data.session.UserSession
import com.fifo.voicepipeline.telephony.CallStateCoordinator
import com.fifo.voicepipeline.ui.components.GoogleUserData

/**
 * Crea un *state holder* de pantalla a partir del [AppGraph] (ADR-0049).
 *
 * Los dueños del estado son los módulos del grafo; el holder es una proyección
 * de solo lectura más los comandos que la pantalla necesita. Por eso `remember`
 * alcanza: al recrearse la actividad no se pierde nada, porque los `StateFlow`
 * viven en los módulos y no en el holder.
 */
@Composable
fun <T> fifoStateHolder(create: (AppGraph) -> T): T =
    remember { create(AppGraph.requireInstance()) }

/**
 * Decisión de bienvenida con Google para un perfil ya existente (issue #14).
 *
 * Costura mínima y pura (sin Android) que decide el camino de autenticación:
 * - con un [idToken] verificado (no nulo ni en blanco) autentica contra el
 *   backend vía [verifiedLogin], que deriva la identidad remota del token; el
 *   perfil local [existingUserId] NO se usa como identidad backend;
 * - sin token verificado (AccountPicker del sistema / solo local) conserva el
 *   cambio de perfil local [localSwitch] sobre [existingUserId] y no afirma
 *   ninguna identidad fabricada ante `/auth/google`.
 *
 * No posee estado: recibe las operaciones del dueño de la sesión. La prueba
 * `WelcomeGoogleSignInTest` ejercita esta decisión contra el cliente real de
 * backend sobre MockWebServer.
 */
internal suspend fun performWelcomeGoogleSignIn(
    idToken: String?,
    googleId: String,
    email: String,
    fullName: String,
    avatarUrl: String?,
    existingUserId: String,
    verifiedLogin: suspend (idToken: String, googleId: String, email: String, fullName: String, avatarUrl: String?) -> Boolean,
    localSwitch: (String) -> Unit
): Boolean =
    if (!idToken.isNullOrBlank()) {
        verifiedLogin(idToken, googleId, email, fullName, avatarUrl)
    } else {
        localSwitch(existingUserId)
        true
    }

/**
 * Proyección de la sesión: perfil activo, login y cambio de perfil.
 * La usan la pantalla principal, el login y el diálogo de Google.
 */
class SessionStateHolder internal constructor(
    private val session: SessionPort,
    identity: UserIdentityModule
) {
    /**
     * Constructor de producción: adapta el dueño real [UserSession] al puerto
     * estrecho [SessionPort]. Es un reenvío puro, sin lógica nueva; los call sites
     * (`MainScreen`, `LoginScreen`, `GoogleSignInDialog`) siguen pasando
     * `graph.session` sin cambios. La costura del puerto permite que una prueba
     * JVM construya el holder con un doble observable de la sesión y ejercite la
     * delegación real de `completeWelcomeGoogleSignIn`.
     */
    constructor(userSession: UserSession, identity: UserIdentityModule) : this(
        session = object : SessionPort {
            override fun findUserByEmailOrId(email: String, googleId: String): String? =
                userSession.findUserByEmailOrId(email, googleId)

            override fun switchUserProfile(newUserId: String) =
                userSession.switchUserProfile(newUserId)

            override suspend fun loginWithGoogle(
                idToken: String?,
                googleId: String,
                email: String,
                fullName: String,
                avatarUrl: String?,
                estimatedAge: Int?,
                city: String?
            ): Boolean = userSession.loginWithGoogle(
                idToken = idToken,
                googleId = googleId,
                email = email,
                fullName = fullName,
                avatarUrl = avatarUrl,
                estimatedAge = estimatedAge,
                city = city
            )

            override suspend fun loginWithIdentifier(identifier: String): Boolean =
                userSession.loginWithIdentifier(identifier)

            override suspend fun createProfileAndStart(
                fullName: String,
                username: String?,
                birthDate: String?,
                birthYear: Int?,
                estimatedAge: Int?,
                gender: String,
                city: String,
                initialTastes: List<String>,
                email: String?
            ): String? = userSession.createProfileAndStart(
                fullName = fullName,
                username = username,
                birthDate = birthDate,
                birthYear = birthYear,
                estimatedAge = estimatedAge,
                gender = gender,
                city = city,
                initialTastes = initialTastes,
                email = email
            )
        },
        identity = identity
    )

    val userProfile = identity.userProfile

    fun findUserByEmailOrId(email: String, googleId: String): String? =
        session.findUserByEmailOrId(email, googleId)

    fun switchUserProfile(newUserId: String) = session.switchUserProfile(newUserId)

    suspend fun loginWithGoogle(
        idToken: String? = null,
        googleId: String,
        email: String,
        fullName: String,
        avatarUrl: String? = null,
        estimatedAge: Int? = null,
        city: String? = null
    ): Boolean = session.loginWithGoogle(
        idToken = idToken,
        googleId = googleId,
        email = email,
        fullName = fullName,
        avatarUrl = avatarUrl,
        estimatedAge = estimatedAge,
        city = city
    )

    suspend fun loginWithIdentifier(identifier: String): Boolean =
        session.loginWithIdentifier(identifier)

    /**
     * Bienvenida con Google cuando ya existe un perfil local ([existingUserId]).
     *
     * Delega la decisión verificada-o-local en [performWelcomeGoogleSignIn]:
     * un `id_token` verificado establece sesión de backend con
     * [UserSession.loginWithGoogle] (la identidad remota la deriva el backend,
     * igual que `LoginScreen`); sin token, conserva el cambio de perfil local.
     * El holder no posee estado: solo delega comandos al dueño de la sesión.
     */
    suspend fun completeWelcomeGoogleSignIn(
        googleUser: GoogleUserData,
        existingUserId: String
    ): Boolean = performWelcomeGoogleSignIn(
        idToken = googleUser.idToken,
        googleId = googleUser.googleId,
        email = googleUser.email,
        fullName = googleUser.fullName,
        avatarUrl = googleUser.photoUrl,
        existingUserId = existingUserId,
        verifiedLogin = { idToken, googleId, email, fullName, avatarUrl ->
            loginWithGoogle(
                idToken = idToken,
                googleId = googleId,
                email = email,
                fullName = fullName,
                avatarUrl = avatarUrl
            )
        },
        localSwitch = { switchUserProfile(it) }
    )

    suspend fun createProfileAndStart(
        fullName: String,
        username: String? = null,
        birthDate: String? = null,
        birthYear: Int? = null,
        estimatedAge: Int? = null,
        gender: String = "Mujer",
        city: String = "Santiago, Chile",
        initialTastes: List<String> = emptyList(),
        email: String? = null
    ): String? = session.createProfileAndStart(
        fullName = fullName,
        username = username,
        birthDate = birthDate,
        birthYear = birthYear,
        estimatedAge = estimatedAge,
        gender = gender,
        city = city,
        initialTastes = initialTastes,
        email = email
    )
}

/**
 * Proyección de la conversación para la UI: memoria visible, llamada entrante y
 * escucha continua. `HomeScreen` y `VoiceInteractionSheet` la comparten para no
 * duplicar comandos de telefonía.
 */
class VoiceUiStateHolder(
    private val memory: EpisodicMemoryModule,
    private val identity: UserIdentityModule,
    private val telephony: CallStateCoordinator,
    private val listening: ContinuousListeningState
) {
    val memories = memory.memories
    val reminders = memory.reminders
    val conversations = memory.conversations
    val incomingCall = telephony.incomingCall
    val isContinuousListening = listening.active

    fun answerCall(): Boolean = telephony.answerCurrentCall()

    fun hangupCall(): Boolean = telephony.hangupCurrentCall()

    fun stopContinuousListening() = listening.request(false)

    fun addMemory(emoji: String, title: String, detail: String) {
        memory.addMemory(identity.userProfile.value.id, emoji, title, detail)
    }

    fun removeMemory(id: String) {
        memory.removeMemory(identity.userProfile.value.id, id)
    }

    fun removeConversation(id: String) {
        memory.removeConversation(identity.userProfile.value.id, id)
    }
}

/** Proyección de comunidad y grafo relacional para `ActivitiesScreen`. */
class ActivitiesStateHolder(
    private val community: CommunityModule,
    private val relationalGraph: RelationalGraphModule,
    private val memory: EpisodicMemoryModule,
    private val identity: UserIdentityModule
) {
    val activities = community.communityActivities
    val userProfile = identity.userProfile
    val tastes = memory.tastes
    val contacts = relationalGraph.contacts

    fun toggleJoin(activityId: String) =
        community.toggleJoinActivity(activityId, identity.userProfile.value.id)

    fun suggestActivity(ideaPrompt: String, userTastes: List<String>) =
        com.fifo.voicepipeline.data.modules.ActivitySuggestionPolicy.draft(
            ideaPrompt = ideaPrompt,
            userTastes = userTastes,
            organizerId = identity.userProfile.value.id,
            organizerName = identity.userProfile.value.fullName
        )

    fun createActivity(
        title: String,
        description: String,
        dateLabel: String,
        locationName: String,
        spotsMax: Int = 10,
        iconCategory: String = "nature",
        targetTastes: List<String> = emptyList(),
        organizerType: String = "user",
        organizerName: String? = null
    ): String = community.createActivity(
        title = title,
        description = description,
        dateLabel = dateLabel,
        locationName = locationName,
        organizerId = identity.userProfile.value.id,
        spotsMax = spotsMax,
        iconCategory = iconCategory,
        targetTastes = targetTastes,
        organizerType = organizerType,
        organizerName = organizerName
    )

    fun appearancesByContact() = relationalGraph.appearancesByContact()

    fun pendingPhoneHintsByContact() = relationalGraph.pendingPhoneHintsByContact()

    fun confirmPhoneHint(hintId: String): Boolean = relationalGraph.confirmPhoneHint(hintId)

    fun discardPhoneHint(hintId: String) = relationalGraph.discardPhoneHint(hintId)
}

/** Proyección del perfil para `ProfileScreen`. */
class ProfileStateHolder(
    private val session: UserSession,
    identity: UserIdentityModule,
    memory: EpisodicMemoryModule,
    community: CommunityModule
) {
    val userProfile = identity.userProfile
    val tastes = memory.tastes
    val tasteStories = memory.tasteStories
    val socialPosts = community.socialPosts

    fun updateDemographics(
        fullName: String? = null,
        username: String? = null,
        birthDate: String? = null,
        birthYear: Int? = null,
        gender: String? = null,
        city: String? = null
    ) = session.updateDemographics(fullName, username, birthDate, birthYear, gender, city)
}

/** Proyección de la red de amigos para `FriendsScreen`. */
class FriendsStateHolder(
    identity: UserIdentityModule,
    community: CommunityModule,
    private val relationalGraph: RelationalGraphModule
) {
    val userProfile = identity.userProfile
    val socialPosts = community.socialPosts

    fun syncFifoFriends(friends: List<com.fifo.voicepipeline.data.model.FriendRecommendation>): Int =
        relationalGraph.ingestFifoFriends(friends)
}

/** Proyección del robot Fifo para el buscador de dispositivo. */
class DeviceUiStateHolder(
    private val device: DeviceState
) {
    val location = device.location

    fun triggerBeep(beeping: Boolean) = device.triggerBeep(beeping)
}
