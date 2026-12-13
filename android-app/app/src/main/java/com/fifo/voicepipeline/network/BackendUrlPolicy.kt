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
 *    `@` en la autoridad, o cualquier `@` sin esquema reconocido) se considera
 *    inválido y cae al defecto (fail-safe). Un override que contenga cualquier
 *    carácter de control crudo (C0/C1/DEL), espacio o formato invisible (Cf)
 *    en cualquier posición también cae al defecto (fail closed, r5): una URL
 *    legítima los llevaría percent-encoded, y su presencia cruda trunca la
 *    ventana de autoridad y deja credenciales en el log.
 *  - [autoFallbackEnabled]: la conmutación USB/emulador (127.0.0.1 <->
 *    10.0.2.2) solo aplica cuando NO hay override efectivo. Con override el
 *    host es fijo y no se conmuta ni se reintenta otro destino.
 *
 * No valida ni reescribe el esquema. La política de cleartext de Android
 * (`res/xml/network_security_config.xml`) solo permite http en loopback/emulador
 * (127.0.0.1, 10.0.2.2, localhost); un override http remoto queda BLOQUEADO por
 * la plataforma, así que los túneles/VM/servidor deben usar https. La URL no
 * debe incrustar credenciales: userinfo y los caracteres de control/espacio/
 * formato crudos se rechazan aquí (fail closed). La política no valida el host:
 * un override con un host inválido aún podría registrarse en el catch de
 * `BackendHttp`, así que nunca incrustes credenciales en la URL configurada.
 */
internal object BackendUrlPolicy {

    /** Valor por defecto histórico: backend local vía USB (adb reverse) o Docker. */
    const val DEFAULT_BASE_URL: String = "http://127.0.0.1:8090"

    fun resolve(configured: String?): String = sanitize(configured) ?: DEFAULT_BASE_URL

    fun autoFallbackEnabled(configured: String?): Boolean = sanitize(configured) == null

    /**
     * Override efectivo, o null si no hay uno utilizable (vacío, solo slashes,
     * con userinfo o con caracteres de control/espacio/formato crudos). Recorta
     * espacios y slashes finales; rechaza credenciales.
     */
    private fun sanitize(configured: String?): String? {
        val trimmed = configured?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        // Fail closed (r5) ante cualquier carácter de control (C0/C1/DEL),
        // espacio o formato invisible (Cf) crudo en CUALQUIER posición: una URL
        // legítima los llevaría percent-encoded. Cierra de raíz la truncación
        // de la ventana de autoridad: si un carácter así se cuela entre ':' y
        // los separadores (o dentro de la autoridad), OkHttp rechaza el host y
        // `BackendHttp` registra la URL cruda con credenciales. Se evalúa antes
        // de [hasUserinfo] y sin importar la posición, no solo un caso puntual.
        if (trimmed.any {
                it.isWhitespace() || Character.isISOControl(it) ||
                    Character.getType(it) == Character.FORMAT.toInt()
            }
        ) return null
        if (hasUserinfo(trimmed)) return null
        return trimmed.trimEnd('/').ifEmpty { null }
    }

    /**
     * True si la URL puede incrustar credenciales (`user:pass@host`). Con un
     * esquema reconocido, la autoridad empieza tras el `scheme:` y cualquier
     * corrida de `/` o `\` (OkHttp también acepta `https:/` y `https:/\` como
     * separadores) y termina en el primer `/`, `\`, `?` o `#`; un `@` en la
     * ruta, la query o el fragmento no es userinfo y no se rechaza. Sin esquema
     * reconocido no hay autoridad delimitable: fail closed ante cualquier `@`
     * en la cadena, porque la URL cruda se registraría con credenciales aunque
     * OkHttp no envíe ese esquema.
     */
    private fun hasUserinfo(url: String): Boolean {
        var start = 0
        val schemeEnd = url.indexOf(':')
        if (schemeEnd > 0 && isScheme(url, schemeEnd)) {
            start = schemeEnd + 1
            while (start < url.length && (url[start] == '/' || url[start] == '\\')) start++
        } else {
            return url.contains('@')
        }
        var end = start
        while (end < url.length && url[end] != '/' && url[end] != '\\' &&
            url[end] != '?' && url[end] != '#'
        ) end++
        return url.substring(start, end).contains('@')
    }

    /**
     * Esquema RFC 3986 (ASCII): letra inicial y luego letras, dígitos, `+`, `-`
     * o `.`. Sin `@`: lo que se salta como esquema nunca oculta credenciales.
     */
    private fun isScheme(url: String, end: Int): Boolean {
        if (url[0] !in 'a'..'z' && url[0] !in 'A'..'Z') return false
        for (i in 1 until end) {
            val c = url[i]
            if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' &&
                c != '+' && c != '-' && c != '.'
            ) return false
        }
        return true
    }
}
