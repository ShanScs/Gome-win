package com.muse.gomepc.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 主页数据单例缓存：只在第一次启动时后台加载一次，之后切回主页直接用缓存，不再刷新。
 */
object HomeDataCache {
    var libs by mutableStateOf<List<UiLibrary>?>(null)
        private set
    var libItems by mutableStateOf<Map<String, List<UiMediaItem>>>(emptyMap())
        private set
    var resume by mutableStateOf<List<UiMediaItem>?>(null)
        private set
    var latest by mutableStateOf<List<UiMediaItem>?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var loaded by mutableStateOf(false)
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loading = false
    private var serverKey = ""

    private fun currentServerKey(): String {
        val p = com.muse.gomepc.emby.Prefs
        return "${p.protocol}://${p.host}:${p.port}${p.path}|${p.username}"
    }

    /** 校验本次加载的 key 是否仍是当前服务器；切服务器后旧请求的返回一律丢弃 */
    private fun keyStillValid(key: String): Boolean =
        key == serverKey && key == currentServerKey()


    /**
     * 增量比对：只更新有变化的，不重新全量加载。拉回的数据与当前缓存
     * 逐项比对（id 序列 + 关键字段），没变化就不赋值 UI、不写磁盘缓存，
     * 免得无谓重组、轮播重新判定/预加载。图片 URL 不参与比对（URL 含
     * token，换 token 不算内容变化；图本身走磁盘缓存不重下）。
     * 继续观看的进度/剩余徽章参与比对，进度变了算变化。
     */
    private fun sameItem(a: UiMediaItem, b: UiMediaItem): Boolean =
        a.id == b.id && a.name == b.name && a.year == b.year &&
            a.rating == b.rating && a.overview == b.overview &&
            a.libName == b.libName &&
            // 进度经磁盘缓存 Double 往返有微小误差，容差比对；剩余徽章文案兜底
            ((a.progress == null && b.progress == null) ||
                (a.progress != null && b.progress != null &&
                    kotlin.math.abs(a.progress - b.progress) < 0.001f)) &&
            a.badge == b.badge && a.subtitle == b.subtitle &&
            a.episodeCount == b.episodeCount && a.isFavorite == b.isFavorite &&
            a.type == b.type && a.played == b.played &&
            a.genres == b.genres
            // people/seriesId/backdropCount 不落磁盘缓存（读回为空/0），
            // 参与比对会永远判变化，故不比；详情页按需自取

    /** 媒体库全量页缓存增量比对复用（Screens.LibraryScreen） */
    internal fun sameItems(a: List<UiMediaItem>?, b: List<UiMediaItem>): Boolean =
        a != null && a.size == b.size && a.zip(b).all { (x, y) -> sameItem(x, y) }

    private fun sameLibs(a: List<UiLibrary>?, b: List<UiLibrary>): Boolean =
        a != null && a.size == b.size &&
            a.zip(b).all { (x, y) -> x.id == y.id && x.name == y.name }

    /** 第一次调用时后台加载一次；已加载过则直接返回缓存；服务器变了则重载 */
    fun ensureLoaded() {
        val key = currentServerKey()
        // 切服务器/换登录（非首次启动）：走原逻辑全量刷新；首次启动有缓存错峰后台更新
        val serverSwitched = serverKey.isNotEmpty() && key != serverKey
        if (key != serverKey) {
            // 服务器变了，清空重载
            serverKey = key
            loaded = false
            loading = false
            error = null
            libs = null
            resume = null
            latest = null
            libItems = emptyMap()
        }
        if (loaded || loading) return
        // 先试磁盘缓存：有就秒开，后台再刷新（照抄安卓 DataCache 思路）
        val cachedLibs = HomeDiskCache.loadLibraries(key)
        if (cachedLibs != null) {
            libs = cachedLibs
            resume = HomeDiskCache.loadResume(key) ?: emptyList()
            latest = HomeDiskCache.loadLatest(key) ?: emptyList()
            val map = mutableMapOf<String, List<UiMediaItem>>()
            for (lib in cachedLibs) {
                HomeDiskCache.loadLibItems(key, lib.id)?.let { map[lib.id] = it }
            }
            libItems = map
            loaded = true
            // 后台刷新，不阻塞 UI：启动时全部更新但错峰（先最近添加+继续观看，
            // 再媒体库、各库列表逐个）；切服务器/换登录走原全量刷新
            if (serverSwitched) refreshInBackground(key) else refreshStaggered(key, cachedLibs)
            return
        }
        // 无缓存，走网络首载
        loading = true
        scope.launch {
            loadFromNetwork(key)
        }
    }

