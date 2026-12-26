package com.tvbridge.app

internal object HomeArtPolicy {
    fun window(top:Float, height:Float, pitch:Float, cols:Int, count:Int, previous:IntRange = IntRange.EMPTY): IntRange {
        if (pitch <= 0 || height <= 0 || count == 0) return IntRange.EMPTY
        val first = ((-top / pitch).toInt() - 1).coerceAtLeast(0)
        val end = ((height - top) / pitch).toInt() + 2
        val start = first * cols
        val limit = minOf(count, end * cols)
        return if (previous.first == start && previous.last == limit-1) previous else start until limit
    }

    fun reorder(order:List<String>, folders:Map<String,List<String>>, source:String, target:String, swap:Boolean, hidden:Set<String> = emptySet()):List<String> {
        if (source == target) return order
        val from = folders[source] ?: listOf(source)
        val to = folders[target] ?: listOf(target)
        val a = order.indexOf(from.firstOrNull { it !in hidden } ?: return order)
        val b = order.indexOf(to.firstOrNull { it !in hidden } ?: return order)
        if (a < 0 || b < 0) return order
        val moved = (from + to).toSet()
        return buildList {
            order.forEachIndexed { i, id ->
                when {
                    i == a && swap -> addAll(to)
                    i == b && swap -> addAll(from)
                    i == b && a < b -> { addAll(to); addAll(from) }
                    i == b -> { addAll(from); addAll(to) }
                    id !in moved -> add(id)
                }
            }
        }
    }
}
