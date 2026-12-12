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
 * Prueba de UNIDAD DE LA DECISIÓN pura de bienvenida con Google (issue #14).
 *
 * Alcance exacto: ejercita SOLO [performWelcomeGoogleSignIn], la costura pura que
 * decide el camino (verificado vs local) a partir de `idToken`. NO construye
 * `SessionStateHolder` ni llama a `completeWelcomeGoogleSignIn`, y NO cubre el
 * cableado de `MainScreen`. La delegación real del holder y la frontera de red de
 * la bienvenida las fija `SessionStateHolderWelcomeTest`, que sí ejercita
 * `completeWelcomeGoogleSignIn` sobre un doble observable de la sesión.
 *
 * Lo que esta prueba garantiza, dado un `idToken`:
 *  - no nulo ni en blanco => se elige el ramo `verifiedLogin` (aquí un sustituto
 *    que llama a `FifoBackendClient.authenticateGoogleUser` sobre MockWebServer) y
 *    NO el ramo `localSwitch`;
 *  - nulo o en blanco => se elige `localSwitch` sobre `existingUserId` y NO
 *    `verifiedLogin` (cero peticiones).
 *
 * El sustituto `verifiedLogin` NO replica `UserSession.loginWithGoogle`: solo
 * devuelve `authenticateGoogleUser(...) != null` y nunca cambia de perfil, mientras
 * que el dueño real siempre cambia de perfil, devuelve `true` incluso si el backend
 * responde nulo (fallback local) y `false` ante excepción. Por eso esta prueba es
 * una prueba de la decisión, no de la bienvenida completa. Tokens e ids ficticios,
 * sin secretos reales; no requiere `google-services.json`.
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

    // Sustituto del ramo verificado: llama a la misma red que UserSession.loginWithGoogle,
    // pero NO replica su comportamiento completo (ver KDoc). Solo prueba la decisión.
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