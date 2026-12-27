package com.muse.gomepc.ui

import java.awt.Window
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JDialog

/**
 * 播放器面板层级守卫（1.0.556，James 实机：切到其他应用后弹幕设置面板
 * 仍浮在最上层盖住其他窗口）。
 *
 * 根因：PlayerGlassCard/EpisodePanel 设了 isAlwaysOnTop=true，且
 * JDialog(owner as? Frame) 在 owner 是工具栏 JWindow 时铸空为 null，
 * 面板成了无主全局置顶窗口，切应用不降层。
 *
 * 修法：面板改挂主窗口为 owner（z 序随主窗口），去掉 alwaysOnTop；
 * 本守卫监听主窗口与面板自身的失焦/最小化：
 * - 焦点去到本应用其他窗口（opposite 在主窗口 owner 链内）不处理，
 *   避免面板打开抢焦时把自己藏掉；
 * - 焦点去到其他应用（opposite=null）或主窗口最小化：HIDE 模式隐藏
 *   面板、回主窗口时恢复；DISMISS 模式直接关闭（菜单类弹窗）。
 * 返回 detach 函数，面板 dismiss 时调用摘监听。
 */
object PanelWindowGuard {

    enum class Mode { HIDE_RESTORE, DISMISS }

    /** 爬 owner 链到最顶层主窗口 */
    fun topWindow(w: Window): Window {
        var cur = w
        while (true) {
            val p = cur.owner ?: return cur
            cur = p
        }
    }

    private fun isOurs(win: Window?, main: Window): Boolean {
        if (win == null) return false
        var cur: Window? = win
        while (cur != null) {
            if (cur === main) return true
            cur = cur.owner
        }
        return false
    }

    fun attach(dialog: JDialog, main: Window, mode: Mode, onDismiss: () -> Unit): () -> Unit {
        var hiddenByGuard = false

        fun hide() {
            if (!dialog.isDisplayable) return
            if (mode == Mode.DISMISS) {
                onDismiss()
            } else if (dialog.isVisible) {
                hiddenByGuard = true
                dialog.isVisible = false
            }
        }

        fun restore() {
            if (hiddenByGuard && dialog.isDisplayable) {
                hiddenByGuard = false
                dialog.isVisible = true
                dialog.toFront()
            }
        }

        val mainListener = object : WindowAdapter() {
            override fun windowDeactivated(e: WindowEvent) {
                // 焦点转到本应用窗口（面板/工具栏/弹幕）不藏；转到其他应用才藏
                if (!isOurs(e.oppositeWindow, main)) hide()
            }
            override fun windowIconified(e: WindowEvent) = hide()
            override fun windowActivated(e: WindowEvent) = restore()
            override fun windowDeiconified(e: WindowEvent) = restore()
        }
        val dialogListener = object : WindowAdapter() {
            override fun windowDeactivated(e: WindowEvent) {
                // 面板持有焦点时切应用：主窗口早已失焦（打开面板时 opposite=面板被忽略），
                // 靠面板自身失焦兜底
                if (!isOurs(e.oppositeWindow, main)) hide()
            }
        }
        main.addWindowListener(mainListener)
        dialog.addWindowListener(dialogListener)
        return {
            try { main.removeWindowListener(mainListener) } catch (_: Throwable) { }
            try { dialog.removeWindowListener(dialogListener) } catch (_: Throwable) { }
        }
    }
}
