package com.fifo.voicepipeline.ui.state

import com.fifo.voicepipeline.data.modules.InMemoryUserStorageAdapter
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.session.SessionPort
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
 * Guard de la DELEGACIÓN REAL del holder para la bienvenida con Google (issue #14,
 * ronda 2, hallazgo 1 del reviewer).
 *
 * A diferencia de `WelcomeGoogleSignInTest` (que solo ejercita la decisión pura
 * `performWelcomeGoogleSignIn` con sustitutos propios), esta prueba construye un
 * `SessionStateHolder` REAL sobre un doble observable de [SessionPort] y una
 * `UserIdentityModule` en memoria, y llama a `completeWelcomeGoogleSignIn`. El
 * login verificado del doble usa el cliente real
 * [FifoBackendClient.authenticateGoogleUser] contra un [MockWebServer], de modo
 * que se observa el `id_token` que viaja por la red.
 *
 * Cubre el punto que el reviewer demostró vacuo (M4): si la delegación del holder
 * se rompe —el ramo verificado hace un cambio de perfil local en vez de
 * `loginWithGoogle`— esta prueba FALLA:
 *  - token verificado no nulo/en blanco => exactamente un `POST /auth/google` con
 *    ese `id_token` (sin `google_id`/`email`), el login verificado de la sesión se
 *    invoca CON ese token, y NO se hace cambio de perfil local;
 *  - token nulo Y en blanco => se invoca el cambio de perfil local con
 *    `existingUserId`, NO se invoca el login verificado y hay CERO peticiones.
 *
 * Recolección laxa (el doble registra toda invocación), aserción estricta (algo se
 * envió/registró, con el caso negativo que muerde). Tokens e ids ficticios, sin
 * secretos reales; no requiere `google-services.json` ni Android.
 *
 * Residual fuera de alcance: el cableado del Composable `MainScreen.kt:111` solo se
 * verifica por compilación; protegerlo exige infra de prueba UI (no disponible).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionStateHolderWelcomeTest {

    private lateinit var server: MockWebServer
    private var originalBaseUrl: String = ""
    private lateinit var identity: UserIdentityModule
    private lateinit var session: RecordingSessionPort
    private lateinit var holder: SessionStateHolder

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

        identity = UserIdentityModule(InMemoryUserStorageAdapter())
        session = RecordingSessionPort()
        holder = SessionStateHolder(session, identity)
    }

    @After
    fun tearDown() {
        FifoBackendClient.baseUrl = originalBaseUrl
        server.shutdown()
    }

    private fun googleUser(idToken: String?): GoogleUserData = GoogleUserData(
        googleId = "google-uid-123456",
        email = "ana.perez@example.com",
        fullName = "Ana Perez",
        photoUrl = "https://example.com/ana.png",
        idToken = idToken
    )

    @Test
    fun `verified idToken delegates to session verified login and posts auth google, no local switch`() = runTest {
        val token = "fake-verified-id-token-for-welcome"

        val ok = holder.completeWelcomeGoogleSignIn(googleUser(token), EXISTING_LOCAL_ID)

        assertTrue("la bienvenida verificada debe tener éxito", ok)
        // El login verificado de la sesión se invoca CON el token (no un sustituto divergente).
        assertEquals(1, session.verifiedLogins.size)
        assertEquals(token, session.verifiedLogins.single().idToken)
        // Aserción estricta en la frontera de red: exactamente un POST /auth/google con id_token.
        assertEquals("debe enviarse exactamente una petición al backend", 1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/auth/google", req.path)
        val payload = JSONObject(req.body.readUtf8())
        assertEquals(token, payload.getString("id_token"))
        assertFalse("google_id no debe viajar como identidad fabricada", payload.has("google_id"))
        assertFalse("email no debe viajar como identidad fabricada", payload.has("email"))
        // Con token verificado NO se hace un cambio de perfil local.
        assertTrue("no debe hacerse cambio de perfil local", session.localSwitches.isEmpty())
        assertEquals(0, session.otherCalls)
    }

    @Test
    fun `null idToken delegates to local switch with existingUserId and makes no backend call`() = runTest {
        val ok = holder.completeWelcomeGoogleSignIn(googleUser(null), EXISTING_LOCAL_ID)

        assertTrue(ok)
        assertEquals(listOf(EXISTING_LOCAL_ID), session.localSwitches)
        assertTrue("sin token no debe invocarse el login verificado", session.verifiedLogins.isEmpty())
        assertEquals("sin token verificado no debe llamarse a /auth/google", 0, server.requestCount)
        assertEquals(0, session.otherCalls)
    }

    @Test
    fun `blank idToken delegates to local switch with existingUserId and makes no backend call`() = runTest {
        val ok = holder.completeWelcomeGoogleSignIn(googleUser("   "), EXISTING_LOCAL_ID)

        assertTrue(ok)
        assertEquals(listOf(EXISTING_LOCAL_ID), session.localSwitches)
        assertTrue("un token en blanco no debe invocarse el login verificado", session.verifiedLogins.isEmpty())
        assertEquals("un token en blanco no debe llamarse a /auth/google", 0, server.requestCount)
        assertEquals(0, session.otherCalls)
    }

    /**
     * Doble observable de [SessionPort]. El login verificado reproduce la llamada
     * de red real de `UserSession.loginWithGoogle` (`authenticateGoogleUser`) para
     * que la prueba observe el `id_token`; devuelve `true` como el dueño real.
     * Registra toda invocación (recolección laxa).
     */
    private class RecordingSessionPort : SessionPort {
        data class VerifiedLogin(
            val idToken: String?,
            val googleId: String,
            val email: String,
            val fullName: String,
            val avatarUrl: String?
        )

        val verifiedLogins = mutableListOf<VerifiedLogin>()
        val localSwitches = mutableListOf<String>()
        var otherCalls = 0

        override fun findUserByEmailOrId(email: String, googleId: String): String? {
            otherCalls++
            return null
        }

        override fun switchUserProfile(newUserId: String) {
            localSwitches.add(newUserId)
        }

        override suspend fun loginWithGoogle(
            idToken: String?,
            googleId: String,
            email: String,
            fullName: String,
            avatarUrl: String?,
            estimatedAge: Int?,
            city: String?
        ): Boolean {
            verifiedLogins.add(VerifiedLogin(idToken, googleId, email, fullName, avatarUrl))
            // Misma llamada de red que UserSession.loginWithGoogle para un token verificado.
            FifoBackendClient.authenticateGoogleUser(
                idToken = idToken ?: "",
                fullName = fullName,
                avatarUrl = avatarUrl
            )
            return true
        }

        override suspend fun loginWithIdentifier(identifier: String): Boolean {
            otherCalls++
            return false
        }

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
        ): String? {
            otherCalls++
            return null
        }
    }

    private companion object {
        const val EXISTING_LOCAL_ID = "usr_local_existing_99"
        const val AUTH_RESPONSE =
            """{"status":"ok","action":"login","user_id":"usr_backend_42","message":"ok"}"""
    }
}