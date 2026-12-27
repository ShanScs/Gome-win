package com.muse.gomepc.ui

import com.muse.gomepc.player.DebugLog
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure

/**
 * Windows DWM acrylic 实时模糊：面板窗口背后的内容（含 mpv 视频原生表面）
 * 由系统合成器实时模糊，面板在主窗口外独立窗口也能真毛玻璃跟随视频，
 * 不靠抓帧。视频是原生 HWND 表面、不在 Compose 场景里，主窗口 Haze
 * 模糊不到视频；acrylic 是同等观感的实时方案（James：实时模糊没做出来）。
 * 失败/非 Windows 返回 false，调用方回退抓帧模糊。
 */
object WinAcrylic {

    private interface User32 : Library {
        fun SetWindowCompositionAttribute(hwnd: Pointer, data: WindowCompositionAttributeData): Boolean
        fun SetWindowRgn(hwnd: Pointer, hrgn: Pointer?, redraw: Boolean): Int
    }

    // CreateRoundRectRgn 在 gdi32 不在 user32：1.0.557 挂错 DLL，JNA 查找
    // 函数直接抛错，且抛错点在 DWM 圆角代码之前，DWM 那条根本没执行到，
    // 双保险一条都没生效（James 日志实锤 roundCorners 失败找不到程序）。
    private interface Gdi32 : Library {
        fun CreateRoundRectRgn(x1: Int, y1: Int, x2: Int, y2: Int, w: Int, h: Int): Pointer?
        fun DeleteObject(obj: Pointer): Boolean
    }

    private interface Dwmapi : Library {
        fun DwmSetWindowAttribute(hwnd: Pointer, attr: Int, value: com.sun.jna.ptr.IntByReference, size: Int): Int
    }

    @Structure.FieldOrder("attribute", "data", "sizeOfData")
    class WindowCompositionAttributeData : Structure() {
        @JvmField var attribute: Int = 0
        @JvmField var data: Pointer? = null
        @JvmField var sizeOfData: Int = 0
    }

    @Structure.FieldOrder("accentState", "accentFlags", "gradientColor", "animationId")
    class AccentPolicy : Structure() {
        @JvmField var accentState: Int = 0
        @JvmField var accentFlags: Int = 0
        @JvmField var gradientColor: Int = 0
        @JvmField var animationId: Int = 0
    }

    private val dwmapi: Dwmapi? by lazy {
        try {
            if (System.getProperty("os.name", "").lowercase().contains("win")) {
                Native.load("dwmapi", Dwmapi::class.java)
            } else null
        } catch (t: Throwable) { null }
    }

    private const val WCA_ACCENT_POLICY = 19
    private const val ACCENT_ENABLE_ACRYLICBLURBEHIND = 4

    private val user32: User32? by lazy {
        try {
            if (System.getProperty("os.name", "").lowercase().contains("win")) {
                Native.load("user32", User32::class.java)
            } else null
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic user32 加载失败: ${t.message}")
            null
        }
    }

    private val gdi32: Gdi32? by lazy {
        try {
            if (System.getProperty("os.name", "").lowercase().contains("win")) {
                Native.load("gdi32", Gdi32::class.java)
            } else null
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic gdi32 加载失败: ${t.message}")
            null
        }
    }

    /**
     * 给已显示的窗口开 acrylic 模糊。tintArgb 为白纱色（AARRGGBB），
     * 系统按 ABGR 解释 gradientColor。成功返回 true。
     */
    fun apply(window: java.awt.Window, tintArgb: Int): Boolean {
        val u = user32 ?: return false
        return try {
            val hwnd = Native.getWindowPointer(window) ?: return false
            val a = (tintArgb ushr 24) and 0xFF
            val r = (tintArgb ushr 16) and 0xFF
            val g = (tintArgb ushr 8) and 0xFF
            val b = tintArgb and 0xFF
            val policy = AccentPolicy().apply {
                accentState = ACCENT_ENABLE_ACRYLICBLURBEHIND
                accentFlags = 0
                gradientColor = (a shl 24) or (b shl 16) or (g shl 8) or r
                animationId = 0
                write()
            }
            val data = WindowCompositionAttributeData().apply {
                attribute = WCA_ACCENT_POLICY
                this.data = policy.pointer
                sizeOfData = policy.size()
                write()
            }
            val ok = u.SetWindowCompositionAttribute(hwnd, data)
            DebugLog.d("UI", "WinAcrylic apply ok=$ok tint=${Integer.toHexString(tintArgb)}")
            ok
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic apply 失败: ${t.message}")
            false
        }
    }

