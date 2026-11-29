package com.guny90.reader

import android.content.SharedPreferences

/** SharedPreferences in memory, for unit tests. Changes apply at once. */
class MemoryPrefs : SharedPreferences {
    val map = HashMap<String, Any?>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> get(key: String, defValue: T): T = if (map.containsKey(key)) map[key] as T else defValue

    override fun getString(key: String, defValue: String?): String? = get(key, defValue)
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = get(key, defValues)
    override fun getInt(key: String, defValue: Int): Int = get(key, defValue)
    override fun getLong(key: String, defValue: Long): Long = get(key, defValue)
    override fun getFloat(key: String, defValue: Float): Float = get(key, defValue)
    override fun getBoolean(key: String, defValue: Boolean): Boolean = get(key, defValue)
    override fun getAll(): MutableMap<String, *> = map
    override fun contains(key: String) = map.containsKey(key)

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply { map[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = apply { map[key] = values }
        override fun putInt(key: String, value: Int) = apply { map[key] = value }
        override fun putLong(key: String, value: Long) = apply { map[key] = value }
        override fun putFloat(key: String, value: Float) = apply { map[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { map[key] = value }
        override fun remove(key: String) = apply { map.remove(key) }
        override fun clear() = apply { map.clear() }
        override fun apply() {}
        override fun commit() = true
    }

    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}
