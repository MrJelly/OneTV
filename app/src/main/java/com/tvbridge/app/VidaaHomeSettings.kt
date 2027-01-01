package com.tvbridge.app

import android.content.SharedPreferences

/** VIDAA's HOME and startup source are independent. Each backup survives until its own readback succeeds. */
internal class VidaaHomeSettings(
    private val owner: String,
    private val prefs: SharedPreferences,
    private val shell: (String) -> String
) {
    private enum class Slot(val property: String, val backup: String) {
        HOME("persist.vt.use_home_pkg", HOME_BACKUP),
        SOURCE("persist.sys.boot.source_pkg", SOURCE_BACKUP)
    }

    private fun read(slot: Slot) = shell("getprop ${slot.property}").trim().ifEmpty { EMPTY }

    private fun previous(slot: Slot): String? {
        val remote = shell("settings get global ${slot.backup}").trim().takeUnless { it == "null" }
        val local = if (slot == Slot.HOME) prefs.getString(LOCAL_HOME, null) else null
        require(remote == null || local == null || local == remote)
        return (remote ?: local)?.also { require(validOriginal(it)) }
    }

    private fun validOriginal(value: String) = value != owner && (value == EMPTY || PACKAGE.matches(value))

    private fun write(slot: Slot, value: String): Boolean {
        val prop = if (value == EMPTY) "" else value
        shell("setprop ${slot.property} ${ShellArgument.quote(prop)}")
        return read(slot) == value
    }

    private fun apply(slot: Slot, allowEmpty: Boolean): Boolean {
        val current = read(slot)
        if (current == EMPTY && !allowEmpty) return false
        if (slot == Slot.SOURCE && current != EMPTY && current != owner) return false
        val saved = previous(slot)
        if (current == owner) return saved != null
        if (!validOriginal(current) || saved != null && saved != current) return false
        val remote = shell("settings get global ${slot.backup}").trim()
        if (remote == "null") {
            shell("settings put global ${slot.backup} ${ShellArgument.quote(current)}")
            if (shell("settings get global ${slot.backup}").trim() != current) return false
        } else if (remote != current) return false
        if (slot == Slot.HOME && !prefs.edit().putString(LOCAL_HOME, current).commit()) return false
        return read(slot) == current && write(slot, owner)
    }

    fun applyHome(hasLauncher: Boolean, configureSource: Boolean): Boolean {
        if (!apply(Slot.HOME, allowEmpty = hasLauncher)) return false
        if (hasLauncher && configureSource) {
            // An existing user-selected input is independent from the launcher.
            runCatching { apply(Slot.SOURCE, allowEmpty = true) }.onFailure {
                android.util.Log.w("OneDesktop", "VIDAA boot source was not configured", it)
            }
        }
        return true
    }

    private fun restore(slot: Slot): Boolean {
        val original = previous(slot) ?: return true
        val current = read(slot)
        if (current != original && (current != owner || !write(slot, original))) return false
        if (previous(slot) != original || read(slot) != original) return false
        shell("settings delete global ${slot.backup}")
        if (shell("settings get global ${slot.backup}").trim() != "null") return false
        return slot != Slot.HOME || prefs.edit().remove(LOCAL_HOME).commit()
    }

    fun restore(): Boolean {
        val source = runCatching { restore(Slot.SOURCE) }.getOrDefault(false)
        val home = runCatching { restore(Slot.HOME) }.getOrDefault(false)
        return home && source
    }

    companion object {
        const val HOME_BACKUP = "onetv_vt_home_previous"
        const val SOURCE_BACKUP = "onetv_vt_boot_source_previous"
        const val LOCAL_HOME = "desktop_vt_previous"
        private const val EMPTY = "-"
        private val PACKAGE = Regex("""^[A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+$""")
    }
}
