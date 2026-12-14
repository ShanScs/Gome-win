package com.muse.gomepc.ui

import com.muse.gomepc.emby.Prefs
import java.util.concurrent.ConcurrentHashMap

/**
 * 媒体库全量页内存缓存：进库先显示缓存秒开，后台增量核对（Screens.LibraryScreen）。
 * 磁盘层在 HomeDiskCache.saveLibraryPage/loadLibraryPage（~/.gome/home_cache/<服务器哈希>/）。
 * 键 = 服务器 key + demo 标记 + libId + 排序（SortBy/SortOrder）：每种排序各自一份，
 * 切服务器/切演示模式不串缓存。列表图走 EmbyImage 磁盘缓存，不重下。
 */
object LibraryPageCache {

    private val memory = ConcurrentHashMap<String, List<UiMediaItem>>()

    /** 当前服务器缓存键（含 demo 标记，演示数据不污染真实缓存） */
    fun serverKey(): String = Prefs.currentServerKey() + "|demo=" + Repo.demoMode

    private fun key(serverKey: String, libId: String, sortBy: String, sortOrder: String): String =
        "$serverKey|$libId|$sortBy|$sortOrder"

    fun get(serverKey: String, libId: String, sortBy: String, sortOrder: String): List<UiMediaItem>? =
        memory[key(serverKey, libId, sortBy, sortOrder)]

    fun put(serverKey: String, libId: String, sortBy: String, sortOrder: String, items: List<UiMediaItem>) {
        // 只留当前服务器的条目：切服务器后旧库列表不残留占内存
        memory.keys.removeIf { !it.startsWith("$serverKey|") }
        memory[key(serverKey, libId, sortBy, sortOrder)] = items
    }
}
