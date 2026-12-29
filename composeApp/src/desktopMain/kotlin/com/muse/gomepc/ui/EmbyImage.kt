package com.muse.gomepc.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage
import java.security.MessageDigest

/**
 * Emby 图片加载器（桌面版）。
 * 用 HttpURLConnection 拉取（imageUrl 已带 token 查询参数，无需额外 header），
 * ImageIO/Skia 解码，内存 LRU + 磁盘缓存（~/.gome/image-cache，重启不重下）。
 * 不引入 Coil/Kamel（避免新依赖的仓库解析问题）。
 * 代理用系统默认（不强制 NO_PROXY，尊重系统代理/VPN，与其它请求统一）。
 */
object EmbyImageLoader {

    // 缓存上限：条目 600 + 解码像素总量 128MB（宽*高*4），双上限 LRU 淘汰。
    // 旧版上限 120 且每张图存 url+hash 两份键，实际只装约 60 张，首页海报远超 60 张，
    // 轮播海报被挤出缓存、翻回来重新下载解码（「老在加载」真因）。
    // 现在 hash 只做别名索引、不占条目名额；同一位图被多个 URL 引用只计一份字节。
    private const val MAX_CACHE = 600
    // 192MB 时实机缓存长期钉在 190MB 上限，切页再叠加详情大图/相册
    // 纹理上传，Direct3D flushAndSubmit 停滞（1.0.548/1.0.551 两次画面冻结，
    // 日志缓存均 190-191MB）。降到 128MB 给 GPU 纹理留余量，磁盘缓存兜底重解。
    // 按屏定额（对齐安卓 Glide MemorySizeCalculator：内存缓存 2 屏+位图池 3 屏）：
    // 上限 = 显示器物理像素*4*5 屏，钳 64~128MB。2400x1800 屏约 86MB，
    // 不再固定 128MB 贴上限运行（三次卡死缓存全钉 127MB）。
    private val MAX_CACHE_BYTES: Long by lazy {
        val px = try {
            val dm = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.displayMode
            dm.width.toLong() * dm.height.toLong()
        } catch (_: Exception) { 1920L * 1080L }
        (px * 4L * 5L).coerceIn(64L * 1024 * 1024, 128L * 1024 * 1024)
    }
    private const val MAX_COLOR_CACHE = 600
    private const val MAX_BANNER_CACHE = 600
    private const val MAX_NEGATIVE_CACHE = 1000
    private const val COLOR_FAILURE_TTL_MS = 30_000L
    private const val MAX_BYTES = 20 * 1024 * 1024

    private class CacheEntry(val bmp: ImageBitmap, val hashKey: String?)

