package com.tvbridge.app

import android.content.ComponentName
import android.content.SharedPreferences

/** The global backup also has to be readable by scripts/restore-desktop.ps1 after uninstall. */
internal class BootAppSettings(
    packageName: String,
    private val prefs: SharedPreferences,
    private val shell: (String) -> String
) {
    private val owner = ComponentName(packageName, "$packageName.MainActivity")

    private data class Target(val app: String, val mode: String) {
        fun encoded() = "$app|$mode"
        val appliedMode get() = if (mode == NONE) LAUNCHER else mode
        fun matches(other: Target) = mode == other.mode && sameApp(app, other.app)
    }

    private fun read(key: String): String {
        val raw = shell("settings get system $key").trim()
        require(valid.matches(raw)) { "无法读取开机启动项" }
        return if (raw == "null") NONE else raw
    }

    private fun current() = Target(read(APP), read(MODE))

    private fun set(key: String, value: String) {
        shell(if (value == NONE) "settings delete system $key"
              else "settings put system $key ${ShellArgument.quote(value)}")
    }

    private fun global(): Target? {
        val raw = shell("settings get global $BACKUP").trim()
        if (raw == "null") return null
        val pair = raw.split('|')
        require(pair.size == 2)
        return Target(pair[0], pair[1])
    }

    private fun previous(remote: Target?): Target? {
        val local = prefs.getString("boot_app_previous", null)?.let {
            Target(it, prefs.getString("boot_mode_previous", NONE) ?: NONE)
        }
        require(remote == null || local == null || remote.matches(local)) { "开机备份不一致" }
        return (remote ?: local)?.also {
            require(valid.matches(it.app) && valid.matches(it.mode) && !owns(it.app))
        }
    }

    private fun owns(value: String) = ComponentName.unflattenFromString(value) == owner

    /** null means the firmware has no supported boot target. */
    @Synchronized fun applyIfSupported(): Boolean? {
        val app = read(APP)
        if (app == NONE && !shell("pm path com.tcl.ttvs").contains("package:")) return null
        val observed = Target(app, read(MODE))
        val remote = global()
        val saved = previous(remote) ?: observed
        // Never infer an original launcher from a value that already points to us.
        if (owns(saved.app)) return false
        if (!observed.matches(saved) && !(owns(app) && observed.mode in setOf(saved.mode, saved.appliedMode))) return false
        if (remote == null) {
            shell("settings put global $BACKUP ${ShellArgument.quote(saved.encoded())}")
            if (global() != saved) return false
        }
        if (!prefs.edit().putString("boot_app_previous", saved.app)
                .putString("boot_mode_previous", saved.mode).commit()) return false
        if (!current().matches(observed)) return false
        if (!owns(app)) {
            // Claim the app before changing the mode. Interrupted setup is then reversible.
            set(APP, owner.flattenToShortString())
            if (!owns(read(APP))) return false
        }
        if (observed.mode != saved.appliedMode) {
            if (read(MODE) != observed.mode) return false
            set(MODE, saved.appliedMode)
        }
        return current().matches(Target(owner.flattenToString(), saved.appliedMode))
    }

    @Synchronized fun restore(): Boolean {
        val saved = previous(global()) ?: return !owns(read(APP))
        val now = current()
        if (!now.matches(saved)) {
            if (!owns(now.app) || now.mode !in setOf(saved.mode, saved.appliedMode)) return false
            if (now.mode != saved.mode) set(MODE, saved.mode)
            if (read(MODE) != saved.mode || !owns(read(APP))) return false
            set(APP, saved.app)
        }
        if (!current().matches(saved)) return false
        if (global()?.let { !it.matches(saved) } == true) return false
        shell("settings delete global $BACKUP")
        return global() == null && prefs.edit().remove("boot_app_previous").remove("boot_mode_previous").commit()
    }

    companion object {
        const val BACKUP = "onetv_boot_previous"
        private const val APP = "boot_app_componentname"
        private const val MODE = "boot_app_mode"
        private const val LAUNCHER = "boot_launcher"
        private const val NONE = "none"
        private val valid = Regex("^[A-Za-z0-9_./$]+$")
        private fun sameApp(a: String, b: String) = a == b ||
            ComponentName.unflattenFromString(a)?.let { it == ComponentName.unflattenFromString(b) } == true
    }
}
