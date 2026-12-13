package com.fifo.voicepipeline.network

/**
 * Decisión pura de la URL del backend (issue #16).
 *
 * Costura JVM sin Android ni BuildConfig: recibe el valor configurado
 * (`BACKEND_URL` de local.properties / `-PbackendUrl`) y decide:
 *  - [resolve]: sin override (null, vacío o solo espacios) conserva el
 *    localhost por defecto; con override lo devuelve tal cual (esquema + host
 *    + puerto, https incluido), recortando solo espacios externos;
 *  - [autoFallbackEnabled]: la conmutación USB/emulador (127.0.0.1 <->
 *    10.0.2.2) solo aplica cuando NO hay override. Con override el host es
 *    fijo y no se conmuta ni se reintenta otro destino.
 *
 * No valida ni reescribe el esquema: un override http remoto sigue sujeto a
 * la política de cleartext de Android (los túneles/VM deben usar https).
 * La URL no debe incrustar credenciales; quien la configura es responsable
 * de no poner userinfo en ella.
 */
internal object BackendUrlPolicy {

    /** Valor por defecto histórico: backend local vía USB (adb reverse) o Docker. */
    const val DEFAULT_BASE_URL: String = "http://127.0.0.1:8090"

    fun resolve(configured: String?): String {
        val trimmed = configured?.trim().orEmpty()
        return trimmed.ifEmpty { DEFAULT_BASE_URL }
    }

    fun autoFallbackEnabled(configured: String?): Boolean =
        configured?.trim().isNullOrEmpty()
}