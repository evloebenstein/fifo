package com.fifo.voicepipeline.data.session

/**
 * Costura estrecha de las operaciones de sesión que proyecta `SessionStateHolder`
 * (ADR-0049/0050: el holder delega comandos al dueño, no posee estado).
 *
 * Expone exactamente lo que el holder usa: búsqueda de perfil, cambio de perfil
 * local, login verificado con Google, login por identificador y alta de perfil en
 * el onboarding. [UserSession] sigue siendo el único dueño real de la sesión; el
 * constructor público del holder lo adapta a este puerto sin cambiar su lógica.
 *
 * Es una costura inyectable, no un estático: una prueba JVM puede implementar el
 * puerto con un doble observable (sin `Context`, SQLite ni `DeviceContactsSync`)
 * para ejercitar la delegación real del holder. No conoce Android ni la UI.
 */
interface SessionPort {
    fun findUserByEmailOrId(email: String, googleId: String): String?

    fun switchUserProfile(newUserId: String)

    suspend fun loginWithGoogle(
        idToken: String?,
        googleId: String,
        email: String,
        fullName: String,
        avatarUrl: String?,
        estimatedAge: Int?,
        city: String?
    ): Boolean

    suspend fun loginWithIdentifier(identifier: String): Boolean

    suspend fun createProfileAndStart(
        fullName: String,
        username: String?,
        birthDate: String?,
        birthYear: Int?,
        estimatedAge: Int?,
        gender: String,
        city: String,
        initialTastes: List<String>,
        email: String?
    ): String?
}