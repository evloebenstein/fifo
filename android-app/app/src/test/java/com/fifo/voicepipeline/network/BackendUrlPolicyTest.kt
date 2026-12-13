package com.fifo.voicepipeline.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tabla de verdad de la URL del backend (issue #16, r7: regla canónica completa).
 *
 * Prueba la costura pura [BackendUrlPolicy] sin Android ni BuildConfig. La regla
 * canónica cierra de raíz toda la familia de fugas de credenciales al log:
 *  1. sin override efectivo (null, vacío, solo espacios o solo slashes) -> defecto
 *     `http://127.0.0.1:8090` y conmutación USB/emulador activa;
 *  2. (A) cualquier espacio, control ISO (C0/C1/DEL) o formato invisible (Cf)
 *     crudo en CUALQUIER posición -> defecto (fail closed, r5);
 *  3. (B) se exige el prefijo canónico `http://` o `https://` (esquema sin
 *     distinguir mayúsculas, `^https?://`); cualquier otra forma -> defecto. Esto
 *     rechaza los separadores no canónicos (`https:/`, `https:/\`), cualquier
 *     carácter imprimible entre ':' y los separadores (`https:%//`, `https:[//`,
 *     `https:]//`, …), los esquemas no reconocidos (`my_scheme://`, `1http://`),
 *     la forma sin esquema (`//…`) y la basura de solo esquema (`https:`);
 *  4. (C) tras `://` se salta cualquier corrida de '/' y '\' (OkHttp/WHATWG los
 *     equiparan en los esquemas especiales) y la autoridad es el substring hasta
 *     el primer '/', '\', '?' o '#'. Si está VACÍA o lleva `@` (userinfo) ->
 *     defecto; un `@` en la ruta, la query o el fragmento NO es userinfo y se
 *     honra;
 *  5. en otro caso se devuelve el override recortando espacios externos y slashes
 *     finales, y la conmutación se apaga.
 *
 * Cada control (A, B, C) tiene al menos un test que se pone ROJO si se revierte
 * ese control por separado:
 *  - A: `raw control or space anywhere in an otherwise valid url is rejected`
 *    (URL canónica válida, sin '@': solo la guarda A la atrapa);
 *  - B: `printable char between scheme colon and separators …` y
 *    `scheme-only garbage override …` (la ventana de autoridad de r5 los dejaba
 *    pasar con credenciales; la puerta canónica los cierra);
 *  - C: `userinfo credentials in canonical authority …` (prefijo canónico y sin
 *    control: solo la comprobación de '@' en la autoridad los atrapa);
 *  - C-corrida (r7): `userinfo behind a separator run after the canonical prefix
 *    …` (r6 honraba verbatim `https:///u:p@host` mientras OkHttp parseaba el
 *    userinfo -> credenciales al log). El salto de corrida y el rechazo de
 *    autoridad vacía se solapan en esa clase, así que la mordida aislada del
 *    salto es `separator run without credentials …` (sin él, `https:///host`
 *    cae al defecto en lugar de honrarse);
 *  - C-vacía (r7): `empty authority after the canonical prefix …` (`://?`, `://#`
 *    y `://` no dejan autoridad: OkHttp lanza "Invalid URL host" y el catch de
 *    BackendHttp registra la URL cruda con credenciales).
 *
 * Credenciales ficticias (test-user:test-pass) y hosts reservados
 * (backend.example.com, TEST-NET-1 192.0.2.x, un túnel de ejemplo); no son
 * destinos reales ni secretos.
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

    @Test
    fun `slash-only override is treated as blank`() {
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve("///"))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled("///"))
    }

    // ── Override legítimo: verbatim + fallback apagado (no-regresión) ──────────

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

    @Test
    fun `emulator and localhost overrides are honored verbatim`() {
        for (override in listOf("http://10.0.2.2:8090", "http://localhost:8090")) {
            assertEquals(override, BackendUrlPolicy.resolve(override))
            assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
        }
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

    // ── Control C: '@' en la autoridad canónica = userinfo -> defecto ──────────

    @Test
    fun `userinfo credentials in canonical authority are rejected and fall back to default`() {
        // Credenciales ficticias de prueba, no secretos reales. Prefijo canónico
        // y sin control: solo la comprobación de '@' en la autoridad (C) atrapa.
        for (withCreds in listOf(
            "https://test-user:test-pass@backend.example.com",
            "https://test-user@backend.example.com",
            "http://test-user:test-pass@192.0.2.10:8090/api"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    @Test
    fun `at sign in path query or fragment is not userinfo and is honored`() {
        // El '@' tras el primer '/', '?' o '#' no está en la autoridad: se honra
        // tal cual (solo se recorta el slash final). No-regresión.
        for (override in listOf(
            "https://backend.example.com/p@th",
            "https://backend.example.com/?x=@y",
            "https://backend.example.com/#@z",
            "https://backend.example.com/users/a@b"
        )) {
            assertEquals(override, BackendUrlPolicy.resolve(override))
            assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
        }
    }

    // ── Control C (r7): corrida de separadores tras "://" ──────────────────────

    @Test
    fun `userinfo behind a separator run after the canonical prefix is rejected and falls back to default`() {
        // OkHttp/WHATWG tratan '\' como '/' en los esquemas especiales y saltan la
        // corrida de separadores tras "://", así que la autoridad real es
        // "test-user:test-pass@backend.example.com" y OkHttp parsea el userinfo:
        // en r6 la URL se honraba VERBATIM y BackendHttp registraba las
        // credenciales. En r7 la autoridad se calcula DESPUÉS de saltar la
        // corrida. Esta clase falla cerrada por dos controles solapados (el '@'
        // en la autoridad y, sin el salto, la autoridad vacía), así que la
        // mordida AISLADA del salto de corrida es el test de no-regresión de
        // abajo (`https:///host` se honra). Credenciales ficticias, host reservado.
        for (withCreds in listOf(
            "https:///test-user:test-pass@backend.example.com",
            "http:///test-user:test-pass@backend.example.com",
            "https://\\test-user:test-pass@backend.example.com",
            "https://\\/test-user:test-pass@backend.example.com",
            "https:///\\test-user:test-pass@backend.example.com",
            "https://\\\\test-user:test-pass@backend.example.com"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
        }
    }

    // ── Control C (r7): autoridad vacía tras "://" ─────────────────────────────

    @Test
    fun `empty authority after the canonical prefix is rejected and falls back to default`() {
        // MORDIDA DEL RECHAZO DE AUTORIDAD VACÍA (r7): sin autoridad OkHttp lanza
        // "Invalid URL host" y el catch de BackendHttp registra la URL cruda con
        // credenciales. Con el prefijo canónico y sin control crudo, solo el
        // rechazo de autoridad vacía las atrapa. Credenciales ficticias.
        for (bad in listOf(
            "https://?test-user:test-pass@backend.example.com",
            "https://#test-user:test-pass@backend.example.com",
            "https://",
            "http://?test-user:test-pass@backend.example.com",
            "http://#test-user:test-pass@backend.example.com",
            "http://"
        )) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(bad))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(bad))
        }
    }

    @Test
    fun `separator run without credentials and legitimate canonical forms are unchanged`() {
        // No-regresión del salto de corrida: no reescribe la URL. Sin '@' en la
        // autoridad se honra verbatim (solo se recorta el slash final); una
        // corrida extra sin credenciales (`https:///host`) es aceptable.
        val extraSlashes = "https:///backend.example.com"
        assertEquals(extraSlashes, BackendUrlPolicy.resolve(extraSlashes))
        assertFalse(BackendUrlPolicy.autoFallbackEnabled(extraSlashes))
        for (override in listOf(
            "https://backend.example.com:8090/path",
            "http://127.0.0.1:8090",
            "https://backend.example.com",
            "HTTP://backend.example.com",
            "https://backend.example.com/a%20b",
            "https://backend.example.com/",
            "https://backend.example.com/p@th",
            "https://backend.example.com/?x=@y",
            "https://backend.example.com/#@z"
        )) {
            assertEquals(override.trimEnd('/'), BackendUrlPolicy.resolve(override))
            assertFalse(BackendUrlPolicy.autoFallbackEnabled(override))
        }
    }

    // ── Control B: puerta de prefijo canónico ^https?:// ──────────────────────

    @Test
    fun `single slash userinfo with password is rejected and falls back to default`() {
        // OkHttp acepta "https:/" como separador y parsea las credenciales, pero
        // no es el prefijo canónico "https://": la puerta B lo cierra.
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
        // "https\" no es el prefijo canónico: la puerta B lo cierra.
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
        // Sin esquema canónico no hay autoridad: la puerta B lo cierra.
        val withCreds = "//test-user:test-pass@backend.example.com"
        assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(withCreds))
        assertTrue(BackendUrlPolicy.autoFallbackEnabled(withCreds))
    }

    @Test
    fun `printable char between scheme colon and separators is rejected and falls back to default`() {
        // Clase imprimible de r5 (%, [, ] y otros): un carácter imprimible entre
        // ':' y los separadores truncaba la ventana de autoridad de r5 antes del
        // '@', así que OkHttp rechazaba el host (WIRE=0) pero BackendHttp registraba
        // la URL cruda con credenciales (LOG>0). La puerta canónica B exige "://"
        // inmediatamente tras el esquema, así que TODOS estos caracteres fallan
        // cerrados. Credenciales ficticias, host reservado.
        val printables = listOf(
            "%", "[", "]", "!", "$", "&", "'", "(", ")", "*", "+", ",", ";",
            "=", "~", "<", ">", "\"", "{", "}", "|", "^", "`", ":", ".", "-",
            "_", "?", "#"
        )
        for (c in printables) {
            val double = "https:$c//test-user:test-pass@backend.example.com"
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(double))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(double))
            val single = "https:$c/test-user:test-pass@backend.example.com"
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(single))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(single))
        }
    }

    @Test
    fun `scheme-only garbage override is rejected and falls back to default`() {
        // Basura de solo esquema (sin "://"): no es prefijo canónico -> defecto.
        // r5 la devolvía recortada ("https:"), no como defecto.
        for (garbage in listOf("https:", "http:", "https:/", "http:/")) {
            assertEquals("http://127.0.0.1:8090", BackendUrlPolicy.resolve(garbage))
            assertTrue(BackendUrlPolicy.autoFallbackEnabled(garbage))
        }
    }

    // ── Control A: espacio/control/Cf crudo en cualquier posición (r5) ─────────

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
        // no es un esquema canónico; la guarda A (control crudo) la cierra.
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
        // MORDIDA DEL CONTROL A: URL canónica válida y sin '@' en la autoridad.
        // Ni la puerta B ni la comprobación C la atrapan: solo la guarda de
        // espacio/control/Cf crudo (A) la rechaza. Una URL legítima los llevaría
        // percent-encoded. Sin credenciales: prueba que la guarda no depende del
        // '@' ni de la autoridad ni de la posición.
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
