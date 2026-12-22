package com.tvbridge.browserui

object RemoteKeyRepeat {
    fun count(value: String): Int = value.removeSuffix("g").toIntOrNull()?.coerceIn(0, 10000) ?: 0
    fun globalCursor(value: String): Boolean = value.endsWith("g") && count(value) > 0
    fun cursorStep(repeat: Int): Float = if (repeat > 6) 28f else 12f
    fun isDirection(command: String): Boolean = command in setOf("up", "down", "left", "right")
    fun allows(command: String, repeat: Int, cursorMoving: Boolean): Boolean =
        repeat <= 0 || (isDirection(command) && cursorMoving)
}