    /** 后台全量刷新：拉新数据，更新 UI 并覆写磁盘缓存（切服务器/手动重试用） */
    private fun refreshInBackground(key: String) {
        scope.launch {
            loadFromNetwork(key, isRefresh = true)
        }
    }

    /**
     * 启动时错峰后台更新（有磁盘缓存秒开后）：全部更新但不一窝蜂冲，
     * 防启动卡顿。顺序：
     * 1) 最近添加（轮播候选池）+ 继续观看并行拉取；
     * 2) 媒体库列表；
     * 3) 各库列表逐个拉取（单并发），拉完一个更新一个。
     * 每项成功才更新 UI 并覆写磁盘缓存，失败/超时保留旧缓存不清空；
     * 切服务器后旧返回一律丢弃并中止后续阶段。
     */
    private fun refreshStaggered(key: String, cachedLibs: List<UiLibrary>) {
        scope.launch {
            // 第一阶段：最近添加 + 继续观看并行（用户最先看到的两块）
            coroutineScope {
                val latestDef = async {
                    try { withTimeoutOrNull(15000) { Repo.latestItems(100) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                val resumeDef = async {
                    try { withTimeoutOrNull(15000) { Repo.resumeItems() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                latestDef.await()?.let { lat ->
                    if (!keyStillValid(key) || sameItems(latest, lat)) return@let
                    withContext(Dispatchers.Main) { latest = lat }
                    HomeDiskCache.saveLatest(key, lat)
                }
                resumeDef.await()?.let { r ->
                    if (!keyStillValid(key) || sameItems(resume, r)) return@let
                    withContext(Dispatchers.Main) { resume = r }
                    HomeDiskCache.saveResume(key, r)
                }
            }
            if (!keyStillValid(key)) return@launch
            // 第二阶段：媒体库列表；拉不到就用缓存的库列表继续下一阶段
            val freshLibs = try { withTimeoutOrNull(15000) { Repo.libraries() } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            if (!keyStillValid(key)) return@launch
            val libsForItems = if (!freshLibs.isNullOrEmpty()) {
                if (!sameLibs(libs, freshLibs)) {
                    withContext(Dispatchers.Main) { libs = freshLibs }
                    HomeDiskCache.saveLibraries(key, freshLibs)
                }
                freshLibs
            } else cachedLibs
            // 第三阶段：各库列表逐个更新（单并发错峰，不与图片加载抢资源）
            for (lib in libsForItems) {
                if (!keyStillValid(key)) return@launch
                val items = try { withTimeoutOrNull(15000) { Repo.items(lib.id, 12, libName = lib.name) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                if (items.isNullOrEmpty()) continue // 失败/超时：保留该库旧缓存
                if (!keyStillValid(key) || sameItems(libItems[lib.id], items)) continue
                withContext(Dispatchers.Main) {
                    libItems = libItems.toMutableMap().also { it[lib.id] = items }
                }
                HomeDiskCache.saveLibItems(key, lib.id, items)
            }
        }
    }

    /**
     * 单次网络加载。fetch 返回 null = 超时/失败，本次不覆盖旧数据（超时返回的空列表
     * 绝不能清空"继续观看"）；只有成功返回才赋值，且每次赋值前校验 key、切回 Main 线程。
     */
    private suspend fun loadFromNetwork(key: String, isRefresh: Boolean = false) {
        try {
            if (!isRefresh) withContext(Dispatchers.Main) { error = null }
            // 结构化并发：async 挂在本次 coroutineScope 下，随加载取消而取消，不泄漏
            val firstBatch = coroutineScope {
                // 失败/超时返回 null；CancellationException 必须重抛，不能被吞掉
                val libsDef = async {
                    try { withTimeoutOrNull(15000) { Repo.libraries() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                val resumeDef = async {
                    try { withTimeoutOrNull(15000) { Repo.resumeItems() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                val latestDef = async {
                    // 轮播候选池100条兜底：过滤掉只有竖版/没海报的后凑满12张横图
                    try { withTimeoutOrNull(15000) { Repo.latestItems(100) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                Triple(libsDef.await(), resumeDef.await(), latestDef.await())
            }
            if (!keyStillValid(key)) return
            val l = firstBatch.first
            if (!l.isNullOrEmpty()) {
                if (!sameLibs(libs, l)) {
                    withContext(Dispatchers.Main) { libs = l }
                    HomeDiskCache.saveLibraries(key, l)
                }
            } else if (!isRefresh) {
                // 首载且媒体库为空：大概率是网络失败，不要标记 loaded（否则 UI 一直空列表无错误）
                withContext(Dispatchers.Main) {
                    error = "加载失败，请检查网络或服务器"
                    loading = false
                }
                return
            }
            firstBatch.second?.let { r ->
                if (!sameItems(resume, r)) {
                    withContext(Dispatchers.Main) { resume = r }
                    HomeDiskCache.saveResume(key, r)
                }
            }
            firstBatch.third?.let { lat ->
                if (!sameItems(latest, lat)) {
                    withContext(Dispatchers.Main) { latest = lat }
                    HomeDiskCache.saveLatest(key, lat)
                }
            }
            // 库列表出来就标记完成，UI 先显示；剧集后台并行填
            withContext(Dispatchers.Main) {
                loaded = true
                if (!isRefresh) loading = false
            }
            // 第二批：每个媒体库的 items（各 15 秒超时，并行，增量更新 UI）
            val libsForItems = l ?: emptyList()
            coroutineScope {
                val itemsDefs = libsForItems.map { lib ->
                    lib.id to async {
                        try { withTimeoutOrNull(15000) { Repo.items(lib.id, 12, libName = lib.name) } }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                    }
                }
                for ((id, def) in itemsDefs) {
                    val items = def.await() ?: continue // 超时/失败：跳过，不覆盖旧数据
                    if (!keyStillValid(key)) return@coroutineScope
                    if (items.isNotEmpty() && !sameItems(libItems[id], items)) {
                        withContext(Dispatchers.Main) {
                            libItems = libItems.toMutableMap().also { it[id] = items }
                        }
                        HomeDiskCache.saveLibItems(key, id, items)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isRefresh) withContext(Dispatchers.Main) { error = e.message ?: "未知错误" }
        } finally {
            if (!isRefresh) withContext(Dispatchers.Main) { loading = false }
        }
    }

    /** 手动重试（仅出错时用）：绕过磁盘缓存，全量网络刷新 */
    fun retry() {
        val key = currentServerKey()
        serverKey = key
        loaded = false
        loading = true
        error = null
        libs = null
        resume = null
        latest = null
        libItems = emptyMap()
        scope.launch {
            loadFromNetwork(key)
        }
    }

    /** 只刷新"继续观看"一行，不碰首页其它数据（播放器退出后调用） */
    fun refreshResumeOnly() {
        val key = currentServerKey()
        scope.launch {
            try {
                val data = Repo.resumeItems()
                // 切服务器后返回的旧数据丢弃；状态赋值切 Main 线程
                if (key != currentServerKey() || sameItems(resume, data)) return@launch
                withContext(Dispatchers.Main) {
                    resume = data
                }
                HomeDiskCache.saveResume(key, data)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { }
        }
    }
}
