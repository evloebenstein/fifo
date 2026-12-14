package com.fifo.voicepipeline.proactive

import android.content.Context

/**
 * Consentimiento del paso diario de ideación (issue #23).
 *
 * Espejo exacto de `VoiceIdentitySettings` en estilo y almacén: misma
 * `fifo_prefs`, una clave propia, opt-in y apagado por defecto. Con el
 * consentimiento retirado no hay pasada que corra ni idea que se locute; el
 * resto del estado derivado lo gobierna [store].
 */
object ProactiveIdeationSettings {

    const val CONSENT_KEY = "proactive_ideation_consent"

    private const val PREFS_NAME = "fifo_prefs"

    @Volatile
    private var sharedStore: ProactiveIdeaStore? = null

    private val lock = Any()

    fun hasConsent(context: Context): Boolean =
        preferences(context).getBoolean(CONSENT_KEY, false)

    fun setConsent(context: Context, granted: Boolean) {
        preferences(context).edit().putBoolean(CONSENT_KEY, granted).apply()
    }

    /**
     * Almacén compartido por UI, worker y pipeline. El consentimiento vive dentro
     * del almacén, así que ningún consumidor vuelve a leer las preferencias por su
     * cuenta.
     */
    fun store(context: Context): ProactiveIdeaStore {
        sharedStore?.let { return it }
        return synchronized(lock) {
            sharedStore ?: PrefsProactiveIdeaStore(preferences(context)).also { sharedStore = it }
        }
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
