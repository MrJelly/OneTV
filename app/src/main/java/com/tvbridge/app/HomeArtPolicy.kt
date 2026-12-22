package com.tvbridge.app

internal object HomeArtPolicy {
    fun queueIds(order: List<String>, folders: Map<String, List<String>>): List<String> =
        order.flatMap { folders[it]?.take(9) ?: listOf(it) }.distinct()

    fun folderArtReusable(cachedMembersKey: String?, cachedSquareIds: Set<String>, membersKey: String, squareIds: Set<String>): Boolean =
        cachedMembersKey == membersKey && cachedSquareIds.containsAll(squareIds)
}
