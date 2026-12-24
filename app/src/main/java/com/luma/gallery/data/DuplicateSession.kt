package com.luma.gallery.data

import com.luma.gallery.model.formatSize

/** 跨页面共享的重复项结果（进程内） */
object DuplicateSession {
    val groups: MutableList<DuplicateGroup> = mutableListOf()

    fun totalCount(): Int = groups.sumOf { it.items.size }

    fun totalReclaim(): Long = groups.sumOf { it.reclaimable }

    fun reclaimText(): String = formatSize(totalReclaim())

    fun set(newGroups: List<DuplicateGroup>) {
        groups.clear()
        groups.addAll(newGroups)
    }

    fun removeMedia(ids: Collection<Long>) {
        val idSet = ids.toHashSet()
        val updated = ArrayList<DuplicateGroup>(groups.size)
        for (g in groups) {
            val remain = g.items.filterNot { idSet.contains(it.id) }
            if (remain.size >= 2) updated.add(DuplicateGroup(g.key, remain))
        }
        groups.clear()
        groups.addAll(updated)
    }

    fun refreshCover() {
        groups.removeAll { it.items.size < 2 }
    }
}