    // URL → 位图（accessOrder=true，get 即刷新 LRU 顺序）
    private val cache = LinkedHashMap<String, CacheEntry>(256, 0.75f, true)
    // 内容哈希 → 首个 URL（别名索引，不占条目名额）
    private val hashIndex = HashMap<String, String>()
    // 位图引用计数（按对象身份）：多 URL 共用同一位图时字节只计一份
    private val bmpRefs = java.util.IdentityHashMap<ImageBitmap, Int>()
    private var cacheBytes = 0L
    private val lock = Any()
    // 显示引用计数：在屏位图淘汰后不 close，等最后显示释放再关（安卓 Glide 引用计数同理）
    private val displayRefs = java.util.IdentityHashMap<ImageBitmap, Int>()
    // 待 close 队列：淘汰/替换后延迟 5 秒再关，防 load 返回未上屏就被关；
    // 到期且无缓存引用、无显示引用才显式 close，不靠 GC Cleaner 在 flush 里 purge。
    private val pendingClose = java.util.IdentityHashMap<ImageBitmap, Long>()
    fun retainDisplay(bmp: ImageBitmap) { synchronized(lock) { displayRefs[bmp] = (displayRefs[bmp] ?: 0) + 1; pendingClose.remove(bmp) } }
    fun releaseDisplay(bmp: ImageBitmap) {
        synchronized(lock) {
            val n = (displayRefs[bmp] ?: 1) - 1
            if (n <= 0) { displayRefs.remove(bmp); if (bmp !in bmpRefs) pendingClose[bmp] = System.currentTimeMillis() }
            else displayRefs[bmp] = n
            processPendingCloseLocked()
        }
    }
    private fun processPendingCloseLocked() {
        val now = System.currentTimeMillis()
        val it = pendingClose.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key in bmpRefs || (displayRefs[e.key] ?: 0) > 0) { it.remove(); continue }
            if (now - e.value >= 5000) {
                it.remove()
                try { e.key.asSkiaBitmap().close() } catch (_: Exception) { }
            }
        }
    }

    // 并发上限：图片下载+解码最多 4 路、取色采样最多 2 路。
    // 旧版无上限：轮播 12 张 2560 预加载+取色、判定、首页列表图同时解码，
    // 4 核机器 CPU 被抢满、内存峰值冲高，界面像卡死（2026-12-14 用户日志）。
    private val loadSemaphore = Semaphore(4)
    private val colorSemaphore = Semaphore(2)

    // 卡死诊断计数：UI 心跳发现主线程停顿>2秒时把这几个数打进日志定位
    private val activeLoads = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeColors = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeBannerChecks = java.util.concurrent.atomic.AtomicInteger(0)
    fun diagCounts(): String =
        "图片在途=${synchronized(lock) { inFlight.size }} 加载中=${activeLoads.get()} " +
            "取色中=${activeColors.get()} 轮播判定中=${activeBannerChecks.get()} 缓存=${synchronized(lock) { cache.size }}张/${cacheBytes / 1048576}MB"

    // ---- 538 诊断聚合（paul 卡顿闪定位）：只记计数/耗时/尺寸/字节/格式，
    // 不逐图打日志、不记 URL/token；Main 每 5 秒取一次汇总并清零窗口。
    // 按 maxWidth 分档：400=卡片图 800=轮播判定 320=取色 2560=轮播/详情大图。
    private class DiagAgg {
        var count = 0; var totalMs = 0L; var maxMs = 0L
        var totalBytes = 0L; var maxBytes = 0L
        var maxW = 0; var maxH = 0
        var decodeCount = 0; var decodeTotalMs = 0L; var decodeMaxMs = 0L
        val formats = HashMap<String, Int>()
    }
    private val diagLock = Any()
    private val diagByClass = HashMap<String, DiagAgg>()
    private val diagBySource = HashMap<String, DiagAgg>()
    private var diagBannerCalls = 0; private var diagBannerCacheHits = 0
    private var diagBannerChecked = 0; private var diagBannerPass = 0; private var diagBannerFail = 0
    private var diagBannerTotalMs = 0L; private var diagBannerMaxMs = 0L

    private fun diagClass(url: String): String {
        val mw = maxWidthValueRegex.find(url)?.value?.substringAfter('=') ?: return "无maxWidth"
        return when (mw) {
            "400" -> "卡片400"; "800" -> "判定800"; "320" -> "取色320"; "2560" -> "大图2560"
            else -> "宽$mw"
        }
    }

    /** 按魔数判图片格式（不看扩展名/响应头，服务器实际发的什么一目了然） */
    private fun diagFormat(bytes: ByteArray): String {
        fun b(i: Int) = if (i < bytes.size) bytes[i].toInt() and 0xFF else -1
        return when {
            b(0) == 0xFF && b(1) == 0xD8 -> "jpeg"
            b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 -> "png"
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "webp"
            bytes.size >= 12 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp" ->
                "ftyp:" + String(bytes, 8, 4, Charsets.US_ASCII).trim() // avif/heic 等
            b(0) == 0x47 && b(1) == 0x49 && b(2) == 0x46 -> "gif"
            b(0) == 0x42 && b(1) == 0x4D -> "bmp"
            else -> "未知"
        }
    }

    /** 记一次来源耗时（内存/磁盘/网络/哈希/负缓存/排队），毫秒 */
    private fun diagSource(source: String, elapsedMs: Long) {
        synchronized(diagLock) {
            val a = diagBySource.getOrPut(source) { DiagAgg() }
            a.count++; a.totalMs += elapsedMs; if (elapsedMs > a.maxMs) a.maxMs = elapsedMs
        }
    }

    /** 记一张实际拿到字节的图：分档计数、字节、解码后尺寸、格式、解码耗时（-1=没解码，哈希命中） */
    private fun diagImage(url: String, bytes: ByteArray, bmp: ImageBitmap?, decodeMs: Long) {
        synchronized(diagLock) {
            val a = diagByClass.getOrPut(diagClass(url)) { DiagAgg() }
            a.count++
            a.totalBytes += bytes.size; if (bytes.size > a.maxBytes) a.maxBytes = bytes.size.toLong()
            if (bmp != null) {
                if (bmp.width > a.maxW) a.maxW = bmp.width
                if (bmp.height > a.maxH) a.maxH = bmp.height
            }
            if (decodeMs >= 0) {
                a.decodeCount++; a.decodeTotalMs += decodeMs
                if (decodeMs > a.decodeMaxMs) a.decodeMaxMs = decodeMs
            }
            val f = diagFormat(bytes)
            a.formats[f] = (a.formats[f] ?: 0) + 1
        }
    }

    /** 取 5 秒窗口汇总并清零；窗口内无图片活动返回 null 不刷屏 */
    fun diagSummaryAndReset(): String? {
        val byClass: Map<String, DiagAgg>; val bySource: Map<String, DiagAgg>
        val bCalls: Int; val bHits: Int; val bChecked: Int; val bPass: Int; val bFail: Int
        val bTotal: Long; val bMax: Long
        synchronized(diagLock) {
            if (diagByClass.isEmpty() && diagBySource.isEmpty() && diagBannerCalls == 0) return null
            byClass = HashMap(diagByClass); diagByClass.clear()
            bySource = HashMap(diagBySource); diagBySource.clear()
            bCalls = diagBannerCalls; bHits = diagBannerCacheHits; bChecked = diagBannerChecked
            bPass = diagBannerPass; bFail = diagBannerFail; bTotal = diagBannerTotalMs; bMax = diagBannerMaxMs
            diagBannerCalls = 0; diagBannerCacheHits = 0; diagBannerChecked = 0
            diagBannerPass = 0; diagBannerFail = 0; diagBannerTotalMs = 0; diagBannerMaxMs = 0
        }
        val sb = StringBuilder()
        for ((cls, a) in byClass.entries.sortedByDescending { it.value.count }) {
            sb.append("图[$cls n=${a.count} 字节均=${a.totalBytes / a.count / 1024}KB 最大=${a.maxBytes / 1024}KB")
            sb.append(" 尺寸最大=${a.maxW}x${a.maxH}")
            if (a.decodeCount > 0) sb.append(" 解码均=${a.decodeTotalMs / a.decodeCount}ms 最大=${a.decodeMaxMs}ms")
            sb.append(" 格式=${a.formats.entries.sortedByDescending { it.value }.joinToString(",") { "${it.key}=${it.value}" }}] ")
        }
        for ((src, a) in bySource.entries.sortedByDescending { it.value.count }) {
            sb.append("来源[$src n=${a.count} 均=${a.totalMs / a.count}ms 最大=${a.maxMs}ms] ")
        }
        if (bCalls > 0) {
            sb.append("轮播判定[调用=$bCalls 缓存命中=$bHits 实判=$bChecked 过=$bPass 不过=$bFail")
            if (bChecked > 0) sb.append(" 实判均=${bTotal / bChecked}ms 最大=${bMax}ms")
            sb.append("] ")
        }
        sb.append(diagCounts())
        return sb.toString().trim()
    }

    // 失败负缓存：URL → 过期时间。404（服务器没这张图）10 分钟内不再请求，
    // 其它失败 30 秒。旧版无负缓存：没 Thumb 的条目每次翻页/进详情都重发 404 请求。
    private val negativeCache = LinkedHashMap<String, Long>(256, 0.75f, true)

    /** 有界 LRU 写入；调用方须持 lock。 */
    private fun <K, V> putBoundedLocked(map: LinkedHashMap<K, V>, key: K, value: V, maxEntries: Int) {
        map[key] = value
        while (map.size > maxEntries) {
            val it = map.entries.iterator()
            if (!it.hasNext()) break
            it.next(); it.remove()
        }
    }

    private fun negativeHit(url: String): Boolean = synchronized(lock) {
        val exp = negativeCache[url] ?: return false
        if (System.currentTimeMillis() < exp) true else { negativeCache.remove(url); false }
    }

    private fun negativePut(url: String, ttlMs: Long) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            // 顺手清过期项，避免失败 URL 只增不减；再按 LRU 上限淘汰。
            negativeCache.entries.removeIf { it.value <= now }
            putBoundedLocked(negativeCache, url, now + ttlMs, MAX_NEGATIVE_CACHE)
        }
    }

    // 磁盘缓存：原始字节存 ~/.gome/image-cache/（与 home_cache 同在 .gome 下），
    // 上限 600MB，超了按 mtime 最旧删到 540MB。旧版只有内存缓存，APP 重启全没，
    // 轮播 12 张 2560 大图每次启动重下（2026-12-14 日志启动后密集下载约 25 秒）。
    private const val MAX_DISK_BYTES = 600L * 1024 * 1024
    private const val DISK_TRIM_TARGET = 540L * 1024 * 1024
    private val diskDir: java.io.File by lazy {
        val home = System.getProperty("user.home") ?: "."
        java.io.File(home, ".gome/image-cache").apply { mkdirs() }
    }
    private val diskTrimLock = Any()
    @Volatile private var lastDiskTrimMs = 0L

    /**
     * 磁盘缓存键：URL 去掉全部 X-Emby-* 参数（token/设备名/设备 ID/版本都会变，
     * 带进 key 的话换 token 缓存全废），保留服务器地址+路径（itemId/图片类型/序号）
     * +maxWidth（800 判定图与 2560 展示图是两份文件，各存各的）。
     */
    private fun diskFile(url: String): java.io.File {
        val q = url.indexOf('?')
        val stable = if (q < 0) url else {
            val kept = url.substring(q + 1).split('&')
                .filter { it.isNotEmpty() && !it.startsWith("X-Emby-") }
            if (kept.isEmpty()) url.substring(0, q)
            else url.substring(0, q) + "?" + kept.joinToString("&")
        }
        return java.io.File(diskDir, sha256Hex(stable.toByteArray(Charsets.UTF_8)))
    }

    /** 读磁盘缓存字节：不存在/空/超限返回 null。调用方在 IO 线程。 */
    private fun readDisk(url: String): ByteArray? = try {
        val f = diskFile(url)
        if (f.isFile && f.length() in 1..MAX_BYTES.toLong()) {
            val bytes = f.readBytes()
            // mtime 当最近访问时间用（淘汰按它排）：节流更新，1 小时内命中不重写
            val now = System.currentTimeMillis()
            if (now - f.lastModified() > 3_600_000L) f.setLastModified(now)
            bytes
        } else null
    } catch (_: Exception) { null }

    /** 写磁盘缓存：临时文件+改名防写一半被读；失败静默，不影响显示。调用方在 IO 线程。 */
    private fun writeDisk(url: String, bytes: ByteArray) {
        try {
            val f = diskFile(url)
            if (f.isFile && f.length() == bytes.size.toLong()) return
            val tmp = java.io.File(diskDir, f.name + ".tmp" + Thread.currentThread().id)
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) {
                // Windows 上目标已存在时改名会失败：删目标再改名，还不行就清临时文件
                f.delete()
                if (!tmp.renameTo(f)) tmp.delete()
            }
            trimDiskIfNeeded()
        } catch (_: Exception) { }
    }

    /** 磁盘超上限时按 mtime 最旧删到目标线；60 秒内只扫一次目录。调用方在 IO 线程。 */
    private fun trimDiskIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastDiskTrimMs < 60_000L) return
        synchronized(diskTrimLock) {
            if (System.currentTimeMillis() - lastDiskTrimMs < 60_000L) return
            lastDiskTrimMs = System.currentTimeMillis()
            try {
                val files = diskDir.listFiles()?.filter { it.isFile } ?: return
                var total = files.sumOf { it.length() }
                if (total <= MAX_DISK_BYTES) return
                for (f in files.sortedBy { it.lastModified() }) {
                    if (total <= DISK_TRIM_TARGET) break
                    val len = f.length()
                    if (f.delete()) total -= len
                }
            } catch (_: Exception) { }
        }
    }

    // 预编译正则：colorKey/bannerKey 在组合期被反复调用（轮播过滤 100 条候选），
    // 每次现编译 Regex 是纯浪费
    private val maxWidthRegex = Regex("([?&])maxWidth=\\d+&?")
    private val maxWidthValueRegex = Regex("maxWidth=\\d+")

    private fun bmpBytes(bmp: ImageBitmap): Long = bmp.width.toLong() * bmp.height.toLong() * 4L

    /** 引用 +1；首次引用时计入字节总量。调用方须持 lock。 */
    private fun retain(bmp: ImageBitmap) {
        val n = bmpRefs[bmp] ?: 0
        if (n == 0) cacheBytes += bmpBytes(bmp)
        bmpRefs[bmp] = n + 1
    }

    /** 引用 -1；归零时扣回字节总量。调用方须持 lock。 */
    private fun release(bmp: ImageBitmap) {
        val n = (bmpRefs[bmp] ?: 1) - 1
        if (n <= 0) {
            bmpRefs.remove(bmp)
            cacheBytes -= bmpBytes(bmp)
            // 淘汰显式 close：进待关队列（显示中/刚 load 未上屏的延迟保护见 pendingClose）
            if ((displayRefs[bmp] ?: 0) <= 0) pendingClose[bmp] = System.currentTimeMillis()
        } else {
            bmpRefs[bmp] = n
        }
        processPendingCloseLocked()
    }

    /** 超上限时从最久未用开始淘汰（至少留 1 条，单图超限也不自淘汰）。调用方须持 lock。 */
    private fun evictLocked() {
        while (cache.size > 1 && (cache.size > MAX_CACHE || cacheBytes > MAX_CACHE_BYTES)) {
            val it = cache.entries.iterator()
            if (!it.hasNext()) break
            val eldest = it.next()
            it.remove()
            eldest.value.hashKey?.let { hk ->
                if (hashIndex[hk] == eldest.key) hashIndex.remove(hk)
            }
            release(eldest.value.bmp)
        }
    }

    // 加载失败日志节流：最多 5 秒记一行（带被压掉的计数），否则首页一片图失败就刷屏。
    // 之前所有失败都静默返回 null，日志里查不到图片为什么出不来。
    @Volatile private var lastFailLogMs = 0L
    private val suppressedFails = java.util.concurrent.atomic.AtomicInteger(0)

    private fun logLoadFail(url: String, reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastFailLogMs >= 5000) {
            lastFailLogMs = now
            val sup = suppressedFails.getAndSet(0)
            com.muse.gomepc.player.DebugLog.d("Image", "加载失败($reason): $url" + if (sup > 0) "（另有 $sup 条失败未记）" else "")
        } else {
            suppressedFails.incrementAndGet()
        }
    }

    fun getCached(url: String): ImageBitmap? = synchronized(lock) { cache[url]?.bmp }

    /** 按内容哈希查缓存（命中时刷新对应 URL 条目的 LRU 顺序） */
    private fun getByHash(hashKey: String): ImageBitmap? = synchronized(lock) {
        hashIndex[hashKey]?.let { cache[it]?.bmp }
    }

    /**
     * 哈希命中宽度门控：服务器不理 maxWidth 时同图各档字节相同，先按小档
     * （判定 800/取色 320）解码缩放进缓存后，大档（详情/轮播 2560）哈希命中
     * 会拿小图顶替大图上屏像素化。命中位图宽须 >= min(请求宽, 原图宽)，
     * 否则不算命中，按请求宽重新解码原字节。
     */
    private fun getByHashSized(hashKey: String, bytes: ByteArray, url: String): ImageBitmap? {
        val bmp = getByHash(hashKey) ?: return null
        val reqW = maxWidthValueRegex.find(url)?.value?.substringAfter('=')?.toIntOrNull() ?: return bmp
        if (bmp.width >= reqW) return bmp
        val srcW = try { SkiaImage.makeFromEncoded(bytes).use { it.width } } catch (_: Exception) { return bmp }
        return if (bmp.width >= minOf(reqW, srcW)) bmp else null
    }

    private fun putCached(url: String, bmp: ImageBitmap, hashKey: String? = null) {
        synchronized(lock) {
            val old = cache[url]
            if (old != null && old.bmp === bmp) {
                // 同 URL 同位图：只补 hash 别名，不重复计数
                if (hashKey != null && old.hashKey == null) {
                    cache[url] = CacheEntry(bmp, hashKey)
                    if (hashKey !in hashIndex) hashIndex[hashKey] = url
                }
                return
            }
            if (old != null) {
                old.hashKey?.let { hk -> if (hashIndex[hk] == url) hashIndex.remove(hk) }
                release(old.bmp)
            }
            cache[url] = CacheEntry(bmp, hashKey)
            retain(bmp)
            if (hashKey != null) {
                val aliased = hashIndex[hashKey]?.let { cache[it]?.bmp }
                if (aliased == null || bmp.width > aliased.width) hashIndex[hashKey] = url
            }
            evictLocked()
        }
    }

    // 海报背景色缓存（渐变主题）：URL -> ARGB 原色；0 表示本次取不到，同样只保留短 TTL。
    private val bgCache = LinkedHashMap<String, Int>(256, 0.75f, true)
    private val bgFailureAt = HashMap<String, Long>()

    /** 读背景色缓存并处理失败 TTL；调用方须持 lock。null=未知，0=TTL 内已知无色。 */
    private fun bgCachedLocked(key: String): Int? {
        val v = bgCache[key] ?: return null
        if (v != 0) return v
        val at = bgFailureAt[key] ?: 0L
        if (System.currentTimeMillis() - at < COLOR_FAILURE_TTL_MS) return 0
        bgCache.remove(key); bgFailureAt.remove(key)
        return null
    }

    // 取色缓存键去掉 maxWidth：同一张图不同 maxWidth（轮播/详情 2560 宽、相册 800 宽）
    // 底板色一样，键不归一化的话详情页进门还要重新下载取色，渐变慢一拍
    private fun colorKey(url: String): String =
        url.replace(maxWidthRegex, "$1").trimEnd('&', '?')

    /** 同步查候选链背景色缓存：null=还没取过；0=TTL 内取过但取不到；其余为 ARGB。 */
    fun cachedFirstBg(urls: List<String>, landscapeOnly: Boolean = false): Int? {
        var firstOk: String? = null
        for (u in urls) {
            if (u.isBlank()) continue
            val c = synchronized(lock) { bgCachedLocked(colorKey(u)) }
            val bmp = getCached(u)
            if (bmp == null) {
                if (c != null) return c
                continue
            }
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            return c
        }
        val ok = firstOk ?: return null
        return synchronized(lock) { bgCachedLocked(colorKey(ok)) }
    }

    /** 候选链第一张展示图的 PosterDark 底板色；竖图在 landscapeOnly 时跳过，全竖图退回第一张成功图。 */
    suspend fun firstBg(urls: List<String>, landscapeOnly: Boolean = false): Int? {
        var firstOk: String? = null
        for (u in urls) {
            // 只下小图判横竖+取色，展示大图由 EmbyImage/轮播双缓冲另行加载
            val bmp = loadForColor(u) ?: continue
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            return loadBg(u)
        }
        return firstOk?.let { loadBg(it) }
    }

    suspend fun loadBg(url: String): Int? {
        if (url.isBlank()) return null
        synchronized(lock) { bgCachedLocked(colorKey(url)) }?.let { return it.takeIf { c -> c != 0 } }
        val bmp = loadForColor(url) ?: return null
        retainDisplay(bmp)
        val c = try {
            withContext(Dispatchers.IO) {
                colorSemaphore.withPermit {
                    activeColors.incrementAndGet()
                    try { PosterDark.darkOf(bmp) } finally { activeColors.decrementAndGet() }
                }
            }
        } finally { releaseDisplay(bmp) }
        com.muse.gomepc.player.DebugLog.d("PosterDark", "背景色 ${bmp.width}x${bmp.height} -> ${c?.let { "#%06X".format(it and 0xFFFFFF) } ?: "无"}")
        synchronized(lock) {
            val key = colorKey(url)
            putBoundedLocked(bgCache, key, c ?: 0, MAX_COLOR_CACHE)
            if (c == null) bgFailureAt[key] = System.currentTimeMillis() else bgFailureAt.remove(key)
            bgFailureAt.keys.retainAll(bgCache.keys)
        }
        return c
    }

    /**
     * 解码并在当前（IO）线程强制把像素解出来。
     * SkiaImage.makeFromEncoded 是懒解码：只解析尺寸，真正 JPEG 解码推迟到
     * 首次绘制——那是在 UI 线程。首页几十张海报+轮播 2560 大图首次上屏时
     * 解码全挤在 UI 线程，就是卡死感的主因（限流/磁盘缓存都没堵住它，
     * 因为解码根本不在加载线程发生）。逐条读像素逼它在 IO 线程解完并缓存，
     * UI 线程绘制时只剩贴图。读失败不影响返回位图（退回懒解码）。
     */
    private fun decodeForce(bytes: ByteArray, maxWidth: Int? = null): ImageBitmap? {
        val srcImage = try {
            SkiaImage.makeFromEncoded(bytes)
        } catch (_: Exception) { return null }
        // 服务器不理 maxWidth 时返回原图（实机卡片图 3000x5333/4320x7680，
        // 单张解码 64-132MB）：不缩放就进缓存，一张挤掉半个缓存，
        // 滚动时卡片反复淘汰重解+大纹理上传，卡顿闪烁（James 体感）。
        // 按请求宽等比缩到目标尺寸再缓存/绘制，卡片 120dp 显示足够。
        val scaledImage = if (maxWidth != null && srcImage.width > maxWidth) {
            try {
                val targetH = (srcImage.height.toLong() * maxWidth / srcImage.width).toInt().coerceAtLeast(1)
                val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(maxWidth, targetH)
                surface.canvas.drawImageRect(
                    srcImage,
                    org.jetbrains.skia.Rect.makeWH(srcImage.width.toFloat(), srcImage.height.toFloat()),
                    org.jetbrains.skia.Rect.makeWH(maxWidth.toFloat(), targetH.toFloat()),
                    org.jetbrains.skia.SamplingMode.MITCHELL,
                    null,
                    true
                )
                val snap = surface.makeImageSnapshot()
                try { surface.close() } catch (_: Exception) { }
                try { srcImage.close() } catch (_: Exception) { }
                snap
            } catch (_: Exception) { srcImage }
        } else srcImage
        val bmp = scaledImage.toComposeImageBitmap()
        try {
            val stripH = 64
            val buf = IntArray(bmp.width * minOf(stripH, bmp.height))
            var y = 0
            while (y < bmp.height) {
                val h = minOf(stripH, bmp.height - y)
                bmp.readPixels(buf, 0, y, bmp.width, h, 0, bmp.width)
                y += h
            }
        } catch (_: Exception) { }
        return bmp
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    // 在途去重：同一 URL 并发加载（预加载与页面显示撞车）只发一次请求、共用结果；
    // 共享任务挂独立 scope，某个调用方取消不影响其他等待者
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = HashMap<String, CompletableDeferred<ImageBitmap?>>()

    suspend fun load(url: String): ImageBitmap? {
        if (url.isBlank()) return null
        val diagT0 = System.nanoTime()
        getCached(url)?.let { diagSource("内存命中", (System.nanoTime() - diagT0) / 1_000_000); return it }
        if (negativeHit(url)) { diagSource("负缓存", (System.nanoTime() - diagT0) / 1_000_000); return null }
        val (deferred, isNew) = synchronized(lock) {
            inFlight[url]?.let { it to false }
                ?: (CompletableDeferred<ImageBitmap?>().also { inFlight[url] = it } to true)
        }
        if (isNew) {
            loadScope.launch {
                try {
                    deferred.complete(loadInternal(url))
                } catch (e: Exception) {
                    deferred.completeExceptionally(e)
                } finally {
                    synchronized(lock) { if (inFlight[url] === deferred) inFlight.remove(url) }
                }
            }
        }
        return deferred.await()
    }

    // 轮播横图判定缓存：候选链（Thumb/Backdrop）→ 是否有横图。
    // 规矩：轮播只上横板海报/横板剧照，只有竖版的条目不上轮播；
    // 横竖要加载后看尺寸才知道，判定结果缓存住，同条目不重复判定
    private val bannerLandscapeCache = LinkedHashMap<String, Boolean>(256, 0.75f, true)

    // 判定键去掉 maxWidth：判定用 800 小图、展示用 2560 大图，同一张图判定结果通用
    private fun bannerKey(chain: List<String>): String =
        chain.filter { it.isNotBlank() }.map { colorKey(it) }.distinct().joinToString("\n")

    /** 同图改请求宽：maxWidth 与 maxHeight 成对等比改（官方成对参数，单改一个会错位） */
    private fun scaledImageUrl(url: String, targetW: Int): String {
        val mw = maxWidthValueRegex.find(url)?.value?.substringAfter('=')?.toIntOrNull() ?: return url
        if (mw <= 0) return url
        var out = url.replace(maxWidthValueRegex, "maxWidth=$targetW")
        val mhRegex = Regex("maxHeight=\\d+")
        val mh = mhRegex.find(out)?.value?.substringAfter('=')?.toIntOrNull()
        val newH = if (mh != null) (mh.toLong() * targetW / mw).toInt().coerceAtLeast(1) else null
        if (newH != null) out = out.replace(mhRegex, "maxHeight=$newH")
        return out
    }

    /** 判定用小图地址：同图降到 800 宽，只判横竖不用下 2560 大图 */
    private fun bannerCheckUrl(url: String): String =
        if (url.contains("maxWidth=")) scaledImageUrl(url, 800) else url

    /** 取色小图地址：320 宽足够采样，取色不再解码/读 2560 大图（paul 卡顿/闪）；
     *  colorKey 去掉 maxWidth，小图取的底板色与大图共用同一缓存键。 */
    private fun hueSmallUrl(url: String): String =
        if (url.contains("maxWidth=")) scaledImageUrl(url, 320)
        else url + (if (url.contains('?')) "&" else "?") + "maxWidth=320&maxHeight=480&quality=90"

    /** 取色用位图：大图已缓存就用大图（不另下），没缓存只下 320 小图采样。 */
    private suspend fun loadForColor(url: String): ImageBitmap? =
        getCached(url) ?: load(hueSmallUrl(url)) ?: load(url)

    /** 同步查轮播横图判定缓存：null=还没判定过，true=有横图可上轮播，false=只有竖版不上 */
    fun cachedBannerLandscape(chain: List<String>): Boolean? =
        synchronized(lock) { bannerLandscapeCache[bannerKey(chain)] }

    /**
     * 判定轮播候选链（只传 Thumb/Backdrop，不传 Primary 竖版海报）里有没有横图：
     * 依次加载，任一张宽>=高即有横图；全是竖图/加载失败（服务器上没这张图）即没有。
     * 判定只看尺寸，用 800 宽小图判（展示仍 2560 大图，判定通过后另行预加载）；
     * 2560 大图已在缓存时直接用缓存尺寸，不再下小图。
     */
    suspend fun checkBannerLandscape(chain: List<String>): Boolean {
        val diagT0 = System.nanoTime()
        synchronized(diagLock) { diagBannerCalls++ }
        cachedBannerLandscape(chain)?.let {
            synchronized(diagLock) { diagBannerCacheHits++ }
            return it
        }
        activeBannerChecks.incrementAndGet()
        try {
        var result = false
        for (u in chain.filter { it.isNotBlank() }.distinct()) {
            val bmp = getCached(u) ?: load(bannerCheckUrl(u)) ?: continue
            if (bmp.width >= bmp.height) {
                result = true
                break
            }
        }
        synchronized(lock) { putBoundedLocked(bannerLandscapeCache, bannerKey(chain), result, MAX_BANNER_CACHE) }
        val diagMs = (System.nanoTime() - diagT0) / 1_000_000
        synchronized(diagLock) {
            diagBannerChecked++; if (result) diagBannerPass++ else diagBannerFail++
            diagBannerTotalMs += diagMs; if (diagMs > diagBannerMaxMs) diagBannerMaxMs = diagMs
        }
        return result
        } finally {
            activeBannerChecks.decrementAndGet()
        }
    }

    private suspend fun loadInternal(url: String): ImageBitmap? {
        getCached(url)?.let { return it }
        if (negativeHit(url)) return null
        val diagQueueT0 = System.nanoTime()
        return loadSemaphore.withPermit {
        diagSource("限流排队", (System.nanoTime() - diagQueueT0) / 1_000_000)
        activeLoads.incrementAndGet()
        try {
            withContext(Dispatchers.IO) {
                // 磁盘缓存命中直接解码，不发请求（重启后轮播大图不用重下）；
                // 文件损坏解不出就删掉，继续走网络
                val diagDiskT0 = System.nanoTime()
                readDisk(url)?.let { diskBytes ->
                    val hashKey = "sha256:${sha256Hex(diskBytes)}"
                    getByHashSized(hashKey, diskBytes, url)?.let {
                        diagImage(url, diskBytes, it, -1)
                        diagSource("磁盘哈希命中", (System.nanoTime() - diagDiskT0) / 1_000_000)
                        putCached(url, it, hashKey)
                        return@withContext it
                    }
                    val diagDecT0 = System.nanoTime()
                    val bmp = decodeForce(diskBytes, maxWidthValueRegex.find(url)?.value?.substringAfter('=')?.toIntOrNull())
                    diagImage(url, diskBytes, bmp, (System.nanoTime() - diagDecT0) / 1_000_000)
                    if (bmp != null) {
                        diagSource("磁盘命中", (System.nanoTime() - diagDiskT0) / 1_000_000)
                        putCached(url, bmp, hashKey)
                        return@withContext bmp
                    }
                    try { diskFile(url).delete() } catch (_: Exception) { }
                }
                // 系统默认代理（不强制 NO_PROXY）
                val diagNetT0 = System.nanoTime()
                val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 20000
                }
                try {
                    if (c.responseCode !in 200..299) {
                        diagSource("网络失败HTTP${c.responseCode}", (System.nanoTime() - diagNetT0) / 1_000_000)
                        logLoadFail(url, "HTTP ${c.responseCode}")
                        // 404=服务器没这张图，10 分钟不再请求；其它状态 30 秒
                        negativePut(url, if (c.responseCode == 404) 600_000L else 30_000L)
                        // 消费错误流，否则连接无法复用
                        try { c.errorStream?.use { it.readAllBytes() } } catch (_: Exception) { }
                        return@withContext null
                    }
                    val bytes = c.inputStream.use { readUpTo(it, MAX_BYTES) } ?: run {
                        logLoadFail(url, "读取失败或超限")
                        negativePut(url, 30_000L)
                        return@withContext null
                    }
                    if (bytes.isEmpty()) {
                        logLoadFail(url, "空响应")
                        negativePut(url, 30_000L)
                        return@withContext null
                    }
                    // 按字节去重：同一张图换了 URL（token/尺寸参数不同）时命中内容哈希，不重复解码；
                    // hash 只做别名索引不占缓存条目名额（旧版双存把实际容量砍半）
                    diagSource("网络下载", (System.nanoTime() - diagNetT0) / 1_000_000)
                    val hashKey = "sha256:${sha256Hex(bytes)}"
                    getByHashSized(hashKey, bytes, url)?.let {
                        diagImage(url, bytes, it, -1)
                        diagSource("网络哈希命中", (System.nanoTime() - diagNetT0) / 1_000_000)
                        putCached(url, it, hashKey)
                        writeDisk(url, bytes)
                        return@withContext it
                    }
                    val diagDecT0 = System.nanoTime()
                    val bmp = decodeForce(bytes, maxWidthValueRegex.find(url)?.value?.substringAfter('=')?.toIntOrNull())
                    diagImage(url, bytes, bmp, (System.nanoTime() - diagDecT0) / 1_000_000)
                    if (bmp != null) {
                        putCached(url, bmp, hashKey)
                        writeDisk(url, bytes)
                    } else {
                        logLoadFail(url, "解码失败 ${bytes.size}B")
                        negativePut(url, 600_000L)
                    }
                    bmp
                } finally {
                    c.disconnect()
                }
            }
        } catch (e: Exception) {
            logLoadFail(url, "异常 ${e.javaClass.simpleName}: ${e.message}")
            negativePut(url, 30_000L)
            null
        } finally {
            activeLoads.decrementAndGet()
        }
        }
    }

    /** 带上限读取：超限返回 null（防超大图片撑爆内存） */
    private fun readUpTo(input: java.io.InputStream, maxBytes: Int): ByteArray? {
        return try {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } catch (_: Exception) { null }
    }

    fun clear() {
        synchronized(lock) {
            cache.values.forEach { e -> if ((displayRefs[e.bmp] ?: 0) <= 0) pendingClose[e.bmp] = 0L }
            cache.clear()
            hashIndex.clear()
            bmpRefs.clear()
            cacheBytes = 0L
            bgCache.clear()
            bgFailureAt.clear()
            bannerLandscapeCache.clear()
            negativeCache.clear()
            processPendingCloseLocked()
        }
        loadScope.launch {
            try { diskDir.listFiles()?.forEach { it.delete() } } catch (_: Exception) { }
        }
    }
}

