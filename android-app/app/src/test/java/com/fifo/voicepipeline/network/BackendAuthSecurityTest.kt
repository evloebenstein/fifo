package com.fifo.voicepipeline.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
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
 *  - `X-Fifo-Device-Token` se añade a TODA petición al backend configurado
 *    cuando está configurado, y se omite con token vacío (CI sin
 *    local.properties) y hacia cualquier otro origen: otro host, otro puerto u
 *    otro esquema;
 *  - el cliente no sigue redirecciones: ni la cabecera de dispositivo ni el
 *    `id_token` se reenvían al destino de una 3xx;
 *  - el `user_id` efectivo lo deriva el backend, no el cliente.
 *
 * Usa [MockWebServer] para capturar método, ruta, cabeceras y cuerpo. Los
 * valores de token aquí son ficticios de prueba, no secretos reales.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendAuthSecurityTest {

    private lateinit var server: MockWebServer

    // Destino de redirección (segundo MockWebServer, otro puerto/conexión). Solo
    // se arranca en los tests de redirección; @After lo cierra si fue iniciado.
    private lateinit var redirectTarget: MockWebServer

    // Origen ajeno al backend configurado (mismo host, otro puerto). Solo se
    // arranca en el test de fuga por puerto; @After lo cierra si fue iniciado.
    private lateinit var foreign: MockWebServer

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
        if (::redirectTarget.isInitialized) redirectTarget.shutdown()
        if (::foreign.isInitialized) foreign.shutdown()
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
    fun `cabecera de dispositivo presente en todas las rutas del backend configurado`() = runTest {
        val token = "test-device-token"
        val transport = http(token)
        val adapter = BackendAccountAdapter(transport)
        adapter.fetchAllUsers()                                        // GET /users
        adapter.loginUser("ana")                                       // POST /auth/login
        adapter.authenticateGoogleUser(idToken = "fake-id-token-for-test") // POST /auth/google
        adapter.createUserProfile(fullName = "Ana")                    // POST /users
        adapter.patchDemographics(userId = "u1", fullName = "Ana", birthDate = null, birthYear = null, gender = null, city = null) // PATCH
        transport.isHealthy(transport.baseUrl)                         // GET /health

        assertEquals(6, server.requestCount)

        val users = server.takeRequest()
        assertEquals("GET", users.method)
        assertEquals("/users", users.path)
        assertEquals(token, users.getHeader(DEVICE_TOKEN_HEADER))

        val login = server.takeRequest()
        assertEquals("POST", login.method)
        assertEquals("/auth/login", login.path)
        assertEquals(token, login.getHeader(DEVICE_TOKEN_HEADER))

        val google = server.takeRequest()
        assertEquals("POST", google.method)
        assertEquals("/auth/google", google.path)
        assertEquals("auth/google también exige el secreto", token, google.getHeader(DEVICE_TOKEN_HEADER))

        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/users", create.path)
        assertEquals("POST /users también exige el secreto", token, create.getHeader(DEVICE_TOKEN_HEADER))

        val demographics = server.takeRequest()
        assertEquals("PATCH", demographics.method)
        assertEquals("/users/u1/demographics", demographics.path)
        assertEquals("PATCH demographics también exige el secreto", token, demographics.getHeader(DEVICE_TOKEN_HEADER))

        val health = server.takeRequest()
        assertEquals("GET", health.method)
        assertEquals("/health", health.path)
        assertEquals("/health al backend configurado también exige el secreto", token, health.getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `cabecera de dispositivo no viaja a otro puerto del mismo host`() = runTest {
        foreign = MockWebServer().apply { start() }
        foreign.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        val transport = http("test-device-token")

        assertTrue(transport.isHealthy(foreign.url("/").toString().dropLast(1)))

        assertEquals("el backend configurado no debe recibir nada", 0, server.requestCount)
        assertEquals(1, foreign.requestCount)
        val probe = foreign.takeRequest()
        assertEquals("/health", probe.path)
        assertNull("el secreto no sale hacia otro puerto", probe.getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `cabecera de dispositivo no viaja a un host distinto del configurado`() = runTest {
        val transport = http("test-device-token")
        val reachable = server.url("/").toString().dropLast(1)
        // Host reservado que nunca se resuelve: solo se compara, nunca se marca.
        transport.baseUrl = "http://fifo-backend.invalid:${server.port}"

        assertTrue(transport.isHealthy(reachable))
        assertEquals(1, server.requestCount)
        val sinCabecera = server.takeRequest()
        assertEquals("/health", sinCabecera.path)
        assertNull("el secreto no sale hacia otro host", sinCabecera.getHeader(DEVICE_TOKEN_HEADER))

        // El mismo transporte sí la añade cuando el origen configurado coincide:
        // la regla sigue el baseUrl mutable (conmutación USB/emulador).
        transport.baseUrl = reachable
        assertTrue(transport.isHealthy(reachable))
        assertEquals(2, server.requestCount)
        assertEquals("test-device-token", server.takeRequest().getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `cabecera de dispositivo no viaja si el esquema configurado no coincide`() = runTest {
        val transport = http("test-device-token")
        val reachable = server.url("/").toString().dropLast(1)
        val origin = reachable.toHttpUrl()
        transport.baseUrl = "https://${origin.host}:${origin.port}"

        assertTrue(transport.isHealthy(reachable))

        assertEquals(1, server.requestCount)
        val probe = server.takeRequest()
        assertEquals("/health", probe.path)
        assertNull("el secreto no se degrada a otro esquema", probe.getHeader(DEVICE_TOKEN_HEADER))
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

    // ── Redirecciones: el secreto no sigue a otro destino ─────────────────────

    @Test
    fun `redireccion 302 no reenvia la cabecera de dispositivo al destino`() = runTest {
        redirectTarget = MockWebServer().apply { start() }
        redirectTarget.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", redirectTarget.url("/users").toString())
        }
        val token = "test-device-token"
        val adapter = BackendAccountAdapter(http(token))
        adapter.fetchAllUsers()

        // followRedirects=false: el cliente no sigue la 3xx; el destino no recibe nada.
        assertEquals("el destino de la redirección no debe recibir ninguna petición", 0, redirectTarget.requestCount)
        assertEquals(1, server.requestCount)
        val original = server.takeRequest()
        assertEquals("GET", original.method)
        assertEquals("/users", original.path)
        assertEquals(token, original.getHeader(DEVICE_TOKEN_HEADER))
    }

    @Test
    fun `redireccion 307 no reenvia el id_token al destino`() = runTest {
        redirectTarget = MockWebServer().apply { start() }
        redirectTarget.enqueue(MockResponse().setResponseCode(200).setBody(AUTH_RESPONSE))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(307)
                    .setHeader("Location", redirectTarget.url("/auth/google").toString())
        }
        val adapter = BackendAccountAdapter(http("test-device-token"))
        adapter.authenticateGoogleUser(idToken = "fake-id-token-for-test")

        // Una 307 preserva método y cuerpo; al no seguir la redirección el destino no recibe nada.
        assertEquals("el destino de la redirección no debe recibir ninguna petición", 0, redirectTarget.requestCount)
        assertEquals(1, server.requestCount)
        val original = server.takeRequest()
        assertEquals("POST", original.method)
        assertEquals("/auth/google", original.path)
        assertTrue("el id_token viaja en la petición original", original.body.readUtf8().contains("fake-id-token-for-test"))
    }

    private companion object {
        const val AUTH_RESPONSE =
            """{"status":"ok","action":"login","user_id":"usr_backend_42","message":"ok"}"""
    }
}