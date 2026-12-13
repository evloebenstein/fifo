package com.fifo.voicepipeline.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tabla de verdad de la URL del backend (issue #16).
 *
 * Prueba la costura pura [BackendUrlPolicy] sin Android ni BuildConfig:
 *  - sin override (null, vacío o solo espacios) se conserva el localhost por
 *    defecto `http://127.0.0.1:8090` y la conmutación USB/emulador sigue activa;
 *  - con override se usa tal cual (esquema + host + puerto, https incluido),
 *    recortando solo espacios externos, y la conmutación automática se apaga;
 *  - un override explícito, aunque coincida con el localhost por defecto,
 *    cuenta como override: no hay fallback.
 *
 * Los hosts de prueba son placeholders reservados (example.com, TEST-NET-1,
 * un túnel de ejemplo); no son destinos reales.
 */
class BackendUrlPolicyTest {

    // ── Sin override: defecto localhost + fallback activo ─────────────────────

    @Test
    fun `null configured resolves to default localhost and keeps auto fallback`() {
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(null))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(null))
    }

    @Test
    fun `empty configured resolves to default localhost and keeps auto fallback`() {
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(""))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(""))
    }

    @Test
    fun `whitespace-only configured resolves to default localhost and keeps auto fallback`() {
        for (blank in listOf("   ", "\t", "\n", " \t\n ")) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(blank))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(blank))
        }
    }

    // ── Con override: verbatim + fallback apagado ─────────────────────────────

    @Test
    fun `https tunnel override is honored verbatim and disables auto fallback`() {
        val override = "https://abc.trycloudflare.com"
        assertEquals(override, BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
    }

    @Test
    fun `http override with port is honored verbatim and disables auto fallback`() {
        val override = "http://192.0.2.10:8090"
        assertEquals(override, BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
    }

    @Test
    fun `https override with port is honored verbatim and disables auto fallback`() {
        val override = "https://backend.example.com:8443"
        assertEquals(override, BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
    }

    @Test
    fun `override is trimmed of surrounding whitespace but otherwise untouched`() {
        val override = "https://abc.trycloudflare.com"
        assertEquals(override, BackendUrlPolicy.resolve("  $override\t"))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled("  $override\t"))
    }

    @Test
    fun `explicit localhost override still disables auto fallback`() {
        val override = "http://127.0.0.1:8090"
        assertEquals(override, BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
    }
}