/**
 * 带缓存的图片组件。url 为空或加载失败时显示 [fallback]。
 * [fallbackUrl]：主 url 加载失败（404 等）时尝试的兜底图 URL（1:1 安卓 Glide .thumbnail 语义，
 * 例如详情页头图先试 Backdrop、没有则用 Primary 海报），都失败才显示 [fallback]。
 * [fallbackUrls]：fallbackUrl 之后继续尝试的兜底链（按顺序），例如横板海报(Thumb) →
 * 剧照(Backdrop) → 竖版海报(Primary) 的三级兜底。
 */
@Composable
fun EmbyImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    fallbackUrl: String? = null,
    fallbackUrls: List<String> = emptyList(),
    // 横图模式（详情头图/首页轮播）：只接受横图（宽>=高）；服务器上 Thumb 存成竖版海报时
    // （如某剧 Thumb 与 Primary 是同一个竖版文件），竖图视为未命中，继续试下一个，
    // 全是竖图时退回第一张成功的图（总比空白好）。
    landscapeOnly: Boolean = false,
    // 双缓冲（轮播用）：换图时旧图保留到新图加载完，不闪占位/空白
    keepPrevious: Boolean = false,
    fallback: @Composable () -> Unit = {}
) {
    val candidates = (listOfNotNull(url, fallbackUrl) + fallbackUrls).filter { it.isNotBlank() }.distinct()
    // 候选链稳定键：调用方每次重组现拼 fallbackUrls 列表，拿列表对象做
    // remember/LaunchedEffect key 会让图片状态反复重置、加载链重跑，
    // 缓存被淘汰时闪回占位（海报一直闪）。按 URL 内容拼键，重组不重置。
    val candidateKey = candidates.joinToString("\n")
    // 初始值查整条候选链的缓存（不只主 url）：轮播翻页重组时兜底图已缓存就先显示，
    // 不闪占位；横图模式优先已缓存的横图，全是竖图先显示第一张、后台继续找横图
    var bitmap by remember(if (keepPrevious) Unit else candidateKey, landscapeOnly) {
        val cachedList = candidates.mapNotNull { EmbyImageLoader.getCached(it) }
        mutableStateOf(
            if (landscapeOnly) cachedList.firstOrNull { it.width >= it.height } ?: cachedList.firstOrNull()
            else cachedList.firstOrNull()
        )
    }
    var failed by remember(candidateKey, landscapeOnly) { mutableStateOf(false) }
    // 请求序号：url 变化时旧加载可能仍在 IO 阻塞读，返回后用序号校验丢弃过期结果
    val loadSeq = remember { java.util.concurrent.atomic.AtomicInteger(0) }

    LaunchedEffect(candidateKey, landscapeOnly) {
        val mySeq = loadSeq.incrementAndGet()
        fun isCurrent() = loadSeq.get() == mySeq
        if (url.isNullOrBlank()) {
            failed = true
            return@LaunchedEffect
        }
        // 主图已缓存且满足横图要求：直接显示，不再走兜底链
        val primaryCached = EmbyImageLoader.getCached(url)
        if (primaryCached != null && (!landscapeOnly || primaryCached.width >= primaryCached.height)) {
            if (bitmap !== primaryCached) bitmap = primaryCached
            return@LaunchedEffect
        }
        // 依次尝试候选链；横图模式下优先横图，竖图跳过；全是竖图时退回第一张成功的图。
        // 搜索期间保留已显示的缓存图不清空（旧版竖图先置 null，翻页闪一下占位）
        var firstOk: ImageBitmap? = null
        var bmp: ImageBitmap? = null
        for (u in candidates) {
            val b = EmbyImageLoader.load(u)
            if (!isCurrent()) return@LaunchedEffect
            if (b == null) continue
            if (firstOk == null) firstOk = b
            if (!landscapeOnly || b.width >= b.height) { bmp = b; break }
        }
        if (bmp == null) bmp = firstOk
        if (bmp != null) bitmap = bmp else if (bitmap == null) failed = true
    }

    val shownBmp = bitmap
    DisposableEffect(shownBmp) {
        if (shownBmp != null) EmbyImageLoader.retainDisplay(shownBmp)
        onDispose { if (shownBmp != null) EmbyImageLoader.releaseDisplay(shownBmp) }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap!!,
            contentDescription = contentDescription,
            modifier = modifier,
            contentScale = contentScale
        )
    } else {
        // 加载中也显示 fallback（占位），避免空白闪烁由调用方决定
        Box(modifier) { fallback() }
    }
}
