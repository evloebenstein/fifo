package com.fifo.voicepipeline.network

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Tests de seguridad de la autenticación contra el backend (issue #9).
 *
 * Prueban en la frontera de red —el punto observable de los criterios de
 * aceptación— que:
 *  - `/auth/google` recibe un `id_token` real y NO un `google_id`/`email`
 *    fabricado como identidad;
 *  - sin token verificado no se hace petición (perfil solo local);
 *  - `X-Fifo-Device-Token` se añade cuando está configurado y se omite cuando
 *    está vacío (CI sin local.properties);
 *  - el `user_id` efectivo lo deriva el backend, no el cliente.
 *
 * Usa [MockWebServer] para capturar método, ruta, cabeceras y cuerpo. Los
 * valores de token aquí son ficticios de prueba, no secretos reales.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendAuthSecurityTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = if (request.path == "/users") """{"users":[]}""" else AUTH_RESPONSE
                return MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun http(deviceToken: String): BackendHttp =
        BackendHttp(deviceToken).apply {
            baseUrl = server.url("/").toString().dropLast(1)
        }

    // ── /auth/google: identidad verificada, sin fabricación ───────────────────

    @Test
    fun `authenticateGoogleUser envia id_token y no google_id ni email fabricados`() = runTest {
        val adapter = BackendAccountAdapter(http("test-device-token"))
        val result = adapter.authenticateGoogleUser(
            idToken = "fake-id-token-for-test",
            fullName = "Ana Perez",
            avatarUrl = "https://example.com/a.png",
            estimatedAge = 70,
            city = "Santiago, Chile"
        )
        assertEquals("usr_backend_42", result?.userId)
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/auth/google", req.path)
        val body = req.body.readUtf8()
        val payload = JSONObject(body)
        assertEquals("fake-id-token-for-test", payload.getString("id_token"))
        assertFalse("google_id no debe viajar como identidad", payload.has("google_id"))
        assertFalse("email no debe viajar como identidad", payload.has("email"))
        assertFalse("ninguna identidad goog_ fabricada debe llegar a /auth/google", body.contains("goog_"))
        // Respaldos de presentación sí viajan; no son identidad.
        assertEquals("Ana Perez", payload.getString("full_name"))
        assertEquals("https://example.com/a.png", payload.getString("avatar_url"))
        assertEquals(70, payload.getInt("estimated_age"))
        assertEquals("Santiago, Chile", payload.getString("city"))
    }

    @Test
    fun `user_id efectivo viene del backend y no del cliente`() = runTest {
        val adapter = BackendAccountAdapter(http(""))
        val result = adapter.authenticateGoogleUser(idToken = "fake-id-token-for-test", fullName = "Ana")
        assertEquals("usr_backend_42", result?.userId)
    }

    @Test
    fun `idToken vacio o en blanco no hace peticion a auth google`() = runTest {
        val adapter = BackendAccountAdapter(http("test-device-token"))
        assertNull(adapter.authenticateGoogleUser(idToken = "", fullName = "Ana"))
        assertNull(adapter.authenticateGoogleUser(idToken = "   ", fullName = "Ana"))
        assertEquals("sin token verificado no debe hacerse ninguna petición", 0, server.requestCount)
    }

    // ── X-Fifo-Device-Token ───────────────────────────────────────────────────

    @Test
    fun `cabecera de dispositivo presente en users y login cuando esta configurada`() = runTest {
        val token = "test-device-token"
        val adapter = BackendAccountAdapter(http(token))
        adapter.fetchAllUsers()
        adapter.loginUser("ana")
        assertEquals(2, server.requestCount)
        val users = server.takeRequest()
        val login = server.takeRequest()
        assertEquals("GET", users.method)
        assertEquals("/users", users.path)
        assertEquals(token, users.getHeader(DEVICE_TOKEN_HEADER))
        assertEquals("POST", login.method)
        assertEquals("/auth/login", login.path)
        assertEquals(token, login.getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `cabecera de dispositivo presente tambien en auth google cuando esta configurada`() = runTest {
        val token = "test-device-token"
        val adapter = BackendAccountAdapter(http(token))
        adapter.authenticateGoogleUser(idToken = "fake-id-token-for-test")
        assertEquals(token, server.takeRequest().getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `cabecera de dispositivo omitida cuando el token esta vacio`() = runTest {
        val adapter = BackendAccountAdapter(http(""))
        adapter.fetchAllUsers()
        adapter.loginUser("ana")
        adapter.authenticateGoogleUser(idToken = "fake-id-token-for-test")
        assertEquals(3, server.requestCount)
        repeat(3) {
            val req = server.takeRequest()
            assertNull("con token vacío no debe añadirse la cabecera: ${req.path}", req.getHeader(DEVICE_TOKEN_HEADER))
        }
    }

    private companion object {
        const val AUTH_RESPONSE =
            """{"status":"ok","action":"login","user_id":"usr_backend_42","message":"ok"}"""
    }
}