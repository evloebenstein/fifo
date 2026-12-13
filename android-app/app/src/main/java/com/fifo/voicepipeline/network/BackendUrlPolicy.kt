package com.fifo.voicepipeline.network

/**
 * Decisión pura de la URL del backend (issue #16).
 *
 * Costura JVM sin Android ni BuildConfig: recibe el valor configurado y decide.
 * El valor llega desde `build.gradle.kts` con esta precedencia (primero gana):
 *  1. `BACKEND_URL` en `local.properties`;
 *  2. `-PbackendUrl` (alias `-PBACKEND_URL`) en la línea de comandos de Gradle;
 *  3. variable de entorno `BACKEND_URL`;
 *  4. vacío -> defecto localhost.
 *
 * Regla de forma canónica (r6). En lugar de escanear una ventana de autoridad
 * frágil (que cualquier carácter entre ':' y los separadores truncaba antes del
 * '@', dejando credenciales en el log), [resolve] exige una forma canónica y
 * falla cerrada ante cualquier desvío:
 *  1. `trimmed = configured?.trim()`; null o vacío -> [DEFAULT_BASE_URL].
 *  2. (A) Cualquier espacio, control ISO (C0/C1/DEL) o formato invisible Unicode
 *     (Cf) crudo en CUALQUIER posición -> [DEFAULT_BASE_URL] (fail closed, r5).
 *     Una URL legítima los llevaría percent-encoded.
 *  3. (B) Se exige el prefijo canónico `http://` o `https://` con el esquema sin
 *     distinguir mayúsculas (`^https?://`). Si no coincide -> [DEFAULT_BASE_URL].
 *     Esto rechaza de raíz los separadores no canónicos (`https:/`, `https:/\`),
 *     cualquier carácter imprimible entre ':' y los separadores (`https:%//`,
 *     `https:[//`, `https:]//`, …), los esquemas no reconocidos (`my_scheme://`,
 *     `1http://`), la forma sin esquema (`//u:p@host`) y la basura de solo esquema
 *     (`https:`). Toda forma con credenciales que no sea canónica cae al defecto.
 *  4. (C) `authority` = el substring tras `://` hasta el primer '/', '\', '?' o
 *     '#'. Si contiene '@' (userinfo `user:pass@host`) -> [DEFAULT_BASE_URL]. Un
 *     '@' en la ruta, la query o el fragmento no es userinfo y no se rechaza.
 *  5. En otro caso se devuelve `trimmed.trimEnd('/')` (normalización de slash
 *     final para que `url(path)` no duplique un `/`).
 *
 * [autoFallbackEnabled]: la conmutación USB/emulador (127.0.0.1 <-> 10.0.2.2)
 * solo aplica cuando NO hay override efectivo (null, vacío, solo espacios/slashes,
 * o cualquier forma rechazada arriba). Con override canónico el host es fijo y no
 * se conmuta ni se reintenta otro destino.
 *
 * No valida ni reescribe el host. La política de cleartext de Android
 * (`res/xml/network_security_config.xml`) solo permite http en loopback/emulador
 * (127.0.0.1, 10.0.2.2, localhost); un override http remoto queda BLOQUEADO por
 * la plataforma, así que los túneles/VM/servidor deben usar https. La política no
 * valida el host: un override canónico con un host inválido aún podría registrarse
 * en el catch de `BackendHttp`, pero NUNCA con credenciales, porque toda forma con
 * userinfo (canónica o no) cae al defecto (fail closed). Nunca incrustes
 * credenciales en la URL configurada.
 */
internal object BackendUrlPolicy {

    /** Valor por defecto histórico: backend local vía USB (adb reverse) o Docker. */
    const val DEFAULT_BASE_URL: String = "http://127.0.0.1:8090"

    /**
     * Prefijo canónico (B): solo `http://` o `https://`, esquema sin distinguir
     * mayúsculas. Anclado al inicio; cualquier otra forma falla cerrada.
     */
    private val CANONICAL_PREFIX = Regex("^https?://", RegexOption.IGNORE_CASE)

    fun resolve(configured: String?): String = sanitize(configured) ?: DEFAULT_BASE_URL

    fun autoFallbackEnabled(configured: String?): Boolean = sanitize(configured) == null

    /**
     * Override canónico efectivo, o null si no hay uno utilizable (vacío, solo
     * slashes, con espacio/control/Cf crudo, sin prefijo canónico, o con userinfo
     * '@' en la autoridad). Recorta espacios y slashes finales; rechaza
     * credenciales. Controles A (guarda cruda), B (puerta canónica) y C (autoridad).
     */
    private fun sanitize(configured: String?): String? {
        val trimmed = configured?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        // (A) Fail closed ante cualquier espacio, control ISO (C0/C1/DEL) o
        // formato invisible (Cf) crudo en CUALQUIER posición: una URL legítima
        // los llevaría percent-encoded. Independiente de la posición y del '@'.
        if (trimmed.any {
                it.isWhitespace() || Character.isISOControl(it) ||
                    Character.getType(it) == Character.FORMAT.toInt()
            }
        ) return null
        // (B) Puerta canónica: exige "http://" o "https://" (esquema case-
        // insensitive). Rechaza separadores no canónicos, cualquier imprimible
        // entre ':' y los separadores, esquemas no reconocidos, forma sin esquema
        // y basura de solo esquema. Cierra de raíz toda la familia de fugas.
        val prefix = CANONICAL_PREFIX.find(trimmed) ?: return null
        // (C) Autoridad = tras "://" hasta el primer '/', '\', '?' o '#'. Un '@'
        // ahí es userinfo (credenciales) -> defecto. En la ruta/query/fragmento
        // no es userinfo y se honra.
        val authorityStart = prefix.value.length
        var end = authorityStart
        while (end < trimmed.length && trimmed[end] != '/' && trimmed[end] != '\\' &&
            trimmed[end] != '?' && trimmed[end] != '#'
        ) end++
        if (trimmed.substring(authorityStart, end).contains('@')) return null
        return trimmed.trimEnd('/')
    }
}
