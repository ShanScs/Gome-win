package com.muse.gomepc.ui

import java.awt.*
import java.awt.event.AWTEventListener
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.*
import javax.swing.border.EmptyBorder

/**
 * 播放器磨砂玻璃卡片（Swing 版）：靠左、顶栏下方叠在播放器画面上。
 * 工具栏是独立透明 JWindow、mpv 画面在主窗口，Compose overlay 盖不住，
 * 故用 undecorated 透明 JDialog 自绘玻璃表面（半透明 tint + 顶部高光 + 描边）。
 * 打开前用 Robot 抓卡片区域画面降采样模糊作底（抓到黑帧/失败则只用 tint，
 * 透明窗口本身透出视频）；抓图是打开瞬间一帧，不随视频实时更新。
 */
object PlayerGlassCard {
    data class Row(
        val label: String,
        val checked: Boolean = false,
        val enabled: Boolean = true,
        val action: () -> Unit = {}
    )

    private var dialog: JDialog? = null
    private var outsideListener: AWTEventListener? = null
    private var slideTimer: Timer? = null

    val dark: Boolean get() = GomeTheme.glassDark
    fun textColor(): Color = if (dark) Color(0xF5, 0xF7, 0xFA) else Color(0x1A, 0x1A, 0x1A)
    fun subColor(): Color = if (dark) Color(0x99, 0x99, 0x99) else Color(0x8E, 0x8E, 0x93)
    fun accentColor(): Color = if (dark) Color(0x38, 0xBD, 0xF8) else Color(0x2F, 0x6F, 0xED)

    fun dismiss() {
        try { slideTimer?.stop() } catch (_: Exception) { }
        slideTimer = null
        try {
            outsideListener?.let { Toolkit.getDefaultToolkit().removeAWTEventListener(it) }
            outsideListener = null
        } catch (_: Exception) { }
        try { dialog?.isVisible = false } catch (_: Exception) { }
        try { dialog?.dispose() } catch (_: Exception) { }
        dialog = null
    }

