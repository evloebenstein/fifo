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
 * Reglas:
 *  - [resolve]: sin override efectivo (null, vacío, solo espacios o solo
 *    slashes) conserva el localhost por defecto; con override lo devuelve
 *    recortando espacios externos y slashes finales (para que `url(path)` no
 *    duplique un `/`). Un override con credenciales incrustadas (userinfo
 *    `@` en la autoridad) se considera inválido y cae al defecto (fail-safe).
 *  - [autoFallbackEnabled]: la conmutación USB/emulador (127.0.0.1 <->
 *    10.0.2.2) solo aplica cuando NO hay override efectivo. Con override el
 *    host es fijo y no se conmuta ni se reintenta otro destino.
 *
 * No valida ni reescribe el esquema. La política de cleartext de Android
 * (`res/xml/network_security_config.xml`) solo permite http en loopback/emulador
 * (127.0.0.1, 10.0.2.2, localhost); un override http remoto queda BLOQUEADO por
 * la plataforma, así que los túneles/VM/servidor deben usar https. La URL no
 * debe incrustar credenciales: userinfo se rechaza aquí y nunca se registra.
 */
internal object BackendUrlPolicy {

    /** Valor por defecto histórico: backend local vía USB (adb reverse) o Docker. */
    const val DEFAULT_BASE_URL: String = "http://127.0.0.1:8090"

    fun resolve(configured: String?): String = sanitize(configured) ?: DEFAULT_BASE_URL

    fun autoFallbackEnabled(configured: String?): Boolean = sanitize(configured) == null

    /**
     * Override efectivo, o null si no hay uno utilizable (vacío, solo slashes o
     * con userinfo). Recorta espacios y slashes finales; rechaza credenciales.
     */
    private fun sanitize(configured: String?): String? {
        val trimmed = configured?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (hasUserinfo(trimmed)) return null
        return trimmed.trimEnd('/').ifEmpty { null }
    }

    /**
     * True si la autoridad (entre `://` y el primer `/`) contiene `@`, es decir
     * credenciales incrustadas (`user:pass@host`). Un `@` en la ruta o la query
     * no es userinfo y no se rechaza.
     */
    private fun hasUserinfo(url: String): Boolean {
        val schemeSep = url.indexOf("://")
        val authorityStart = if (schemeSep >= 0) schemeSep + 3 else 0
        val pathStart = url.indexOf('/', authorityStart)
        val authorityEnd = if (pathStart < 0) url.length else pathStart
        return url.substring(authorityStart, authorityEnd).contains('@')
    }
}
