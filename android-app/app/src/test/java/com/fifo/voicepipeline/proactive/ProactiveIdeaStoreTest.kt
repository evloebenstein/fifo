package com.fifo.voicepipeline.proactive

import android.content.SharedPreferences
import com.fifo.voicepipeline.data.model.ProactiveIdea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contrato del almacén sobre `fifo_prefs` (issue #23). El doble de
 * [SharedPreferences] es fiel donde importa: `commit()` responde `true` para
 * que [PrefsProactiveIdeaStore.claimForSpeech] tenga su transacción.
 */
class ProactiveIdeaStoreTest {

    private val now = 1_765_600_000_000L
    private val day = "2025-12-13"

    private fun store() = PrefsProactiveIdeaStore(FakeSharedPreferences())

    @Test
    fun `el consentimiento sobrevive a una instancia nueva del almacén`() {
        val prefs = FakeSharedPreferences()
        PrefsProactiveIdeaStore(prefs).setConsent(true)

        assertTrue(PrefsProactiveIdeaStore(prefs).hasConsent())
        assertFalse(FakeSharedPreferences().let { PrefsProactiveIdeaStore(it) }.hasConsent())
    }

    @Test
    fun `la idea pendiente viaja ida y vuelta por el JSON persistente`() {
        val store = store()
        val saved = ProactiveIdea(
            id = "idea_$now",
            candidates = listOf(
                candidate("toma tu pastilla", kind = "reminder", ref = "r1"),
                candidate("lleva paraguas")
            ),
            generatedAtMillis = now
        )

        store.savePendingIdea(saved)
        val loaded = store.pendingIdea()

        assertNotNull(loaded)
        assertEquals(saved, loaded)
    }

    @Test
    fun `un JSON corrupto se lee como sin idea, nunca como media frase`() {
        val prefs = FakeSharedPreferences()
        prefs.storeString(PrefsProactiveIdeaStore.KEY_PENDING, "{no es json")

        assertNull(PrefsProactiveIdeaStore(prefs).pendingIdea())
    }

    @Test
    fun `el contador de intentos es por día y no se filtra entre días`() {
        val store = store()
        store.recordAttempt("2025-12-13")
        store.recordAttempt("2025-12-13")

        assertEquals(2, store.attemptCount("2025-12-13"))
        assertEquals(0, store.attemptCount("2025-12-14"))

        store.recordAttempt("2025-12-14")
        assertEquals(1, store.attemptCount("2025-12-14"))
        assertEquals(0, store.attemptCount("2025-12-13")) // el día nuevo resetea la cuenta
    }

    @Test
    fun `el reclamo consume la idea y marca el día en un solo paso`() {
        val store = store()
        val saved = idea(now, candidate("buen dia"), id = "idea_x")
        store.savePendingIdea(saved)

        val claimed = store.claimForSpeech("idea_x", day)

        assertEquals(saved, claimed)
        assertNull(store.pendingIdea())
        assertEquals(day, store.lastSpokenDay())
    }

    @Test
    fun `el segundo reclamo del mismo día devuelve null sin tocar la pendiente`() {
        val store = store()
        store.savePendingIdea(
            idea(now, candidate("a"), id = "idea_x")
        )
        assertNotNull(store.claimForSpeech("idea_x", day))

        store.savePendingIdea(
            idea(now, candidate("b"), id = "idea_y")
        )
        assertNull(store.claimForSpeech("idea_y", day)) // día hablado: ni otra idea lo abre
        assertEquals("b", store.pendingIdea()?.candidates?.single()?.text) // intacta
    }

    @Test
    fun `reclamar con un id distinto al de la pendiente no consume nada`() {
        val store = store()
        val saved = idea(now, candidate("a"), id = "idea_real")
        store.savePendingIdea(saved)

        assertNull(store.claimForSpeech("idea_vieja", day))
        assertEquals(saved, store.pendingIdea())
        assertNull(store.lastSpokenDay())
    }

    @Test
    fun `la marca de pasada y el día hablado persisten entre instancias`() {
        val prefs = FakeSharedPreferences()
        PrefsProactiveIdeaStore(prefs).apply {
            setLastPassDay(day)
        }

        val reopened = PrefsProactiveIdeaStore(prefs)
        assertEquals(day, reopened.lastPassDay())
        assertNull(reopened.lastSpokenDay())
    }

    // ── Doble mínimo de SharedPreferences: lo justo para este contrato ────

    private class FakeSharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()

        fun storeString(key: String, value: String) {
            values[key] = value
        }

        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String, defValue: String?): String? =
            values[key] as String? ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            values[key] as MutableSet<String>? ?: defValues

        override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean =
            values[key] as Boolean? ?: defValue

        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = FakeEditor(values)
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }

    private class FakeEditor(
        private val values: MutableMap<String, Any?>
    ) : SharedPreferences.Editor {
        private val staged = mutableMapOf<String, Any?>()
        private val removed = mutableSetOf<String>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            staged[key] = value
            return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
            staged[key] = values
            return this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor {
            staged[key] = value
            return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            staged[key] = value
            return this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
            staged[key] = value
            return this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            staged[key] = value
            return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            removed += key
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            staged.clear()
            removed += values.keys
            return this
        }

        override fun commit(): Boolean {
            removed.forEach { values.remove(it) }
            values += staged
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