    /**
     * 系统级圆角裁剪。AWT Window.shape 对 DWM acrylic 无效：acrylic 是
     * 合成器整矩形模糊，shape/paint 圆角都裁不住（1.0.556 实机仍方角）。
     * 改 DWM 窗口圆角偏好（Win11 DWMWA_WINDOW_CORNER_PREFERENCE=33，
     * DWMWCP_ROUND=2）+ SetWindowRgn 圆角区域双保险，须在窗口显示后调用。
     */
    fun roundCorners(window: java.awt.Window, radiusPx: Int) {
        applyRoundCorners(window, radiusPx)
        // 入场滑入动画（240ms）期间窗口在移动，显示后立刻设的区域可能被
        // 后续 show/resize 重置；动画结束后复apply 一次兜底。
        try {
            javax.swing.Timer(360) {
                if (window.isShowing) applyRoundCorners(window, radiusPx)
            }.apply { isRepeats = false; start() }
        } catch (_: Throwable) { }
    }

    private fun applyRoundCorners(window: java.awt.Window, radiusPx: Int) {
        // 裁剪区域与面板内容 shape 严格对齐：三面板 paint 的内容 shape
        // 都是内缩 1 逻辑像素、弧直径 radiusPx*2（PlayerGlassCard/
        // EpisodePanel 32、FrostedPopup 16）。旧裁剪贴窗口外沿（0,0），
        // 内容 shape 与窗口边之间留 1px 环带，环带内只有 acrylic 白纱
        // 没有内容高光/描边，角部环带最宽呈白色月牙（James 实机截图）。
        // AWT shape 先设（非 Windows/回退路径靠它），同样内缩 1。
        // 裁剪半径比内容半径大 2px：严格对齐时内容 shape 抗锯齿边缘的
        // 半透明像素压在 acrylic 白纱上，四角仍露白色残留（1.0.559
        // 字幕面板底部两角实机截图）。半径加大使角部弧线内移吃掉环带，
        // 直边不受影响。
        val clipRadiusPx = radiusPx + 2
        try {
            window.shape = java.awt.geom.RoundRectangle2D.Float(
                1f, 1f, (window.width - 2).toFloat(), (window.height - 2).toFloat(),
                clipRadiusPx * 2f, clipRadiusPx * 2f)
        } catch (_: Throwable) { }
        val u = user32 ?: return
        val hwnd = try { Native.getWindowPointer(window) } catch (_: Throwable) { null } ?: return
        // SetWindowRgn 坐标是物理像素，AWT 尺寸是逻辑像素，DPI 缩放下
        // 必须乘 defaultTransform，否则区域比窗口小、裁掉右/下边。
        val scale = try {
            window.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
        } catch (_: Throwable) { 1.0 }
        val pw = kotlin.math.round(window.width * scale).toInt()
        val ph = kotlin.math.round(window.height * scale).toInt()
        val pr = kotlin.math.round(clipRadiusPx * scale).toInt()
        // 内缩 1 逻辑像素与内容 shape 对齐（物理像素 inset=scale）
        val inset = kotlin.math.round(scale).toInt().coerceAtLeast(1)
        // rgn 与 dwm 各自独立 try：一条抛错不能拖死另一条（1.0.557 教训）
        var rgnOk = false
        try {
            val g = gdi32
            if (g != null) {
                val hrgn = g.CreateRoundRectRgn(
                    inset, inset, pw - inset + 1, ph - inset + 1, pr * 2, pr * 2)
                if (hrgn != null) {
                    rgnOk = u.SetWindowRgn(hwnd, hrgn, true) != 0
                    // SetWindowRgn 成功后区域归系统所有，不能 DeleteObject；
                    // 失败才自己删。
                    if (!rgnOk) try { g.DeleteObject(hrgn) } catch (_: Throwable) { }
                }
            }
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic roundCorners rgn 失败: ${t.message}")
        }
        var dwmOk = false
        try {
            dwmapi?.let { d ->
                // DWMWCP_ROUND=2：acrylic 是合成器背景层，SetWindowRgn
                // 裁得住窗口内容、裁不住 acrylic 方底（1.0.559 关掉系统
                // 圆角后实机面板后仍露一层方底，日志 rgn=true dwm=true
                // bounds 265x720 phys 530x1440 区域尺寸无误）。必须让
                // DWM 按圆角裁背景层，SetWindowRgn 再按内容半径+2 收角。
                val v = com.sun.jna.ptr.IntByReference(2)
                dwmOk = d.DwmSetWindowAttribute(hwnd, 33, v, 4) == 0
            }
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic roundCorners dwm 失败: ${t.message}")
        }
        DebugLog.d("UI", "WinAcrylic roundCorners rgn=$rgnOk dwm=$dwmOk r=$radiusPx scale=$scale " +
            "bounds=${window.x},${window.y} ${window.width}x${window.height} phys=${pw}x$ph")
    }
}
