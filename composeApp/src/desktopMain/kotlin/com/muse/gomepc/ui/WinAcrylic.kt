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
}
