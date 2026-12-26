package com.vitalauncher.app.model

import kotlin.math.abs

/**
 * Which slots have to move where so that [target] becomes free: everything between it and the
 * nearest gap moves over by one. Slots count as one line, so an item at the end of a row moves to the
 * start of the next. [vacated] is where the item being placed comes from, if that's on the same page,
 * and is as good as empty. Returns null if there's no gap at all.
 */
internal fun shiftsToMakeRoom(occupied: List<Boolean>, target: Int, vacated: Int?): Map<Int, Int>? {
    val gaps = occupied.indices.filter { it == vacated || !occupied[it] }
    if (target in gaps) return emptyMap()
    val gap = gaps.minWithOrNull(compareBy({ abs(it - target) }, { it != vacated }, { it < target })) ?: return null
    return if (gap > target) {
        (target until gap).associateWith { it + 1 }
    } else {
        (gap + 1..target).associateWith { it - 1 }
    }
}
