package com.rocketgod.mayhem.platform

import android.content.SharedPreferences
import com.rocketgod.mayhem.core.platform.KeyValueStore

/** SharedPreferences backed store for the shared core's platform seam. */
class AndroidKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) = prefs.edit().putString(key, value).apply()

    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)

    override fun putBoolean(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)

    override fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()

    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)

    override fun putInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun remove(key: String) = prefs.edit().remove(key).apply()

    override fun edit(block: (KeyValueStore.Editor) -> Unit) {
        val editor = prefs.edit()
        block(object : KeyValueStore.Editor {
            override fun putString(key: String, value: String?) {
                editor.putString(key, value)
            }

            override fun putBoolean(key: String, value: Boolean) {
                editor.putBoolean(key, value)
            }

            override fun putLong(key: String, value: Long) {
                editor.putLong(key, value)
            }

            override fun putInt(key: String, value: Int) {
                editor.putInt(key, value)
            }

            override fun remove(key: String) {
                editor.remove(key)
            }
        })
        editor.apply()
    }
}
