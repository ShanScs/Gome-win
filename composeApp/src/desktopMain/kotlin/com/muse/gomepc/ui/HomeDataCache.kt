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

    // ---- 538 诊断（paul 卡顿闪定位）：库数/各库条目/各阶段耗时，只记 host 不记账号/token
    private fun diag(msg: String) =
        com.muse.gomepc.player.DebugLog.d("HomeDiag", "服=${com.muse.gomepc.emby.Prefs.host} $msg")

    /** 当前缓存规模一行：库数、继续观看、最近添加、各库条目数（按库顺序） */
    private fun diagCounts(): String {
        val l = libs
        val perLib = l?.joinToString(",") { "${it.name}:${libItems[it.id]?.size ?: -1}" } ?: "-"
        return "库=${l?.size ?: -1} 继续观看=${resume?.size ?: -1} 最近添加=${latest?.size ?: -1} " +
            "各库条目=[$perLib] 条目合计=${libItems.values.sumOf { it.size }}"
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
        val diagT0 = System.nanoTime()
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
        if (loaded || loading) {
            diag("ensureLoaded 已加载=$loaded 加载中=$loading 切服=$serverSwitched ${diagCounts()}")
            return
        }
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
            diag("磁盘缓存秒开 切服=$serverSwitched 耗时=${(System.nanoTime() - diagT0) / 1_000_000}ms ${diagCounts()}")
            // 后台刷新，不阻塞 UI：启动时全部更新但错峰（先最近添加+继续观看，
            // 再媒体库、各库列表逐个）；切服务器/换登录走原全量刷新
            if (serverSwitched) refreshInBackground(key) else refreshStaggered(key, cachedLibs)
            return
        }
        // 无缓存，走网络首载
        diag("无磁盘缓存网络首载 切服=$serverSwitched")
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
            val diagT0 = System.nanoTime()
            diag("错峰更新开始 缓存库=${cachedLibs.size} ${diagCounts()}")
            // 第一阶段：最近添加 + 继续观看并行（用户最先看到的两块）
            coroutineScope {
                val latestDef = async {
                    val t0 = System.nanoTime()
                    val r = try { withTimeoutOrNull(15000) { Repo.latestItems(100) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    r to (System.nanoTime() - t0) / 1_000_000
                }
                val resumeDef = async {
                    val t0 = System.nanoTime()
                    val r = try { withTimeoutOrNull(15000) { Repo.resumeItems() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    r to (System.nanoTime() - t0) / 1_000_000
                }
                val (lat, latMs) = latestDef.await()
                diag("错峰 最近添加 n=${lat?.size ?: -1} 耗时=${latMs}ms 有变化=${lat != null && !sameItems(latest, lat)}")
                lat?.let {
                    if (!keyStillValid(key) || sameItems(latest, it)) return@let
                    withContext(Dispatchers.Main) { latest = it }
                    HomeDiskCache.saveLatest(key, it)
                }
                val (res, resMs) = resumeDef.await()
                diag("错峰 继续观看 n=${res?.size ?: -1} 耗时=${resMs}ms 有变化=${res != null && !sameItems(resume, res)}")
                res?.let {
                    if (!keyStillValid(key) || sameItems(resume, it)) return@let
                    withContext(Dispatchers.Main) { resume = it }
                    HomeDiskCache.saveResume(key, it)
                }
            }
            if (!keyStillValid(key)) return@launch
            // 第二阶段：媒体库列表；拉不到就用缓存的库列表继续下一阶段
            val diagLibT0 = System.nanoTime()
            val freshLibs = try { withTimeoutOrNull(15000) { Repo.libraries() } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            diag("错峰 媒体库 n=${freshLibs?.size ?: -1} 耗时=${(System.nanoTime() - diagLibT0) / 1_000_000}ms 有变化=${!freshLibs.isNullOrEmpty() && !sameLibs(libs, freshLibs)}")
            if (!keyStillValid(key)) return@launch
            val libsForItems = if (!freshLibs.isNullOrEmpty()) {
                if (!sameLibs(libs, freshLibs)) {
                    withContext(Dispatchers.Main) { libs = freshLibs }
                    HomeDiskCache.saveLibraries(key, freshLibs)
                }
                freshLibs
            } else cachedLibs
            // 第三阶段：各库列表逐个更新（单并发错峰，不与图片加载抢资源）
            val diagPerLib = mutableListOf<String>()
            for (lib in libsForItems) {
                if (!keyStillValid(key)) return@launch
                val t0 = System.nanoTime()
                val items = try { withTimeoutOrNull(15000) { Repo.items(lib.id, 12, libName = lib.name) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                diagPerLib.add("${lib.name}:${items?.size ?: -1}/${(System.nanoTime() - t0) / 1_000_000}ms")
                if (items.isNullOrEmpty()) continue // 失败/超时：保留该库旧缓存
                if (!keyStillValid(key) || sameItems(libItems[lib.id], items)) continue
                withContext(Dispatchers.Main) {
                    libItems = libItems.toMutableMap().also { it[lib.id] = items }
                }
                HomeDiskCache.saveLibItems(key, lib.id, items)
            }
            diag("错峰更新完成 总耗时=${(System.nanoTime() - diagT0) / 1_000_000}ms 各库条目/耗时=[${diagPerLib.joinToString(",")}] ${diagCounts()}")
        }
    }

    /**
     * 单次网络加载。fetch 返回 null = 超时/失败，本次不覆盖旧数据（超时返回的空列表
     * 绝不能清空"继续观看"）；只有成功返回才赋值，且每次赋值前校验 key、切回 Main 线程。
     */
    private suspend fun loadFromNetwork(key: String, isRefresh: Boolean = false) {
        val diagT0 = System.nanoTime()
        diag("网络加载开始 全量刷新=$isRefresh ${diagCounts()}")
        try {
            if (!isRefresh) withContext(Dispatchers.Main) { error = null }
            // 结构化并发：async 挂在本次 coroutineScope 下，随加载取消而取消，不泄漏
            val firstBatch = coroutineScope {
                // 失败/超时返回 null；CancellationException 必须重抛，不能被吞掉
                val libsDef = async {
                    val t0 = System.nanoTime()
                    val r = try { withTimeoutOrNull(15000) { Repo.libraries() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    r to (System.nanoTime() - t0) / 1_000_000
                }
                val resumeDef = async {
                    val t0 = System.nanoTime()
                    val r = try { withTimeoutOrNull(15000) { Repo.resumeItems() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    r to (System.nanoTime() - t0) / 1_000_000
                }
                val latestDef = async {
                    // 轮播候选池100条兜底：过滤掉只有竖版/没海报的后凑满12张横图
                    val t0 = System.nanoTime()
                    val r = try { withTimeoutOrNull(15000) { Repo.latestItems(100) } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                    r to (System.nanoTime() - t0) / 1_000_000
                }
                val (l0, lMs) = libsDef.await(); val (r0, rMs) = resumeDef.await(); val (a0, aMs) = latestDef.await()
                diag("网络第一批 库=${l0?.size ?: -1}/${lMs}ms 继续观看=${r0?.size ?: -1}/${rMs}ms 最近添加=${a0?.size ?: -1}/${aMs}ms")
                Triple(l0, r0, a0)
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
                    lib to async {
                        val t0 = System.nanoTime()
                        val r = try { withTimeoutOrNull(15000) { Repo.items(lib.id, 12, libName = lib.name) } }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { null }
                        r to (System.nanoTime() - t0) / 1_000_000
                    }
                }
                val diagPerLib = mutableListOf<String>()
                for ((lib, def) in itemsDefs) {
                    val id = lib.id
                    val (items, itemsMs) = def.await()
                    diagPerLib.add("${lib.name}:${items?.size ?: -1}/${itemsMs}ms")
                    if (items == null) continue // 超时/失败：跳过，不覆盖旧数据
                    if (!keyStillValid(key)) {
                        diag("网络加载中止(切服) 各库条目/耗时=[${diagPerLib.joinToString(",")}]")
                        return@coroutineScope
                    }
                    if (items.isNotEmpty() && !sameItems(libItems[id], items)) {
                        withContext(Dispatchers.Main) {
                            libItems = libItems.toMutableMap().also { it[id] = items }
                        }
                        HomeDiskCache.saveLibItems(key, id, items)
                    }
                }
                diag("网络第二批各库条目/耗时=[${diagPerLib.joinToString(",")}]")
            }
            diag("网络加载完成 全量刷新=$isRefresh 总耗时=${(System.nanoTime() - diagT0) / 1_000_000}ms ${diagCounts()}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diag("网络加载异常 全量刷新=$isRefresh ${e.javaClass.simpleName}: ${e.message}")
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
