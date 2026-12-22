package com.tvbridge.app.cast

enum class CastKind { DLNA, AIRPLAY }

class CastArbiter {

    class Claim internal constructor(
        val kind: CastKind,
        internal val holder: Any,
    )

    private val lock = Any()
    private var owner: Claim? = null

    fun tryClaim(kind: CastKind, holder: Any, verified: Boolean = false): Claim? =
        synchronized(lock) {
            val current = owner
            val allowed = when {
                current == null -> true
                current.holder === holder -> true
                current.kind == CastKind.DLNA && kind == CastKind.DLNA -> true
                current.kind == CastKind.AIRPLAY && kind == CastKind.AIRPLAY && verified -> true
                else -> false
            }
            if (!allowed) {
                null
            } else {
                Claim(kind, holder).also { owner = it }
            }
        }

    fun release(claim: Claim?) {
        if (claim == null) return
        synchronized(lock) {
            if (owner === claim) owner = null
        }
    }

    fun releaseKind(kind: CastKind) {
        synchronized(lock) {
            if (owner?.kind == kind) owner = null
        }
    }

    fun isOwner(claim: Claim?): Boolean = synchronized(lock) {
        claim != null && owner === claim
    }

    fun ownerKind(): CastKind? = synchronized(lock) { owner?.kind }
}

object CastArbitration {
    val arbiter = CastArbiter()
}
