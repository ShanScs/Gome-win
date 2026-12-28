package com.muse.gomepc.ui

import com.muse.gomepc.player.DebugLog
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure

/**
 * Windows 合成器实时模糊：面板窗口背后的内容（含 mpv 视频原生表面）
 * 由系统合成器实时模糊，面板在主窗口外独立窗口也能真毛玻璃跟随视频，
 * 不靠抓帧。视频是原生 HWND 表面、不在 Compose 场景里，主窗口 Haze
 * 模糊不到视频。失败/非 Windows 返回 false，调用方回退 LiveGlass 抓帧。
 *
 * 路线（1.0.563）：SetWindowCompositionAttribute + WCA_ACCENT_POLICY，
 * accentState=ACCENT_ENABLE_BLURBEHIND(3) 纯模糊。系统只模糊、不叠色层；
 * 白纱由三面板 paint 全覆盖贴边绘制（shape 贴窗口边、与内容半径一致），
 * 四角没有系统层与内容之间的环带。
 *
 * 两条弃用路线，不要走回头路：
 * - ACCENT_ENABLE_ACRYLICBLURBEHIND(4，1.0.555~560)：系统整矩形白纱层，
 *   SetWindowRgn 裁不住、DWM 系统圆角固定约 8px，与内容半径 16 之间
 *   永远有白色月牙环带，三版裁剪微调（内缩对齐/半径+2/DWM 圆角）治不好。
 * - DwmEnableBlurBehindWindow(1.0.562)：微软官方文档明说 "Beginning with
 *   Windows 8, calling this function doesn't result in the blur effect"
 *   （learn.microsoft.com DwmEnableBlurBehindWindow）。它返回 S_OK、日志
 *   ok=true，但 Win8+ 实机没有模糊，只有本地白纱压在锐利视频上。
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
    // 纯模糊、无系统色层。不要用 4(ACRYLICBLURBEHIND)：整矩形白纱环带
    // 四角白色月牙，见类注释。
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
     * 给已显示的窗口开合成器实时纯模糊。tintArgb 不再传给系统（系统不叠
     * 白纱），保留参数只为三面板调用点不变；白纱由面板 paint 本地全覆盖
     * 绘制。radiusPx 为内容圆角半径，只记日志核对，模糊本身由 roundCorners
     * 的窗口区域裁剪。成功返回 true。
     */
    fun apply(window: java.awt.Window, tintArgb: Int, radiusPx: Int = 16): Boolean {
        val ok = applyAccentBlurBehind(window, tintArgb, radiusPx)
        if (ok) {
            // 入场滑入动画后复apply，防 show/resize 重置 accent policy
            try {
                javax.swing.Timer(360) {
                    if (window.isShowing) applyAccentBlurBehind(window, tintArgb, radiusPx)
                }.apply { isRepeats = false; start() }
            } catch (_: Throwable) { }
        }
        return ok
    }

    private fun applyAccentBlurBehind(window: java.awt.Window, tintArgb: Int, radiusPx: Int): Boolean {
        val u = user32 ?: return false
        return try {
            val hwnd = Native.getWindowPointer(window) ?: return false
            // accentFlags=0：不画系统边框（边框位 0x20/0x40/0x80/0x100
            // 全关）；gradientColor=0：不给系统任何色层，纯模糊。白纱只
            // 由面板 paint 本地绘制，避免系统层与内容圆角之间再出环带。
            val accent = AccentPolicy().apply {
                accentState = ACCENT_ENABLE_ACRYLICBLURBEHIND
                accentFlags = 0
                gradientColor = run {
                    val a = (tintArgb ushr 24) and 0xFF
                    val r = (tintArgb ushr 16) and 0xFF
                    val g = (tintArgb ushr 8) and 0xFF
                    val b = tintArgb and 0xFF
                    (a shl 24) or (b shl 16) or (g shl 8) or r
                }
                animationId = 0
                write()
            }
            val data = WindowCompositionAttributeData().apply {
                attribute = WCA_ACCENT_POLICY
                this.data = accent.pointer
                sizeOfData = accent.size()
                write()
            }
            val ok = u.SetWindowCompositionAttribute(hwnd, data)
            DebugLog.d("UI", "WinAcrylic acrylicBlurBehind ok=$ok state=$ACCENT_ENABLE_ACRYLICBLURBEHIND flags=0 tint=${Integer.toHexString(tintArgb)} r=$radiusPx bounds=${window.width}x${window.height}")
            ok
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic acrylicBlurBehind 失败: ${t.message}")
            false
        }
    }

    /** 关 DWM 窗口阴影（小悬浮按钮用）：acrylic 窗口默认带 DWM 投影，
     *  52x32 小按钮右下偏移暗影呈双层背板（1.0.573 实机片头右下双层影）。
     *  DWMWA_NCRENDERING_POLICY=2 设 DWMNCRP_DISABLED=1。 */
    fun disableShadow(window: java.awt.Window) {
        try {
            val hwnd = Native.getWindowPointer(window) ?: return
            val ok = dwmapi?.DwmSetWindowAttribute(
                hwnd, 2, com.sun.jna.ptr.IntByReference(1), 4) == 0
            DebugLog.d("UI", "WinAcrylic disableShadow ok=$ok bounds=${window.width}x${window.height}")
        } catch (t: Throwable) {
            DebugLog.d("UI", "WinAcrylic disableShadow 失败: ${t.message}")
        }
    }

    /**
     * 系统级圆角裁剪。AWT Window.shape 裁不住合成器背景层（1.0.556 实机
     * 仍方角）。改 DWM 窗口圆角偏好（Win11 DWMWA_WINDOW_CORNER_PREFERENCE=33，
     * DWMWCP_ROUND=2）+ SetWindowRgn 圆角区域双保险，须在窗口显示后调用。
     * 半径与三面板内容 shape 一致，不改（PlayerGlassCard/EpisodePanel 16、
     * FrostedPopup 8）。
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
        // 披锋根因（James 1.0.565）：三层裁剪叠加——AWT shape、SetWindowRgn
        // 都是 GDI 硬边二值区域（无抗锯齿，弧边像素要么全有要么全无），
        // 再叠 DWM 圆角的抗锯齿边，硬边把弧切出毛刺。半径统一 8 后
        // DWM 系统圆角与内容弧重合，只留 DWM 一层裁剪（合成器抗锯齿），
        // 清掉 shape 与区域；DWM 不可用（Win10 等）才回退硬边区域。
        val u = user32
        val hwnd = try { Native.getWindowPointer(window) } catch (_: Throwable) { null }
        var dwmOk = false
        if (hwnd != null) {
            try {
                dwmapi?.let { d ->
                    val v = com.sun.jna.ptr.IntByReference(2)
                    dwmOk = d.DwmSetWindowAttribute(hwnd, 33, v, 4) == 0
                    d.DwmSetWindowAttribute(hwnd, 34, com.sun.jna.ptr.IntByReference(0xFFFFFFFE.toInt()), 4)
                }
            } catch (t: Throwable) {
                DebugLog.d("UI", "WinAcrylic roundCorners dwm 失败: ${t.message}")
            }
        }
        val scale = try {
            window.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
        } catch (_: Throwable) { 1.0 }
        val pw = kotlin.math.round(window.width * scale).toInt()
        val ph = kotlin.math.round(window.height * scale).toInt()
        var rgnOk = false
        if (dwmOk) {
            // DWM 单层裁剪：清硬边 shape/区域，弧边只剩合成器抗锯齿
            try { window.shape = null } catch (_: Throwable) { }
            if (u != null && hwnd != null) {
                try { u.SetWindowRgn(hwnd, null, true) } catch (_: Throwable) { }
            }
        } else {
            try {
                window.shape = java.awt.geom.RoundRectangle2D.Float(
                    0f, 0f, window.width.toFloat(), window.height.toFloat(),
                    radiusPx * 2f, radiusPx * 2f)
            } catch (_: Throwable) { }
            if (u != null && hwnd != null) {
                try {
                    val g = gdi32
                    if (g != null) {
                        val pr = kotlin.math.round(radiusPx * scale).toInt()
                        val hrgn = g.CreateRoundRectRgn(0, 0, pw + 1, ph + 1, pr * 2, pr * 2)
                        if (hrgn != null) {
                            rgnOk = u.SetWindowRgn(hwnd, hrgn, true) != 0
                            if (!rgnOk) try { g.DeleteObject(hrgn) } catch (_: Throwable) { }
                        }
                    }
                } catch (t: Throwable) {
                    DebugLog.d("UI", "WinAcrylic roundCorners rgn 失败: ${t.message}")
                }
            }
        }
        DebugLog.d("UI", "WinAcrylic roundCorners rgn=$rgnOk dwm=$dwmOk r=$radiusPx scale=$scale " +
            "bounds=${window.x},${window.y} ${window.width}x${window.height} phys=${pw}x$ph")
    }
}
