package com.fifo.voicepipeline.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/**
 * Guarda de no-fallback de `checkHealth` (issue #16, ronda 2).
 *
 * Prueba en la frontera de red que, con un override de `BACKEND_URL`
 * configurado, un health check fallido NO conmuta la `baseUrl` a
 * `10.0.2.2`/`127.0.0.1` ni sondea ningún host alternativo: falla cerrada.
 *
 * Patrón MockWebServer-en-loopback: el servidor se arranca en `127.0.0.1` y
 * responde 500 a `/health` (falla). La `baseUrl` del transporte apunta a ese
 * servidor loopback (que contiene `127.0.0.1`, la rama que dispara la
 * conmutación). El override se inyecta en [BackendSyncAdapter] y el
 * [BackendHttp.healthProbeSink] registra cada URL que `isHealthy` intenta, para
 * observar directamente que con override solo se sondea el host configurado.
 *
 * Caso negativo (sin override): la conmutación USB/emulador SÍ se intenta, así
 * que el sink registra un segundo sondeo a `10.0.2.2`. Esto prueba que la guarda
 * discrimina por override y que muerde: sin ella, el test de override ve un
 * segundo sondeo y falla.
 *
 * `10.0.2.2` es el alias del emulador Android; en el JVM de pruebas no está
 * enrutado, así que ese sondeo falla (no hay swap). No es un destino real.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendSyncAdapterFallbackTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var emulatorUrl: String
    private val probes = mutableListOf<String>()

    @Before
    fun setUp() {
        probes.clear()
        server = MockWebServer()
        // /health siempre falla: fuerza la rama de conmutación.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(500)
        }
        // Bind explícito a 127.0.0.1 para que baseUrl contenga "127.0.0.1".
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        baseUrl = "http://127.0.0.1:${server.port}"
        emulatorUrl = "http://10.0.2.2:${server.port}"
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun http(): BackendHttp =
        BackendHttp(deviceToken = "", healthProbeSink = { probes.add(it) }).apply {
            baseUrl = this@BackendSyncAdapterFallbackTest.baseUrl
        }

    @Test
    fun `override configured - failed health does not swap baseUrl nor probe alternate host`() = runTest {
        val transport = http()
        // Override explícito (no vacío): la guarda debe fallar cerrada.
        val adapter = BackendSyncAdapter(transport, configuredBackendUrl = baseUrl)

        val healthy = adapter.checkHealth()

        assertFalse("con override un health fallido no debe reportar salud", healthy)
        assertEquals("la baseUrl no debe conmutar a 10.0.2.2", baseUrl, transport.baseUrl)
        // Solo se sondea el host configurado: ningún intento alternativo.
        assertEquals(listOf(baseUrl), probes)
        assertEquals("el servidor loopback recibe un único /health", 1, server.requestCount)
    }

    @Test
    fun `no override - failed health still attempts emulator fallback`() = runTest {
        val transport = http()
        // Sin override: la conmutación USB/emulador sigue activa.
        val adapter = BackendSyncAdapter(transport, configuredBackendUrl = "")

        val healthy = adapter.checkHealth()

        // 10.0.2.2 no está enrutado en el JVM: el sondeo alternativo falla y no
        // hay swap, pero la guarda NO lo impide (a diferencia del caso con override).
        assertFalse(healthy)
        assertEquals(baseUrl, transport.baseUrl)
        assertEquals(
            "sin override se intenta el host emulador alternativo",
            listOf(baseUrl, emulatorUrl),
            probes
        )
    }
}
