package com.muse.gomepc.ui

import java.awt.*
import java.awt.event.AWTEventListener
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.border.EmptyBorder

/**
 * 磨砂玻璃弹窗：1:1 还原安卓 showFrostedPopup。
 * 参数来自 popup_more_menu.xml / item_more_menu_row.xml / bg_more_popup.xml：
 * - 弹窗宽 210dp，上下 padding 6dp
 * - 背景 #D9FFFFFF（217 透明度），圆角 16dp
 * - 行高 52dp，左右 padding 14dp
 * - "›" 前缀 22sp #B0B0B0，右边距 10dp
 * - 文字 15sp #1A1A1A
 * - 图标 22dp
 * - 分隔线左右边距 14dp，颜色 #FFE5E5EA
 */
class FrostedPopup(
    private val owner: Window,
    private val anchor: Component
) {
    data class Row(
        val label: String,
        val iconName: String? = null,
        val checked: Boolean = false,
        val enabled: Boolean = true,
        val action: () -> Unit = {}
    )

    private var dialog: JDialog? = null
    private var liveSession: LiveGlass.Session? = null
    private var guardDetach: (() -> Unit)? = null

    companion object {
        /** 当前打开的弹窗（退出播放器时统一关闭） */
        @Volatile var current: FrostedPopup? = null
        fun isOpen(): Boolean = current?.dialog?.isShowing == true
        fun dismissCurrent() { try { current?.dismiss() } catch (_: Throwable) { } }
    }

    // dp = px (mdpi baseline)
    private val POPUP_WIDTH = 210
    private val ROW_HEIGHT = 52
    private val ROW_PADDING_H = 14
    private val PREFIX_SIZE = 22
    private val PREFIX_MARGIN = 10
    private val LABEL_SIZE = 15
    private val ICON_SIZE = 22
    private val CONTAINER_PADDING_V = 6
    private val CORNER_RADIUS = 16
    private val DIVIDER_MARGIN_H = 14

    fun show(rows: List<Row>, width: Int = POPUP_WIDTH) {
        // Swing 组件必须在 EDT 上创建/显示；非 EDT 调用时转交 EDT，避免线程竞争
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { show(rows, width) }
            return
        }
        dismiss()

        // owner 挂最顶层主窗口，z 序随主窗口（旧写法铸空成无主窗口）
        val dlg = JDialog(PanelWindowGuard.topWindow(owner) as? Frame, "", false).apply {
            isUndecorated = true
            background = Color(0, 0, 0, 0)
        }

        // 统一 M 玻璃：打开前抓弹窗区域画面降采样模糊作底（同 PlayerGlassCard），
        // 抓不到退回半透明底；上盖 #55FFFFFF 白纱 + 顶部高光 + #AAFFFFFF 描边。
        var backdrop: java.awt.image.BufferedImage? = null
        var acrylic = false
        val content = object : JPanel() {
            init {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = EmptyBorder(CONTAINER_PADDING_V, 0, CONTAINER_PADDING_V, 0)
            }
            override fun paintComponent(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                // 白纱/高光整矩形填充，不按内容圆角 clip：系统模糊层 DWM
                // 小圆角与内容半径 8 两弧之间环带无白纱，四角露深色月牙
                // （James 1.0.563）。整矩形填满，圆角外形由窗口裁剪决定。
                // 命中测试保险：alpha=0 区域点击穿透，整矩形 alpha=1。
                g2.color = Color(255, 255, 255, 1)
                g2.fillRect(0, 0, width, height)
                if (!acrylic) {
                    backdrop?.let {
                        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        g2.drawImage(it, 0, 0, width, height, null)
                    }
                }
                // BlurBehind 只模糊无白纱，白纱本地全覆盖绘制
                g2.color = if (acrylic) Color(255, 255, 255, 0) else if (backdrop != null) Color(255, 255, 255, 165) else Color(255, 255, 255, 0xD9)
                g2.fillRect(0, 0, width, height)
                g2.paint = GradientPaint(
                    0f, 0f, Color(255, 255, 255, 153),
                    0f, height * 0.4f, Color(255, 255, 255, 0)
                )
                g2.fillRect(0, 0, width, height)
                // 描边内缩半线宽全落窗内，外半不再被窗口区域裁掉致白线不均；
                // 外形半径仍 8，描边弧同心（James 1.0.563 四角/底边）
                val strokeShape = java.awt.geom.RoundRectangle2D.Float(
                    0.5f, 0.5f, width - 1f, height - 1f,
                    CORNER_RADIUS - 1f, CORNER_RADIUS - 1f)
                g2.color = Color(255, 255, 255, 170)
                g2.stroke = BasicStroke(1f)
                g2.draw(strokeShape)
                super.paintComponent(g)
            }
        }

        rows.forEachIndexed { index, row ->
            val rowPanel = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                border = EmptyBorder(0, ROW_PADDING_H, 0, ROW_PADDING_H)
                preferredSize = Dimension(width, ROW_HEIGHT)
                maximumSize = Dimension(width, ROW_HEIGHT)
                minimumSize = Dimension(width, ROW_HEIGHT)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                alignmentX = Component.LEFT_ALIGNMENT
            }

            // "›" 前缀：安卓布局写死，每行都有
            val prefix = JLabel("›").apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, PREFIX_SIZE)
                foreground = Color(0x7A, 0x7A, 0x82)
                border = EmptyBorder(0, 0, 0, PREFIX_MARGIN)
            }
            rowPanel.add(prefix)

            // 文字 (weight=1, 居左)
            val textLabel = JLabel(row.label).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, LABEL_SIZE)
                foreground = if (row.enabled) Color(0x1A, 0x1A, 0x1A) else Color(0x6E, 0x6E, 0x76)
            }
            // 用 glue 实现 weight=1 效果
            val textWrapper = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(textLabel, BorderLayout.WEST)
            }
            rowPanel.add(textWrapper)
            rowPanel.add(Box.createHorizontalGlue())

            // 图标/选中勾：安卓用 ic_check vector，图标统一 #8E8E93 tint
            val iconLabel = JLabel().apply {
                preferredSize = Dimension(ICON_SIZE, ICON_SIZE)
                maximumSize = Dimension(ICON_SIZE, ICON_SIZE)
                minimumSize = Dimension(ICON_SIZE, ICON_SIZE)
                val tintColor = Color(0x8E, 0x8E, 0x93)
                try {
                    icon = when {
                        row.checked -> VectorIcon.get("ic_check", ICON_SIZE, tintColor)
                        row.iconName != null -> VectorIcon.get(row.iconName, ICON_SIZE, tintColor)
                        else -> null
                    }
                } catch (_: Exception) { }
                if (icon == null) {
                    isVisible = false
                }
            }
            rowPanel.add(iconLabel)

            // 垂直居中
            rowPanel.add(Box.createVerticalGlue())

            if (row.enabled) {
                // Swing 事件不冒泡：只给 rowPanel 加监听时，点文字/图标/前缀会被子组件截获而无响应。
                // 点击监听加到行及其全部后代组件上，保证点行内任意位置都触发；
                // 悬停监听只挂 rowPanel（子组件间移动不触发 rowPanel 的 exited，避免背景闪烁）。
                val clickListener = object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 1) return
                        dismiss()
                        row.action()
                    }
                }
                fun attachAll(c: Component) {
                    c.addMouseListener(clickListener)
                    if (c is Container) {
                        for (child in c.components) attachAll(child)
                    }
                }
                attachAll(rowPanel)
                rowPanel.addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        rowPanel.background = Color(0, 0, 0, 10)
                        rowPanel.isOpaque = true
                        rowPanel.repaint()
                    }
                    override fun mouseExited(e: MouseEvent) {
                        // 悬停离开时复位背景（只关 opaque 不清背景，下次进入前背景残留）
                        rowPanel.background = Color(0, 0, 0, 0)
                        rowPanel.isOpaque = false
                        rowPanel.repaint()
                    }
                })
            } else {
                rowPanel.cursor = Cursor.getDefaultCursor()
            }

            content.add(rowPanel)

            // 分隔线
            if (index < rows.size - 1) {
                val divider = JSeparator().apply {
                    maximumSize = Dimension(width - DIVIDER_MARGIN_H * 2, 1)
                    preferredSize = Dimension(width - DIVIDER_MARGIN_H * 2, 1)
                    foreground = Color(0xE5, 0xE5, 0xEA)
                }
                val divWrapper = JPanel().apply {
                    isOpaque = false
                    layout = BoxLayout(this, BoxLayout.X_AXIS)
                    border = EmptyBorder(0, DIVIDER_MARGIN_H, 0, DIVIDER_MARGIN_H)
                    add(divider)
                    alignmentX = Component.LEFT_ALIGNMENT
                    maximumSize = Dimension(width, 1)
                }
                content.add(divWrapper)
            }
        }

        dlg.contentPane = content
        dlg.pack()
        dlg.size = Dimension(width, dlg.height)
        dlg.validate()
        // 窗口圆角裁剪：acrylic 整矩形模糊不裁形状底部呈方角
        try {
            dlg.shape = java.awt.geom.RoundRectangle2D.Float(
                0f, 0f, dlg.width.toFloat(), dlg.height.toFloat(),
                CORNER_RADIUS.toFloat(), CORNER_RADIUS.toFloat())
        } catch (_: Throwable) { }

        // 定位：优先锚点上方，上方空间不足时放锚点下方，屏幕钳制（安卓小圆角弹窗的桌面实现）
        // 用锚点所在的屏幕（多屏时不能用默认屏，否则弹窗可能出现在另一台显示器上）
        try {
            val gc = anchor.graphicsConfiguration
                ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
            val bounds = gc.bounds
            val anchorLoc = anchor.locationOnScreen
            var x = (anchorLoc.x + anchor.width - width)
                .coerceIn(bounds.x, (bounds.x + bounds.width - width).coerceAtLeast(bounds.x))
            // 下沿避开底部控制栏（进度行+边距），防压进度条与点击/滚轮被拦截
            var y = anchorLoc.y - dlg.height - 52
            if (y < bounds.y) {
                // 上方放不下：放锚点下方
                y = anchorLoc.y + anchor.height + 8
            }
            // 下沿硬钳制到主窗口底部控制栏上方，不只按屏幕钳制
            val top = PanelWindowGuard.topWindow(owner)
            val topLoc = top.locationOnScreen
            y = y.coerceAtMost(topLoc.y + top.height - 104 - dlg.height)
                .coerceAtLeast(topLoc.y + 8)
            dlg.setLocation(x, y)
            backdrop = PlayerGlassCard.captureBlur(Rectangle(x, y, width, dlg.height))
        } catch (_: Throwable) {
            dlg.setLocationRelativeTo(owner)
        }

        dialog = dlg
        current = this
        // 菜单类弹窗切应用直接关，不恢复
        guardDetach = PanelWindowGuard.attach(dlg, PanelWindowGuard.topWindow(owner), PanelWindowGuard.Mode.DISMISS) { dismiss() }
        // 点外消失（AWTEventListener 全局监听按下）
        val listener = AWTEventListener { e ->
            if (e is MouseEvent && e.id == MouseEvent.MOUSE_PRESSED) {
                val ev = e
                val d = dialog
                SwingUtilities.invokeLater {
                    try {
                        if (d != null && !d.bounds.contains(ev.locationOnScreen)) {
                            dismiss()
                        }
                    } catch (_: Throwable) { }
                }
            }
        }
        outsideListener = listener
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)
        dlg.isVisible = true
        dlg.toFront()
        // 实时模糊优先 DWM acrylic，失败回退抓帧活模糊
        acrylic = WinAcrylic.apply(dlg, 0x55FFFFFF.toInt(), CORNER_RADIUS / 2)
        WinAcrylic.roundCorners(dlg, CORNER_RADIUS / 2)
        if (acrylic) content.repaint()
        liveSession = if (acrylic) null else LiveGlass.start({ dlg.bounds }) { img ->
            if (dialog === dlg && dlg.isVisible) {
                backdrop = img
                content.repaint()
            }
        }
    }

    private var outsideListener: AWTEventListener? = null

    fun dismiss() {
        if (current === this) current = null
        try { guardDetach?.invoke() } catch (_: Throwable) { }
        guardDetach = null
        try { liveSession?.stop() } catch (_: Throwable) { }
        liveSession = null
        try {
            outsideListener?.let { Toolkit.getDefaultToolkit().removeAWTEventListener(it) }
            outsideListener = null
        } catch (_: Throwable) { }
        try { dialog?.isVisible = false } catch (_: Throwable) { }
        try { dialog?.dispose() } catch (_: Throwable) { }
        dialog = null
    }
}
