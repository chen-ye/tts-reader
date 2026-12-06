package io.github.chenye.ttsreader.storage

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderPreferencesTest {

    @Test
    fun defaultsAndSnappingCapTargetChunkCharsAt150() {
        assertEquals(150, ReaderSettings.DEFAULT_TARGET_CHUNK_CHARS)
        assertEquals(90, ReaderSettings.MIN_TARGET_CHUNK_CHARS)
        assertEquals(150, ReaderSettings.MAX_TARGET_CHUNK_CHARS)
        assertEquals(15, ReaderSettings.TARGET_CHUNK_CHARS_STEP)

        assertEquals(90, ReaderSettings.snapTargetChunkChars(50))
        assertEquals(105, ReaderSettings.snapTargetChunkChars(105))
        assertEquals(120, ReaderSettings.snapTargetChunkChars(118))
        assertEquals(150, ReaderSettings.snapTargetChunkChars(360))
        assertEquals(150, ReaderSettings.snapTargetChunkChars(600))
    }

    @Test
    fun clampsLegacyPersistedTargetChunkCharsDownTo150() {
        val fakePrefs = InMemorySharedPreferences().apply {
            edit().putInt("target_chunk_chars", 480).apply()
        }
        val prefs = ReaderPreferences(fakePrefs)
        assertEquals(150, prefs.settings.value.targetChunkChars)

        prefs.setTargetChunkChars(120)
        assertEquals(120, prefs.settings.value.targetChunkChars)
        assertEquals(120, fakePrefs.getInt("target_chunk_chars", -1))

        prefs.setTargetChunkChars(600)
        assertEquals(150, prefs.settings.value.targetChunkChars)
        assertEquals(150, fakePrefs.getInt("target_chunk_chars", -1))
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        private val listeners = linkedSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                val changed = mutableListOf<String>()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                    changed += k
                }
                for (l in listeners.toList()) {
                    for (k in changed) {
                        l.onSharedPreferenceChanged(this@InMemorySharedPreferences, k)
                    }
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners += listener
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners -= listener
        }
    }
}