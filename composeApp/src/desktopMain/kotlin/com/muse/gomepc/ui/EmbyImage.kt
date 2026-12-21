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

    // 缓存上限：条目 600 + 解码像素总量 384MB（宽*高*4），双上限 LRU 淘汰。
    // 旧版上限 120 且每张图存 url+hash 两份键，实际只装约 60 张，首页海报远超 60 张，
    // 轮播海报被挤出缓存、翻回来重新下载解码（「老在加载」真因）。
    // 现在 hash 只做别名索引、不占条目名额；同一位图被多个 URL 引用只计一份字节。
    private const val MAX_CACHE = 600
    private const val MAX_CACHE_BYTES = 192L * 1024 * 1024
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

    // 并发上限：图片下载+解码最多 4 路、取色采样最多 2 路。
    // 旧版无上限：轮播 12 张 2560 预加载+取色、判定、首页列表图同时解码，
    // 4 核机器 CPU 被抢满、内存峰值冲高，界面像卡死（2026-12-14 用户日志）。
    private val loadSemaphore = Semaphore(4)
    private val hueSemaphore = Semaphore(2)

    // 卡死诊断计数：UI 心跳发现主线程停顿>2秒时把这几个数打进日志定位
    private val activeLoads = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeHues = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeBannerChecks = java.util.concurrent.atomic.AtomicInteger(0)
    fun diagCounts(): String =
        "图片在途=${synchronized(lock) { inFlight.size }} 加载中=${activeLoads.get()} " +
            "取色中=${activeHues.get()} 轮播判定中=${activeBannerChecks.get()} 缓存=${synchronized(lock) { cache.size }}张/${cacheBytes / 1048576}MB"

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
    private val negativeCache = HashMap<String, Long>()

    private fun negativeHit(url: String): Boolean = synchronized(lock) {
        val exp = negativeCache[url] ?: return false
        if (System.currentTimeMillis() < exp) true else { negativeCache.remove(url); false }
    }

    private fun negativePut(url: String, ttlMs: Long) {
        synchronized(lock) { negativeCache[url] = System.currentTimeMillis() + ttlMs }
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

    // 预编译正则：hueKey/bannerKey 在组合期被反复调用（轮播过滤 100 条候选），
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
        } else {
            bmpRefs[bmp] = n
        }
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
            if (hashKey != null && hashKey !in hashIndex) hashIndex[hashKey] = url
            evictLocked()
        }
    }

    // 海报主色相缓存（渐变主题用）：URL → 主色相（度，0..360）；NaN 表示该图是黑白灰、没有主色
    private val hueCache = mutableMapOf<String, Float>()
    // 海报背景色缓存（渐变主题）：URL -> ARGB 原色；0 表示取不到
    private val bgCache = mutableMapOf<String, Int>()

    // 取色缓存键去掉 maxWidth：同一张图不同 maxWidth（轮播/详情 2560 宽、相册 800 宽）
    // 主色一样，键不归一化的话详情页进门还要重新下载取色，渐变慢一拍
    private fun hueKey(url: String): String =
        url.replace(maxWidthRegex, "$1").trimEnd('&', '?')

    fun getHue(url: String): Float? = synchronized(lock) { hueCache[hueKey(url)]?.takeUnless { it.isNaN() } }

    /** 海报主色相（渐变主题用）：加载图后取色并缓存；拿不到或图是黑白灰返回 null。 */
    suspend fun loadHue(url: String): Float? {
        if (url.isBlank()) return null
        synchronized(lock) { hueCache[hueKey(url)] }?.let { return if (it.isNaN()) null else it }
        val bmp = loadForHue(url) ?: return null
        val h = withContext(Dispatchers.IO) {
            hueSemaphore.withPermit {
                activeHues.incrementAndGet()
                try { posterHue(bmp) } finally { activeHues.decrementAndGet() }
            }
        }
        val kind = when {
            url.contains("Thumb") -> "Thumb"
            url.contains("Backdrop") -> "Backdrop"
            url.contains("Primary") -> "Primary"
            else -> "?"
        }
        com.muse.gomepc.player.DebugLog.d("Hue", "取色 $kind ${bmp.width}x${bmp.height} -> ${h?.let { "%.1f".format(it) } ?: "无色"}")
        synchronized(lock) { hueCache[hueKey(url)] = h ?: Float.NaN }
        return h
    }

    /**
     * 同步查候选链主色缓存（渐变零延迟用）：外层 null=还没取过、要走 firstHue 异步取；
     * 内层 null=已取过且是黑白灰。只在能确定展示图是哪张时返回：
     * 候选图已缓存且满足横图要求、且其主色已缓存。
     */
    fun cachedFirstHue(urls: List<String>, landscapeOnly: Boolean = false): Float?? {
        var firstOk: String? = null
        for (u in urls) {
            if (u.isBlank()) continue
            val h = synchronized(lock) { hueCache[hueKey(u)] }
            val bmp = getCached(u)
            if (bmp == null) {
                // 图没缓存但色已预取（如轮播预取、详情查）：色在即展示图已定
                if (h != null) return if (h.isNaN()) null else h
                continue
            }
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            if (h == null) return null
            return if (h.isNaN()) null else h
        }
        val ok = firstOk ?: return null
        val h = synchronized(lock) { hueCache[hueKey(ok)] } ?: return null
        return if (h.isNaN()) null else h
    }

    /**
     * 候选链里第一张展示图的主色（跟展示用的图一致：竖图在 landscapeOnly 时跳过；
     * 灰图返回 null，不再往后找——展示的就是这张灰图，背景也该跟它走）。
     * 图加载失败才往下一张找。
     * 全是竖图（或横图都加载失败）时跟展示一致：取第一张成功的图——展示在这种情况下
     * 也是退回第一张图裁剪显示，而不是留白；取色要是直接判没颜色，背景就白了。
     */
    /** 同步查候选链背景色缓存：外层 null=还没取过；内层 null=取过但取不到。 */
    fun cachedFirstBg(urls: List<String>, landscapeOnly: Boolean = false): Int?? {
        var firstOk: String? = null
        for (u in urls) {
            if (u.isBlank()) continue
            val c = synchronized(lock) { bgCache[hueKey(u)] }
            val bmp = getCached(u)
            if (bmp == null) {
                if (c != null) return if (c == 0) null else c
                continue
            }
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            if (c == null) return null
            return if (c == 0) null else c
        }
        val ok = firstOk ?: return null
        val c = synchronized(lock) { bgCache[hueKey(ok)] } ?: return null
        return if (c == 0) null else c
    }

    /** 候选链第一张展示图的背景色（原色不压暗）；跟展示图一致的规则同 firstHue。 */
    suspend fun firstBg(urls: List<String>, landscapeOnly: Boolean = false): Int? {
        var firstOk: String? = null
        for (u in urls) {
            // 只下小图判横竖+取色，展示大图由 EmbyImage/轮播双缓冲另行加载
            val bmp = loadForHue(u) ?: continue
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            return loadBg(u)
        }
        return firstOk?.let { loadBg(it) }
    }

    suspend fun loadBg(url: String): Int? {
        if (url.isBlank()) return null
        synchronized(lock) { bgCache[hueKey(url)] }?.let { return if (it == 0) null else it }
        val bmp = loadForHue(url) ?: return null
        val c = withContext(Dispatchers.IO) {
            hueSemaphore.withPermit { posterBgColor(bmp) }
        }
        com.muse.gomepc.player.DebugLog.d("Hue", "背景色 ${bmp.width}x${bmp.height} -> ${c?.let { "#%06X".format(it and 0xFFFFFF) } ?: "无"}")
        synchronized(lock) { bgCache[hueKey(url)] = c ?: 0 }
        return c
    }

    /**
     * 海报背景色：只采边缘（上/下各 12%、左右各 8%），不采中间人物区；
     * 颜色量化分桶取出现最多的那一桶，桶内平均出原色，不压暗不降饱和。
     */
    private fun posterBgColor(bmp: ImageBitmap): Int? {
        val w = bmp.width; val h = bmp.height
        if (w < 16 || h < 16) return null
        val counts = HashMap<Int, IntArray>() // 桶 -> [count, rSum, gSum, bSum]
        val rowBuf = IntArray(w)
        val rows = 48; val cols = 48
        for (gy in 0 until rows) {
            val y = ((gy + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
            try { bmp.readPixels(rowBuf, 0, y, w, 1, 0, w) } catch (_: Exception) { return null }
            val yEdge = y < h * 0.12f || y > h * 0.88f
            for (gx in 0 until cols) {
                val x = ((gx + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                if (!yEdge && x >= w * 0.08f && x <= w * 0.92f) continue
                val px = rowBuf[x]
                val r = (px shr 16) and 0xFF; val g = (px shr 8) and 0xFF; val b = px and 0xFF
                val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
                val a = counts.getOrPut(key) { IntArray(4) }
                a[0]++; a[1] += r; a[2] += g; a[3] += b
            }
        }
        val best = counts.values.maxByOrNull { a ->
            val r = a[1] / a[0]; val g = a[2] / a[0]; val b = a[3] / a[0]
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            a[0] * (0.25f + sat)
        } ?: return null
        if (best[0] < 12) return null
        val r = best[1] / best[0]; val g = best[2] / best[0]; val b = best[3] / best[0]
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    suspend fun firstHue(urls: List<String>, landscapeOnly: Boolean = false): Float? {
        var firstOk: String? = null
        for (u in urls) {
            val bmp = loadForHue(u) ?: continue
            if (firstOk == null) firstOk = u
            if (landscapeOnly && bmp.height > bmp.width) continue
            return loadHue(u)
        }
        return firstOk?.let { loadHue(it) }
    }

    /**
     * 海报主色相：先取底部 20%（背景接在海报底边，底色跟底边走才没有缝）；
     * 底部没颜色再取整张（人脸头发的暖色多在海报中间，底部取不到时靠整张兜底）；
     * 整张也没颜色就是黑白海报，返回 null。
     * 黑白灰不算颜色：过暗（黑与暗阴影，亮度低于 100 的色偏只是阴影的色调）/过亮像素跳过，
     * 饱和度低于 0.25 的带色偏灰像素也跳过；底部那条有效色点太少（少于 24 个）也算没颜色，
     * 免得几个阴影杂点就定了整页的色；整张有效色点少于 8 个才算没颜色。
     * 网格要密：人脸只占海报很小一块，8x8 的稀疏网格可能一个点都落不到脸上，取色就取空了。
     */
    private fun posterHue(bmp: ImageBitmap): Float? {
        return sampleHue(bmp, 0.8f, 1.0f, 24) ?: sampleHue(bmp, 0.0f, 1.0f, 8)
    }

    /** 在 yFrom 到 yTo 的竖条里采样色相：把竖条一次读进内存，在 64x64 网格上取点；没颜色返回 null。
     * 只取颜色最多的那一家：把通过的像素按色相分 12 档（每档 30 度），取像素最多的那一档，
     * 再把这一档里的所有像素按饱和度加权平均出一个色相——不同颜色的平均会造出海报里没有的颜色，
     * 比如暖肤色和冷阴影平均出紫色，所以只取最多的一家。
     * 整块读不到就退回小块采样（398 的读法，已验证可用），免得一次读失败就整张取空。 */
    private fun sampleHue(bmp: ImageBitmap, yFrom: Float, yTo: Float, minCount: Int): Float? {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 32) return null
        val stripTop = (h * yFrom).toInt()
        val stripH = (h * (yTo - yFrom)).toInt().coerceAtLeast(1)
        val bucketCount = IntArray(12)
        val bucketSx = DoubleArray(12)
        val bucketSy = DoubleArray(12)
        val bucketWsum = DoubleArray(12)
        fun accept(r: Int, g: Int, b: Int) {
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            if (mx < 100 || mn > 235) return
            val sat = if (mx == 0) 0f else (mx - mn).toFloat() / mx
            if (sat < 0.25f) return
            val hue = rgbHue(r, g, b)
            val bucket = ((hue / 30f).toInt()).coerceIn(0, 11)
            val rad = Math.toRadians(hue.toDouble())
            val wt = sat.toDouble()
            bucketCount[bucket]++
            bucketSx[bucket] += Math.cos(rad) * wt
            bucketSy[bucket] += Math.sin(rad) * wt
            bucketWsum[bucket] += wt
        }
        val cols = 64
        val rows = 64
        // 逐行读采样行：旧版整条读进内存（2560x1440 整张 14.7MB 一次分配+拷贝，
        // 底部取不到还要再来一遍整张），12 张轮播预取色时内存/GC 峰值很高。
        // 采样点不变，只读 64 行、复用一行缓冲。
        val rowBuf = IntArray(w)
        var bulkOk = true
        for (gy in 0 until rows) {
            val y = stripTop + ((gy + 0.5f) * stripH / rows).toInt().coerceIn(0, stripH - 1)
            try {
                bmp.readPixels(rowBuf, 0, y, w, 1, 0, w)
            } catch (_: Exception) {
                bulkOk = false
                break
            }
            for (gx in 0 until cols) {
                val x = ((gx + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                val px = rowBuf[x]
                accept((px shr 16) and 0xFF, (px shr 8) and 0xFF, px and 0xFF)
            }
        }
        if (!bulkOk) {
            // 逐行读中途失败时已采的点作废，避免和小块采样重复计数
            bucketCount.fill(0); bucketSx.fill(0.0); bucketSy.fill(0.0); bucketWsum.fill(0.0)
            com.muse.gomepc.player.DebugLog.d("Hue", "整块读失败，退回小块采样 yFrom=$yFrom")
            val patch = 4
            val pbuf = IntArray(patch * patch)
            for (gy in 0 until rows) {
                for (gx in 0 until cols) {
                    val cx = ((gx + 0.5f) * w / cols).toInt().coerceIn(patch / 2, w - patch / 2 - 1)
                    val cy = (stripTop + ((gy + 0.5f) * stripH / rows).toInt()).coerceIn(stripTop + patch / 2, stripTop + stripH - patch / 2 - 1)
                    try {
                        bmp.readPixels(pbuf, cx - patch / 2, cy - patch / 2, patch, patch, 0, patch)
                    } catch (_: Exception) { continue }
                    for (px in pbuf) {
                        accept((px shr 16) and 0xFF, (px shr 8) and 0xFF, px and 0xFF)
                    }
                }
            }
        }
        var best = -1
        var bestCount = 0
        for (i in 0 until 12) {
            if (bucketCount[i] > bestCount) {
                bestCount = bucketCount[i]
                best = i
            }
        }
        if (best < 0 || bestCount < minCount || bucketWsum[best] < 2.0) {
            val ws = if (best >= 0) bucketWsum[best] else 0.0
            com.muse.gomepc.player.DebugLog.d("Hue", "取色空 yFrom=$yFrom 最多档=$best 点数=$bestCount 权重=${"%.1f".format(ws)}")
            return null
        }
        var hue = Math.toDegrees(Math.atan2(bucketSy[best], bucketSx[best])).toFloat()
        if (hue < 0f) hue += 360f
        return hue
    }

    /** RGB → 色相（度，0..360），标准公式。 */
    private fun rgbHue(r: Int, g: Int, b: Int): Float {
        val mx = maxOf(r, g, b)
        val mn = minOf(r, g, b)
        val d = mx - mn
        if (d == 0) return 0f
        val h = if (mx == r) {
            var t = (g - b).toFloat() / d
            if (t < 0) t += 6f
            t
        } else if (mx == g) {
            (b - r).toFloat() / d + 2f
        } else {
            (r - g).toFloat() / d + 4f
        }
        return h * 60f
    }

    /**
     * 解码并在当前（IO）线程强制把像素解出来。
     * SkiaImage.makeFromEncoded 是懒解码：只解析尺寸，真正 JPEG 解码推迟到
     * 首次绘制——那是在 UI 线程。首页几十张海报+轮播 2560 大图首次上屏时
     * 解码全挤在 UI 线程，就是卡死感的主因（限流/磁盘缓存都没堵住它，
     * 因为解码根本不在加载线程发生）。逐条读像素逼它在 IO 线程解完并缓存，
     * UI 线程绘制时只剩贴图。读失败不影响返回位图（退回懒解码）。
     */
    // 物理像素解码：上限=窗口物理宽（逻辑宽×密度，Main 写入；用户屏 1600×2=3200）。
    // 请求 2560 小于物理宽时原样缓存不缩，清晰度不降；超物理宽才在 IO 线程
    // 高质量缩一次到物理宽，绘制不再每帧缩放超大纹理。
    @Volatile var physicalWidthPx: Int = 3200
    // 显示密度（Main 写入，用户屏 200% 缩放=2.0）：卡片档解码上限按显示物理像素算
    @Volatile var displayDensity: Float = 2f
    private val maxDecodeWidth: Int get() = physicalWidthPx.coerceIn(1600, 4096)

    /**
     * 本次请求的解码宽度上限。服务器不理 maxWidth 时会返回原图（paul 卡片请求
     * 400 返回 2160x3840，单张位图 33MB，192MB 内存缓存装几张就淘汰、滚动
     * 反复重解码，2026-12-21 日志实证），所以上限不能只看窗口物理宽，要按
     * 请求档位收：
     * - 卡片档（maxWidth<=400：首页卡 120dp/继续观看 200dp/集缩略图 180dp/
     *   演职 60dp）：上限=请求宽×密度/2 且不低于请求宽。请求宽本就是按
     *   200% 缩放定的（200dp 卡请求 400），密度 2 时上限 400=显示物理像素，
     *   密度更高时等比放大，清晰度不降；密度更低时保持请求宽超采样。
     * - 大图档（800 相册/判定、2560 轮播/详情、320 取色）：上限=请求宽与
     *   窗口物理宽取小，永不比「服务器照请求返回」更糊。
     * - 无 maxWidth：上限=窗口物理宽（同旧行为）。
     * 磁盘仍存原始字节，缩放只发生在解码进内存缓存这一步。
     */
    private fun decodeCapWidth(url: String): Int {
        val mw = maxWidthValueRegex.find(url)?.value?.substringAfter('=')?.toIntOrNull()
            ?: return maxDecodeWidth
        return if (mw <= 400) {
            val scaled = kotlin.math.ceil(mw * maxOf(1f, displayDensity / 2f)).toInt()
            minOf(scaled, maxDecodeWidth)
        } else {
            minOf(mw, maxDecodeWidth)
        }
    }

    private fun decodeForce(bytes: ByteArray, capW: Int): ImageBitmap? {
        val src = try {
            SkiaImage.makeFromEncoded(bytes)
        } catch (_: Exception) { return null }
        // 超上限图在 IO 线程用高质量采样只缩一次，缓存/绘制都用缩放后位图；
        // 缩放失败退回原图，不影响显示。
        val bmp = if (src.width > capW) {
            try {
                val dstH = (src.height.toLong() * capW / src.width).toInt().coerceAtLeast(1)
                val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(capW, dstH)
                surface.canvas.drawImageRect(
                    src,
                    org.jetbrains.skia.Rect.makeWH(src.width.toFloat(), src.height.toFloat()),
                    org.jetbrains.skia.Rect.makeWH(capW.toFloat(), dstH.toFloat()),
                    org.jetbrains.skia.FilterMipmap(
                        org.jetbrains.skia.FilterMode.LINEAR,
                        org.jetbrains.skia.MipmapMode.LINEAR
                    ),
                    null,
                    true
                )
                surface.makeImageSnapshot().toComposeImageBitmap()
            } catch (_: Exception) {
                src.toComposeImageBitmap()
            }
        } else {
            src.toComposeImageBitmap()
        }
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
    private val bannerLandscapeCache = HashMap<String, Boolean>()

    // 判定键去掉 maxWidth：判定用 800 小图、展示用 2560 大图，同一张图判定结果通用
    private fun bannerKey(chain: List<String>): String =
        chain.filter { it.isNotBlank() }.map { hueKey(it) }.distinct().joinToString("\n")

    /** 判定用小图地址：同图 maxWidth 降到 800，只判横竖不用下 2560 大图 */
    private fun bannerCheckUrl(url: String): String =
        if (url.contains("maxWidth=")) url.replace(maxWidthValueRegex, "maxWidth=800") else url

    /** 取色小图地址：320 宽足够采样，取色不再解码/读 2560 大图（paul 卡顿/闪）；
     *  hueKey 去掉 maxWidth，小图取的色与大图共用同一缓存键。 */
    private fun hueSmallUrl(url: String): String =
        if (url.contains("maxWidth=")) url.replace(maxWidthValueRegex, "maxWidth=320")
        else url + (if (url.contains('?')) "&" else "?") + "maxWidth=320"

    /** 取色用位图：大图已缓存就用大图（不另下），没缓存只下 320 小图采样。 */
    private suspend fun loadForHue(url: String): ImageBitmap? =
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
        synchronized(lock) { bannerLandscapeCache[bannerKey(chain)] = result }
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
                // 本次请求的解码上限（卡片档按显示物理像素，见 decodeCapWidth）
                val capW = decodeCapWidth(url)
                // 磁盘缓存命中直接解码，不发请求（重启后轮播大图不用重下）；
                // 文件损坏解不出就删掉，继续走网络
                val diagDiskT0 = System.nanoTime()
                readDisk(url)?.let { diskBytes ->
                    val hashKey = "sha256:${sha256Hex(diskBytes)}"
                    // 哈希复用守卫：已缓存位图宽度够本次上限才复用。卡片档先解出的
                    // 400 宽位图不能拿去当详情 2560 大图（会糊），反之大图复用给
                    // 卡片没问题（内存已花，不再解一份）。
                    getByHash(hashKey)?.takeIf { it.width >= capW }?.let {
                        diagImage(url, diskBytes, it, -1)
                        diagSource("磁盘哈希命中", (System.nanoTime() - diagDiskT0) / 1_000_000)
                        putCached(url, it, hashKey)
                        return@withContext it
                    }
                    val diagDecT0 = System.nanoTime()
                    val bmp = decodeForce(diskBytes, capW)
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
                    // 同磁盘路径的哈希复用守卫：宽度不够本次上限就重新解码大图
                    getByHash(hashKey)?.takeIf { it.width >= capW }?.let {
                        diagImage(url, bytes, it, -1)
                        diagSource("网络哈希命中", (System.nanoTime() - diagNetT0) / 1_000_000)
                        putCached(url, it, hashKey)
                        writeDisk(url, bytes)
                        return@withContext it
                    }
                    val diagDecT0 = System.nanoTime()
                    val bmp = decodeForce(bytes, capW)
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
            cache.clear()
            hashIndex.clear()
            bmpRefs.clear()
            cacheBytes = 0L
            hueCache.clear()
            bgCache.clear()
            bannerLandscapeCache.clear()
            negativeCache.clear()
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
    // 初始值查整条候选链的缓存（不只主 url）：轮播翻页重组时兜底图已缓存就先显示，
    // 不闪占位；横图模式优先已缓存的横图，全是竖图先显示第一张、后台继续找横图
    var bitmap by remember(if (keepPrevious) Unit else url, if (keepPrevious) Unit else fallbackUrl, if (keepPrevious) Unit else fallbackUrls, landscapeOnly) {
        val cachedList = candidates.mapNotNull { EmbyImageLoader.getCached(it) }
        mutableStateOf(
            if (landscapeOnly) cachedList.firstOrNull { it.width >= it.height } ?: cachedList.firstOrNull()
            else cachedList.firstOrNull()
        )
    }
    var failed by remember(url, fallbackUrl, fallbackUrls, landscapeOnly) { mutableStateOf(false) }
    // 请求序号：url 变化时旧加载可能仍在 IO 阻塞读，返回后用序号校验丢弃过期结果
    val loadSeq = remember { java.util.concurrent.atomic.AtomicInteger(0) }

    LaunchedEffect(url, fallbackUrl, fallbackUrls, landscapeOnly) {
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
