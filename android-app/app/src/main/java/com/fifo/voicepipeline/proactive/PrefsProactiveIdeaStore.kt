package com.fifo.voicepipeline.proactive

import android.content.SharedPreferences
import com.fifo.voicepipeline.data.model.ProactiveIdea
import com.google.gson.Gson

/**
 * Almacén sobre `fifo_prefs` (issue #23).
 *
 * Mismo archivo y misma disciplina que `VoiceIdentitySettings`: preferencias
 * privadas, escritura síncrona cuando el orden importa. [claimForSpeech] usa
 * `commit()` dentro de una sola transacción para que "marcar como hablada" y
 * "borrar la pendiente" sean un único hecho: si el proceso muere a mitad de la
 * locución, la idea ya no existe que repetir.
 *
 * Recibe el `SharedPreferences` ya abierto para poder ejercitarse en JVM con un
 * doble en memoria; la puerta de Android vive en [ProactiveIdeationSettings].
 */
internal class PrefsProactiveIdeaStore(
    private val preferences: SharedPreferences,
    private val codec: ProactiveIdeaCodec = ProactiveIdeaCodec
) : ProactiveIdeaStore {

    private val lock = Any()

    override fun hasConsent(): Boolean =
        preferences.getBoolean(KEY_CONSENT, false)

    override fun setConsent(granted: Boolean) {
        preferences.edit().putBoolean(KEY_CONSENT, granted).apply()
    }

    override fun lastPassDay(): String? = preferences.getString(KEY_LAST_PASS_DAY, null)

    override fun setLastPassDay(day: String) {
        preferences.edit().putString(KEY_LAST_PASS_DAY, day).apply()
    }

    override fun attemptCount(day: String): Int =
        if (preferences.getString(KEY_ATTEMPT_DAY, null) == day) {
            preferences.getInt(KEY_ATTEMPT_COUNT, 0)
        } else {
            0
        }

    override fun recordAttempt(day: String) = synchronized(lock) {
        val next = attemptCount(day) + 1
        preferences.edit()
            .putString(KEY_ATTEMPT_DAY, day)
            .putInt(KEY_ATTEMPT_COUNT, next)
            .apply()
    }

    override fun pendingIdea(): ProactiveIdea? =
        codec.decode(preferences.getString(KEY_PENDING, null))

    override fun savePendingIdea(idea: ProactiveIdea) {
        preferences.edit().putString(KEY_PENDING, codec.encode(idea)).apply()
    }

    override fun clearPendingIdea() {
        preferences.edit().remove(KEY_PENDING).apply()
    }

    override fun lastSpokenDay(): String? = preferences.getString(KEY_SPOKEN_DAY, null)

    override fun claimForSpeech(ideaId: String, day: String): ProactiveIdea? = synchronized(lock) {
        if (preferences.getString(KEY_SPOKEN_DAY, null) == day) return null
        val pending = pendingIdea() ?: return null
        if (pending.id != ideaId) return null
        val committed = preferences.edit()
            .putString(KEY_SPOKEN_DAY, day)
            .remove(KEY_PENDING)
            .commit()
        if (committed) pending else null
    }

    internal companion object {
        const val KEY_CONSENT = ProactiveIdeationSettings.CONSENT_KEY
        const val KEY_LAST_PASS_DAY = "proactive_ideation_last_pass_day"
        const val KEY_ATTEMPT_DAY = "proactive_ideation_attempt_day"
        const val KEY_ATTEMPT_COUNT = "proactive_ideation_attempt_count"
        const val KEY_PENDING = "proactive_ideation_pending"
        const val KEY_SPOKEN_DAY = "proactive_ideation_last_spoken_day"
    }
}

/**
 * Serialización de la idea pendiente. Un JSON corrupto se lee como "sin idea":
 * nunca se intenta hablar algo medio parseado (regla de honestidad del #23).
 */
internal object ProactiveIdeaCodec {

    private val gson = Gson()

    fun encode(idea: ProactiveIdea): String = gson.toJson(idea)

    fun decode(raw: String?): ProactiveIdea? {
        if (raw.isNullOrBlank()) return null
        return try {
            gson.fromJson(raw, ProactiveIdea::class.java)
                ?.takeIf { it.id.isNotBlank() && it.generatedAtMillis > 0L && it.candidates.isNotEmpty() }
        } catch (failure: Throwable) {
            null
        }
    }
}
