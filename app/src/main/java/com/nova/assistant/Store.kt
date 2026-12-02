package com.nova.assistant

import android.content.Context

/** Simple local storage for notes, lists and settings. */
class Store(context: Context) {
    private val prefs = context.getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)

    fun getList(key: String): MutableList<String> =
        prefs.getString(key, "").orEmpty()
            .split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()

    fun putList(key: String, items: List<String>) {
        prefs.edit().putString(key, items.joinToString("\n")).apply()
    }

    var city: String?
        get() = prefs.getString("city", null)
        set(value) = prefs.edit().putString("city", value).apply()

    var userName: String?
        get() = prefs.getString("user_name", null)
        set(value) = prefs.edit().putString("user_name", value).apply()

    var handsFree: Boolean
        get() = prefs.getBoolean("hands_free", false)
        set(value) = prefs.edit().putBoolean("hands_free", value).apply()

    var speechRate: Float
        get() = prefs.getFloat("speech_rate", 1.0f)
        set(value) = prefs.edit().putFloat("speech_rate", value).apply()

    var wakeWord: String
        get() = prefs.getString("wake_word", "nova") ?: "nova"
        set(value) = prefs.edit().putString("wake_word", value).apply()
}
