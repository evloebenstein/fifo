package com.fifo.voicepipeline.ui.state

import com.fifo.voicepipeline.network.FifoBackendClient
import com.fifo.voicepipeline.ui.components.GoogleUserData
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Bienvenida con Google para un perfil ya existente (issue #14).
 *
 * La decisión de bienvenida vive en [performWelcomeGoogleSignIn], la costura
 * mínima que usa `SessionStateHolder.completeWelcomeGoogleSignIn` y, desde ahí,
 * `MainScreen`. Esta prueba fija el criterio de aceptación en la frontera de
 * red —el punto observable—:
 *
 *  - con un `id_token` verificado (no nulo ni en blanco) la bienvenida autentica
 *    contra el backend: se envía `POST /auth/google` con ese `id_token`, y NO se
 *    hace un simple cambio de perfil local;
 *  - sin token verificado (AccountPicker del sistema / solo local) se conserva
 *    el cambio de perfil local y NO se afirma ninguna identidad ante
 *    `/auth/google` (cero peticiones).
 *
 * El ramo verificado usa el cliente real [FifoBackendClient.authenticateGoogleUser]
 * —la misma llamada que hace `UserSession.loginWithGoogle`— apuntado a un
 * [MockWebServer], de modo que la prueba observa el `id_token` que viaja. Los
 * tokens e ids son ficticios de prueba, no secretos reales. No requiere
 * `google-services.json`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WelcomeGoogleSignInTest {

    private lateinit var server: MockWebServer
    private var originalBaseUrl: String = ""
    private val localSwitches = mutableListOf<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        // Recolección laxa: cualquier petición recibe una respuesta de auth válida.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(AUTH_RESPONSE)
        }
        server.start()
        originalBaseUrl = FifoBackendClient.baseUrl
        FifoBackendClient.baseUrl = server.url("/").toString().dropLast(1)
        localSwitches.clear()
    }

    @After
    fun tearDown() {
        FifoBackendClient.baseUrl = originalBaseUrl
        server.shutdown()
    }

    // Costura de login verificado: la misma llamada de red que UserSession.loginWithGoogle.
    private val verifiedLogin: suspend (String, String, String, String, String?) -> Boolean =
        { idToken, _, _, fullName, avatarUrl ->
            FifoBackendClient.authenticateGoogleUser(
                idToken = idToken,
                fullName = fullName,
                avatarUrl = avatarUrl
            ) != null
        }

    private fun googleUser(idToken: String?): GoogleUserData = GoogleUserData(
        googleId = "google-uid-123456",
        email = "ana.perez@example.com",
        fullName = "Ana Perez",
        photoUrl = "https://example.com/ana.png",
        idToken = idToken
    )

    @Test
    fun `verified idToken authenticates against backend auth google and does not local switch`() = runTest {
        val user = googleUser("fake-verified-id-token-for-welcome")

        val ok = performWelcomeGoogleSignIn(
            idToken = user.idToken,
            googleId = user.googleId,
            email = user.email,
            fullName = user.fullName,
            avatarUrl = user.photoUrl,
            existingUserId = EXISTING_LOCAL_ID,
            verifiedLogin = verifiedLogin,
            localSwitch = { localSwitches.add(it) }
        )

        assertTrue("el login verificado debe tener éxito", ok)
        // Aserción estricta: algo se envió realmente, y es exactamente el endpoint de auth.
        assertEquals("debe enviarse exactamente una petición al backend", 1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/auth/google", req.path)
        val payload = JSONObject(req.body.readUtf8())
        assertEquals("fake-verified-id-token-for-welcome", payload.getString("id_token"))
        assertFalse("google_id no debe viajar como identidad fabricada", payload.has("google_id"))
        assertFalse("email no debe viajar como identidad fabricada", payload.has("email"))
        assertTrue("con token verificado no debe hacerse un cambio de perfil local", localSwitches.isEmpty())
    }

    @Test
    fun `null idToken keeps local profile switch and makes no backend call`() = runTest {
        val user = googleUser(null)

        val ok = performWelcomeGoogleSignIn(
            idToken = user.idToken,
            googleId = user.googleId,
            email = user.email,
            fullName = user.fullName,
            avatarUrl = user.photoUrl,
            existingUserId = EXISTING_LOCAL_ID,
            verifiedLogin = verifiedLogin,
            localSwitch = { localSwitches.add(it) }
        )

        assertTrue(ok)
        // El camino local sí ocurrió (no es un no-op) y no se afirmó identidad ante el backend.
        assertEquals(listOf(EXISTING_LOCAL_ID), localSwitches)
        assertEquals("sin token verificado no debe llamarse a /auth/google", 0, server.requestCount)
    }

    @Test
    fun `blank idToken keeps local profile switch and makes no backend call`() = runTest {
        val user = googleUser("   ")

        val ok = performWelcomeGoogleSignIn(
            idToken = user.idToken,
            googleId = user.googleId,
            email = user.email,
            fullName = user.fullName,
            avatarUrl = user.photoUrl,
            existingUserId = EXISTING_LOCAL_ID,
            verifiedLogin = verifiedLogin,
            localSwitch = { localSwitches.add(it) }
        )

        assertTrue(ok)
        assertEquals(listOf(EXISTING_LOCAL_ID), localSwitches)
        assertEquals("un token en blanco no debe llamarse a /auth/google", 0, server.requestCount)
    }

    private companion object {
        const val EXISTING_LOCAL_ID = "usr_local_existing_99"
        const val AUTH_RESPONSE =
            """{"status":"ok","action":"login","user_id":"usr_backend_42","message":"ok"}"""
    }
}