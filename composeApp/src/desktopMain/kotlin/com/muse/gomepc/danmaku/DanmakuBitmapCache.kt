package com.muse.gomepc.danmaku

import java.awt.Color
import java.awt.Font
import java.awt.FontMetrics
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService

/**
 * 弹幕位图缓存：整条弹幕（文字 + 描边 + 颜色 + 小黄脸图片表情 + Unicode emoji）
 * 在后台单线程光栅化为 BufferedImage，绘制侧只取现成位图。
 *
 * AWT 覆盖层直接 blit 位图；GPU 弹幕层把同一位图上传为 D3D11 纹理画四边形。
 * 两条路径共用同一套度量与光栅化，表情/描边/颜色完全一致，不会漂移。
 *
 * 渲染参数（字号/透明度/描边半径/设备缩放）变化时 configure() 清缓存并递增代次，
 * 在途光栅化结果按代次丢弃。close() 后可再次 request（执行器按需重建），
 * 供 AWT 面板 pause/resume 复用。
 */
class DanmakuBitmapCache {

    data class Entry(val image: BufferedImage, val textWidth: Float)

    // LRU（accessOrder），超限只淘汰最久未用。
    private val cache = object : LinkedHashMap<String, Entry>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean {
            return size > 500
        }
    }
    private val pending = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var generation = 0

    private var cfgFontSize = -1
    private var cfgAlpha = -1
    private var cfgStrokeRadius = -1
    private var cfgScale = -1f

    private val executorLock = Any()
    private var executor: ExecutorService? = null

    // 后台光栅线程自己的字体/度量，只在光栅线程内访问。
    private var rasterFontSize = -1
    private var rasterFont: Font? = null
    private var rasterFontMetrics: FontMetrics? = null

    // 诊断：本缓存第一条带颜色弹幕完成光栅化时记一行（排查颜色不显示用）。
    @Volatile private var loggedColorRaster = false

    /** 缓存键：同一文本不同颜色是不同的图，必须分开缓存。 */
    fun key(text: String, color: Int): String = color.toString() + "\u0001" + text

    /**
     * 声明当前渲染参数。参数与上次不同则清缓存（旧参数位图全部失效）并返回 true，
     * 调用方（GPU 纹理缓存）据此同步失效自己的纹理。
     */
    fun configure(fontSize: Int, alphaInt: Int, strokeRadius: Int, devScale: Float): Boolean {
        if (fontSize == cfgFontSize && alphaInt == cfgAlpha &&
            strokeRadius == cfgStrokeRadius && devScale == cfgScale
        ) return false
        synchronized(cache) { cache.clear() }
        pending.clear()
        generation++
        cfgFontSize = fontSize
        cfgAlpha = alphaInt
        cfgStrokeRadius = strokeRadius
        cfgScale = devScale
        return true
    }

    /** 取已光栅化位图（未就绪返回 null，调用方应 request 后本帧跳过）。 */
    fun get(key: String): Entry? = synchronized(cache) { cache[key] }

    /**
     * 请求后台光栅化（去重）。参数须与最近一次 configure 一致；
     * 代次变化后完成的结果会被丢弃。
     */
    fun request(text: String, color: Int, fontSize: Int, alphaInt: Int, strokeRadius: Int, devScale: Float) {
        val key = key(text, color)
        if (synchronized(cache) { cache.containsKey(key) }) return
        if (!pending.add(key)) return
        if (pending.size > 300) {
            pending.remove(key)
            return
        }
        val gen = generation
        try {
            ensureExecutor().execute {
                try {
                    val entry = rasterize(text, color, fontSize, alphaInt, strokeRadius, devScale)
                    if (entry != null && gen == generation) {
                        synchronized(cache) { cache.put(key, entry) }
                    }
                } catch (_: Throwable) {
                } finally {
                    pending.remove(key)
                }
            }
        } catch (_: Throwable) {
            pending.remove(key)
        }
    }

    /** 停光栅线程并失效在途结果；之后 request 会重建执行器。 */
    fun close() {
        generation++
        pending.clear()
        synchronized(executorLock) {
            try { executor?.shutdownNow() } catch (_: Throwable) { }
            executor = null
        }
    }

    private fun ensureExecutor(): ExecutorService = synchronized(executorLock) {
        var ex = executor
        if (ex == null || ex.isShutdown) {
            ex = Executors.newSingleThreadExecutor { r ->
                Thread(r, "DanmakuRasterizer").apply { isDaemon = true }
            }
            executor = ex
        }
        ex
    }

    /**
     * 光栅化一条弹幕到位图（描边多遍 + 正文 + 表情贴图）。
     * 只在后台光栅线程调用。位图含 4px 内衬，按 devScale 渲染（设备像素 1:1）。
     */
    private fun rasterize(
        text: String, color: Int, fontSize: Int, alphaInt: Int, strokeRadius: Int, devScale: Float
    ): Entry? {
        if (rasterFontSize != fontSize || rasterFont == null) {
            rasterFont = try {
                Font("Noto Sans CJK SC", Font.BOLD, fontSize)
            } catch (_: Throwable) {
                Font("SansSerif", Font.BOLD, fontSize)
            }
            val scratch = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
            val sg = scratch.createGraphics()
            sg.font = rasterFont
            rasterFontMetrics = sg.fontMetrics
            sg.dispose()
            rasterFontSize = fontSize
        }
        val baseFont = rasterFont ?: return null
        val fm0 = rasterFontMetrics ?: return null
        // 分段：命中的 B 站表情标记画成图片，其余按文字、取弹幕自带颜色。
        val segs = DanmakuEmotes.split(text)
        val segWidths = FloatArray(segs.size)
        var totalW = 0f
        for (i in segs.indices) {
            val wpx = when (val s = segs[i]) {
                is DanmakuEmotes.Seg.Txt -> fm0.stringWidth(s.s).toFloat()
                is DanmakuEmotes.Seg.Emo -> DanmakuEmotes.boxPx(fm0)
            }
            segWidths[i] = wpx
            totalW += wpx
        }
        val tw = totalW.toInt().coerceAtLeast(1)
        val th = fm0.height.coerceAtLeast(1)
        val bi = BufferedImage(
            kotlin.math.ceil((tw + 8) * devScale).toInt().coerceAtLeast(1),
            kotlin.math.ceil((th + 8) * devScale).toInt().coerceAtLeast(1),
            BufferedImage.TYPE_INT_ARGB
        )
        val ig = bi.createGraphics()
        ig.scale(devScale.toDouble(), devScale.toDouble())
        ig.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        ig.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        ig.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        ig.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        ig.font = baseFont
        val ifm = ig.fontMetrics
        val bx = 4
        val by = ifm.ascent + 4
        if (strokeRadius > 0) {
            // 描边只描文字段（表情图自带轮廓，不描边）
            ig.color = Color(0, 0, 0, 230)
            var sx = bx.toFloat()
            for (i in segs.indices) {
                val s = segs[i]
                if (s is DanmakuEmotes.Seg.Txt) {
                    for (ox in -strokeRadius..strokeRadius) {
                        for (oy in -strokeRadius..strokeRadius) {
                            if (ox == 0 && oy == 0) continue
                            if (ox * ox + oy * oy > strokeRadius * strokeRadius + strokeRadius) continue
                            ig.drawString(s.s, sx + ox, (by + oy).toFloat())
                        }
                    }
                }
                sx += segWidths[i]
            }
        }
        // 正文：文字段用弹幕自带颜色，表情段贴图；取不到图时回退画原标记文字，不丢内容。
        ig.color = Color((color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF, alphaInt)
        var cx = bx.toFloat()
        for (i in segs.indices) {
            when (val s = segs[i]) {
                is DanmakuEmotes.Seg.Txt -> ig.drawString(s.s, cx, by.toFloat())
                is DanmakuEmotes.Seg.Emo -> {
                    val img = DanmakuEmotes.imageFor(s.url)
                    if (img != null) {
                        val box = DanmakuEmotes.boxPx(fm0).toInt().coerceAtLeast(1)
                        ig.drawImage(img, cx.toInt(), by - ifm.ascent, box, box, null)
                    } else {
                        ig.drawString(s.shown, cx, by.toFloat())
                    }
                }
            }
            cx += segWidths[i]
        }
        ig.dispose()
        if (color != 0xFFFFFF && !loggedColorRaster) {
            loggedColorRaster = true
            com.muse.gomepc.player.DebugLog.d(
                "Danmaku",
                "已绘制带颜色弹幕：颜色=#${Integer.toHexString(color)} 文本=${text.take(24)}"
            )
        }
        return Entry(bi, tw.toFloat())
    }

    companion object {
        /** 当前描边半径（strokePx → 光栅化半径，上限 4px 防性能爆炸）。 */
        fun strokeRadiusOf(strokePx: Float): Int =
            if (strokePx <= 0f) 0
            else kotlin.math.ceil(strokePx.toDouble()).toInt().coerceIn(1, 4)
    }
}
