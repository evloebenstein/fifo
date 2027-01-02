package com.fifo.voicepipeline.network

import android.util.Log
import com.fifo.voicepipeline.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal const val FIFO_BACKEND_TAG = "FifoBackendClient"

/** Cabecera del secreto de dispositivo; viaja en toda petición al backend configurado. */
internal const val DEVICE_TOKEN_HEADER = "X-Fifo-Device-Token"

/**
 * Transporte HTTP compartido por los adaptadores del backend propio.
 *
 * Es dueño del `OkHttpClient`, del `Content-Type` JSON y de la `baseUrl`
 * mutable (USB/emulador). Los adaptadores no crean clientes ni conocen
 * timeouts; solo arman la ruta y el payload de su dominio.
 *
 * El token de dispositivo se inyecta por constructor (por defecto desde
 * `BuildConfig`) para poder probar la cabecera sin estado global. Nunca se
 * registra su valor. [healthProbeSink] (opcional, solo pruebas) recibe cada URL
 * que `isHealthy` intenta, para verificar que con override no se sondea ningún
 * host alternativo; en producción es null y no añade estado ni overhead.
 */
internal class BackendHttp(
    private val deviceToken: String = BuildConfig.FIFO_DEVICE_TOKEN,
    private val healthProbeSink: ((String) -> Unit)? = null
) {

    @Volatile
    var baseUrl: String = BackendUrlPolicy.resolve(BuildConfig.BACKEND_URL)

    // El backend es un host fijo (loopback/LAN) y no debe redirigir: ante una
    // 3xx se falla cerrada en lugar de seguir a otro destino.
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(deviceTokenInterceptor())
        .build()

    /**
     * Añade `X-Fifo-Device-Token` a toda petición al backend configurado cuando
     * el token está configurado; con token vacío no añade cabecera (CI sin
     * local.properties). El valor del token nunca se registra.
     */
    private fun deviceTokenInterceptor(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        val request = if (deviceToken.isNotBlank() && isBackendOrigin(original)) {
            original.newBuilder().header(DEVICE_TOKEN_HEADER, deviceToken).build()
        } else {
            original
        }
        chain.proceed(request)
    }

    /**
     * El secreto solo sale hacia el origen configurado. `isHealthy(targetUrl)`
     * sondea otros hosts con este mismo cliente, y ahí la cabecera no debe
     * aparecer: esquema, host y puerto tienen que coincidir los tres.
     */
    private fun isBackendOrigin(request: Request): Boolean {
        val configured = baseUrl.toHttpUrlOrNull() ?: return false
        return request.url.scheme == configured.scheme &&
            request.url.host == configured.host &&
            request.url.port == configured.port
    }

    val jsonMediaType: MediaType = "application/json; charset=utf-8".toMediaType()

    fun url(path: String): String = "$baseUrl$path"

    fun jsonBody(payload: JSONObject) = payload.toString().toRequestBody(jsonMediaType)

    fun jsonBody(payload: JSONArray) = payload.toString().toRequestBody(jsonMediaType)

    fun isHealthy(targetUrl: String): Boolean {
        healthProbeSink?.invoke(targetUrl)
        return try {
            val req = Request.Builder().url("$targetUrl/health").get().build()
            client.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }

    suspend fun postOrPatchJson(url: String, method: String, payload: JSONObject): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val body = jsonBody(payload)
                val builder = Request.Builder().url(url)
                when (method) {
                    "POST" -> builder.post(body)
                    "PUT" -> builder.put(body)
                    "PATCH" -> builder.patch(body)
                    "DELETE" -> builder.delete()
                }
                client.newCall(builder.build()).execute().use { it.isSuccessful }
            } catch (e: Exception) {
                Log.d(FIFO_BACKEND_TAG, "Error enviando $method a $url: ${e.message}")
                false
            }
        }
}