    /** 行列表卡片（音频/字幕/投屏/菜单同款） */
    fun showRows(owner: Window, title: String, rows: List<Row>, width: Int = 520) {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        rows.forEachIndexed { index, row ->
            val rowPanel = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = EmptyBorder(0, 20, 0, 20)
                preferredSize = Dimension(width, 64)
                maximumSize = Dimension(Int.MAX_VALUE, 64)
                alignmentX = Component.LEFT_ALIGNMENT
                cursor = Cursor.getPredefinedCursor(
                    if (row.enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR
                )
            }
            val label = JLabel(row.label).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 22)
                foreground = if (row.enabled) textColor() else subColor()
            }
            rowPanel.add(label, BorderLayout.WEST)
            if (row.checked) {
                val check = JLabel("✓").apply {
                    font = Font(Font.SANS_SERIF, Font.BOLD, 24)
                    foreground = accentColor()
                }
                rowPanel.add(check, BorderLayout.EAST)
            }
            if (row.enabled) {
                val click = object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        dismiss()
                        row.action()
                    }
                }
                fun attachAll(c: Component) {
                    c.addMouseListener(click)
                    if (c is Container) c.components.forEach { attachAll(it) }
                }
                attachAll(rowPanel)
                rowPanel.addMouseListener(object : MouseAdapter() {
                    override fun mouseEntered(e: MouseEvent) {
                        rowPanel.background = if (dark) Color(255, 255, 255, 18) else Color(0, 0, 0, 10)
                        rowPanel.isOpaque = true
                        rowPanel.repaint()
                    }
                    override fun mouseExited(e: MouseEvent) {
                        rowPanel.isOpaque = false
                        rowPanel.repaint()
                    }
                })
            }
            panel.add(rowPanel)
            if (index < rows.size - 1) {
                val divider = JPanel().apply {
                    isOpaque = true
                    background = if (dark) Color(255, 255, 255, 30) else Color(0, 0, 0, 18)
                    preferredSize = Dimension(width - 40, 1)
                    maximumSize = Dimension(Int.MAX_VALUE, 1)
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                val wrap = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = EmptyBorder(0, 20, 0, 20)
                    alignmentX = Component.LEFT_ALIGNMENT
                    add(divider, BorderLayout.CENTER)
                }
                panel.add(wrap)
            }
        }
        show(owner, title, panel, width)
    }

    /** 自定义内容卡片（弹幕设置步进器/输入框/视频信息） */
    fun show(owner: Window, title: String, content: JComponent, width: Int = 560) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { show(owner, title, content, width) }
            return
        }
        dismiss()
        val ownerLoc = try { owner.locationOnScreen } catch (_: Exception) { Point(0, 0) }
        val cardW = width.coerceAtMost((owner.width - 64).coerceAtLeast(320))
        // 先按内容算高度（上限窗口高减顶栏边距，超出滚动）
        val titleBarH = 72
        val prefH = content.preferredSize.height + titleBarH + 24
        val maxH = (owner.height - 180).coerceAtLeast(240)
        val cardH = prefH.coerceIn(160, maxH)
        val targetX = ownerLoc.x + 32
        val targetY = ownerLoc.y + 144

        // 打开前抓卡片区域画面做模糊底（失败/黑帧退回纯 tint）
        val backdrop = captureBlur(Rectangle(targetX, targetY, cardW, cardH))

        val dlg = JDialog(owner as? Frame, "", false).apply {
            isUndecorated = true
            background = Color(0, 0, 0, 0)
            isAlwaysOnTop = true
        }
        val root = object : JPanel(BorderLayout()) {
            init { isOpaque = false }
            override fun paintComponent(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val shape = java.awt.geom.RoundRectangle2D.Float(
                    1f, 1f, (width - 2).toFloat(), (height - 2).toFloat(), 40f, 40f
                )
                val oldClip = g2.clip
                g2.clip(shape)
                if (backdrop != null) {
                    g2.drawImage(backdrop, 0, 0, width, height, null)
                }
                // tint
                g2.color = if (dark) Color(24, 30, 38, 150) else Color(255, 255, 255, 165)
                g2.fill(shape)
                // 顶部高光
                val grad = GradientPaint(
                    0f, 0f, if (dark) Color(255, 255, 255, 36) else Color(255, 255, 255, 110),
                    0f, height * 0.4f, Color(255, 255, 255, 0)
                )
                g2.paint = grad
                g2.fill(shape)
                g2.clip = oldClip
                // 描边
                g2.color = if (dark) Color(255, 255, 255, 60) else Color(255, 255, 255, 170)
                g2.stroke = BasicStroke(1.5f)
                g2.draw(shape)
                super.paintComponent(g)
            }
        }
        // 标题行 + 关闭
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = EmptyBorder(18, 24, 6, 16)
            preferredSize = Dimension(cardW, titleBarH)
        }
        header.add(JLabel(title).apply {
            font = Font(Font.SANS_SERIF, Font.BOLD, 26)
            foreground = textColor()
        }, BorderLayout.WEST)
        val closeBtn = JButton("✕").apply {
            font = Font(Font.SANS_SERIF, Font.PLAIN, 22)
            foreground = subColor()
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { dismiss() }
        }
        header.add(closeBtn, BorderLayout.EAST)
        root.add(header, BorderLayout.NORTH)

        val scroll = JScrollPane(content).apply {
            isOpaque = false
            viewport.isOpaque = false
            border = EmptyBorder(0, 4, 12, 4)
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.preferredSize = Dimension(0, 0)
            verticalScrollBar.unitIncrement = 40
        }
        root.add(scroll, BorderLayout.CENTER)
        dlg.contentPane = root
        dlg.setSize(cardW, cardH)

        // Esc 关闭
        dlg.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
            .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "closeGlassCard")
        dlg.rootPane.actionMap.put("closeGlassCard", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) { dismiss() }
        })
        // 点外关闭
        val listener = AWTEventListener { e ->
            if (e is MouseEvent && e.id == MouseEvent.MOUSE_PRESSED) {
                val d = dialog
                SwingUtilities.invokeLater {
                    try {
                        if (d != null && d.isVisible && !d.bounds.contains(e.locationOnScreen)) {
                            dismiss()
                        }
                    } catch (_: Exception) { }
                }
            }
        }
        outsideListener = listener
        Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.MOUSE_EVENT_MASK)

        dialog = dlg
        // 左侧滑入动画
        val startX = targetX - cardW / 3
        dlg.setLocation(startX, targetY)
        dlg.isVisible = true
        try { dlg.requestFocus() } catch (_: Exception) { }
        val t0 = System.currentTimeMillis()
        slideTimer = Timer(16) {
            val d = dialog
            if (d == null) {
                slideTimer?.stop()
            } else {
                val p = ((System.currentTimeMillis() - t0) / 240f).coerceIn(0f, 1f)
                val eased = 1f - (1f - p) * (1f - p)
                d.setLocation(startX + ((targetX - startX) * eased).toInt(), targetY)
                if (p >= 1f) slideTimer?.stop()
            }
        }.apply { start() }
    }

    /** 抓区域画面降采样模糊；黑帧（mpv 硬件层抓不到）或失败返回 null */
    private fun captureBlur(rect: Rectangle): BufferedImage? {
        return try {
            val shot = Robot().createScreenCapture(rect)
            // 黑帧检测：采样平均亮度过低视为抓不到视频
            var sum = 0L
            var n = 0
            var y = 0
            while (y < shot.height) {
                var x = 0
                while (x < shot.width) {
                    val rgb = shot.getRGB(x, y)
                    sum += ((rgb shr 16) and 0xFF) + ((rgb shr 8) and 0xFF) + (rgb and 0xFF)
                    n++
                    x += 16
                }
                y += 16
            }
            if (n == 0 || sum / (n * 3) < 6) return null
            val sw = (rect.width / 10).coerceAtLeast(1)
            val sh = (rect.height / 10).coerceAtLeast(1)
            val small = BufferedImage(sw, sh, BufferedImage.TYPE_INT_ARGB)
            val sg = small.createGraphics()
            sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            sg.drawImage(shot, 0, 0, sw, sh, null)
            sg.dispose()
            small
        } catch (_: Exception) {
            null
        }
    }
}
