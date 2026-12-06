package com.tvbridge.app.cast

import android.content.Context
import android.content.SharedPreferences

object CastPrefs {
    private const val FILE = "cast"
    const val DEFAULT_NAME = "OneTV"
    private const val MAX_NAME_LENGTH = 20

    private fun prefs(context: Context): SharedPreferences? =
        runCatching { context.getSharedPreferences(FILE, Context.MODE_PRIVATE) }.getOrNull()

    fun enabled(context: Context): Boolean =
        prefs(context)?.getBoolean("enabled", true) ?: false

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context)?.edit()?.putBoolean("enabled", value)?.apply()
    }

    fun friendlyName(context: Context): String =
        prefs(context)?.getString("name", DEFAULT_NAME).orEmpty().ifBlank { DEFAULT_NAME }

    fun setFriendlyName(context: Context, name: String) {
        val clean = name.trim().take(MAX_NAME_LENGTH).ifBlank { DEFAULT_NAME }
        prefs(context)?.edit()?.putString("name", clean)?.apply()
    }
}
