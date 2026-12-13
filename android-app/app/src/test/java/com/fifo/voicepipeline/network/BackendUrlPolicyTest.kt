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
 *    recortando espacios externos y slashes finales, y la conmutación se apaga;
 *  - un override explícito, aunque coincida con el localhost por defecto,
 *    cuenta como override: no hay fallback;
 *  - un override con credenciales (userinfo `@` en la autoridad) se rechaza y
 *    cae al defecto con fallback activo (fail-safe), también con separadores
 *    no canónicos (`https:/`, `https:/\`) que OkHttp sí parsea; un `@` en la
 *    ruta no;
 *  - sin esquema reconocido (r4) no hay autoridad delimitable: cualquier `@`
 *    se rechaza (fail closed), aunque OkHttp no envíe el esquema, porque la
 *    URL cruda se registraría con credenciales;
 *  - cualquier carácter de control crudo (C0/C1/DEL), espacio o formato
 *    invisible (Cf) en cualquier posición (r5) se rechaza (fail closed): una
 *    URL legítima los llevaría percent-encoded, y su presencia cruda trunca la
 *    ventana de autoridad y deja credenciales en el log de `BackendHttp`.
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

    // ── Normalización de slash final (issue #16 r2) ───────────────────────────

    @Test
    fun `trailing slash on override is normalized so url path cannot double it`() {
        val override = "https://backend.example.com/"
        assertEquals("https://backend.example.com", BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
        // url(path) concatena baseUrl + path; sin slash final no se duplica.
        assertEquals(
            "https://backend.example.com/health",
            BackendUrlPolicy.resolve(override) + "/health"
        )
    }

    @Test
    fun `multiple trailing slashes and surrounding whitespace are normalized`() {
        assertEquals(
            "http://192.0.2.10:8090",
            BackendUrlPolicy.resolve("  http://192.0.2.10:8090///  ")
        )
        assertFalse(BackendUrlPolicy.autoFallbackEnabled("http://192.0.2.10:8090///"))
    }

    @Test
    fun `slash-only override is treated as blank`() {
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve("///"))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled("///"))
    }

    // ── Userinfo: credenciales incrustadas se rechazan (fail-safe) ────────────

    @Test
    fun `userinfo credentials in authority are rejected and fall back to default`() {
        // Credenciales ficticias de prueba, no secretos reales.
        val withCreds = "https://test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))

        val withCredsPort = "http://test-user:test-pass@192.0.2.10:8090/api"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCredsPort))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCredsPort))
    }

    @Test
    fun `at sign in path or query is not userinfo and is honored`() {
        val override = "https://backend.example.com/users/a@b"
        assertEquals(override, BackendUrlPolicy.resolve(override))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
    }

    // ── Userinfo tras separadores no canónicos (issue #16 r3) ─────────────────

    @Test
    fun `single slash userinfo with password is rejected and falls back to default`() {
        // OkHttp acepta "https:/" como separador y parsea las credenciales.
        val withCreds = "https:/test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    @Test
    fun `single slash backslash userinfo is rejected and falls back to default`() {
        // OkHttp trata '\' como '/' en la autoridad: las credenciales cuentan.
        val withCreds = "https:/\\test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    @Test
    fun `single slash userinfo without password is rejected and falls back to default`() {
        val withCreds = "https:/test-user@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    // ── Sin esquema reconocido: fail closed ante cualquier '@' (issue #16 r4) ─

    @Test
    fun `userinfo behind unrecognized scheme is rejected and falls back to default`() {
        // OkHttp no envía estos esquemas, pero la URL cruda llegaría al log con
        // credenciales si pasara sanitize. Credenciales ficticias de prueba.
        for (withCreds in listOf(
            "my_scheme://test-user:test-pass@backend.example.com",
            "1http://test-user:test-pass@backend.example.com"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    @Test
    fun `userinfo behind backslash-mangled scheme is rejected and falls back to default`() {
        // "https\" no es un esquema RFC 3986: el ':' posterior no delimita autoridad.
        val withCreds = "https\\test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    @Test
    fun `userinfo behind question-mark-mangled scheme is rejected and falls back to default`() {
        val withCreds = "https?test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    @Test
    fun `schemeless double-slash userinfo is rejected and falls back to default`() {
        // Caso preexistente: sin esquema, "//" no puede ocultar credenciales.
        val withCreds = "//test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    // ── Control/espacio crudo: fail closed en cualquier posición (issue #16 r5) ─

    @Test
    fun `raw space between scheme colon and separators is rejected and falls back to default`() {
        // El espacio entre ':' y los separadores trunca la ventana de autoridad
        // antes del '@': OkHttp rechaza el host y BackendHttp registra la URL
        // cruda con credenciales. Credenciales ficticias, host reservado.
        for (withCreds in listOf(
            "https: //test-user:test-pass@backend.example.com",
            "http: //test-user:test-pass@backend.example.com",
            "https: /test-user:test-pass@backend.example.com",
            "https:/ /test-user:test-pass@backend.example.com",
            "https: //test-user@backend.example.com"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    @Test
    fun `raw control char between scheme colon and separators is rejected and falls back to default`() {
        // Tab, newline, CR, NUL, C0, DEL y C1 en la misma posición: todos
        // truncaban la ventana y dejaban credenciales en el log (fail closed).
        for (ch in listOf("\t", "\n", "\r", "\u0000", "\u0001", "\u0007", "\u001f", "\u007f", "\u0085", "\u009f")) {
            val withCreds = "https:$ch//test-user:test-pass@backend.example.com"
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
            val single = "https:$ch/test-user:test-pass@backend.example.com"
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(single))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(single))
        }
    }

    @Test
    fun `nul inside scheme before colon is rejected and falls back to default`() {
        // Forma NUL que el revisor de r4 señaló como no asserted: "https\u0000"
        // no es un esquema RFC 3986, así que la regla r4 de cualquier '@' la
        // cubre; se afirma aquí para fijar la conducta.
        for (withCreds in listOf(
            "https\u0000://test-user:test-pass@backend.example.com",
            "http\u0000://test-user:test-pass@backend.example.com",
            "https\u0000:/test-user:test-pass@backend.example.com"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    @Test
    fun `invisible format char between scheme colon and separators is rejected and falls back to default`() {
        // ZWSP, BOM y soft hyphen (Cf) son invisibles y nunca legítimos crudos:
        // truncaban la ventana igual que un control (fail closed).
        for (ch in listOf("\u200b", "\ufeff", "\u00ad", "\u200e", "\u2060")) {
            val withCreds = "https:$ch//test-user:test-pass@backend.example.com"
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    @Test
    fun `raw control or space anywhere in an otherwise valid url is rejected`() {
        // La guarda es independiente de la posición: un control/espacio crudo en
        // la ruta, el puerto o el host también cae al defecto (una URL legítima
        // los llevaría percent-encoded). Sin credenciales: prueba que la guarda
        // no depende del '@' ni de la autoridad.
        for (bad in listOf(
            "https://backend.example.com/a\u0000b",
            "https://backend.example.com/a b",
            "https://backend.example.com/\u200b",
            "https://backend.example.com:8443\u0000",
            "https://backend.example.com/api\tv1",
            "http://10.0.2.2:8090/\u0085"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(bad))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(bad))
        }
    }

    @Test
    fun `legitimate configs without raw control or whitespace resolve unchanged`() {
        // No-regresión: esquemas en mayúsculas, percent-encoded, loopback/
        // emulador/localhost, puertos y rutas se honran tal cual (fallback off).
        for (override in listOf(
            "HTTPS://backend.example.com",
            "https://backend.example.com/a%20b",
            "https://backend.example.com/users/a@b",
            "http://10.0.2.2:8090",
            "http://localhost:8090",
            "https://backend.example.com:8443/api/v1"
        )) {
            assertEquals(override, BackendUrlPolicy.resolve(override))
            assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
        }
        // El slash final se sigue recortando; los espacios externos también.
        assertEquals("https://backend.example.com", BackendUrlPolicy.resolve("https://backend.example.com/"))
        assertEquals("https://backend.example.com", BackendUrlPolicy.resolve("  https://backend.example.com\t"))
    }
}
