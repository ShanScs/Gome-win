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
 * 播放器磨砂玻璃卡片（Swing 版）：行菜单锚在工具栏按钮上方
 * （原 FrostedPopup 位置），自定义面板靠右与选集面板同侧对齐。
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

    /**
     * 玻璃按钮（步进 −/+、输入框确认/取消）：普通 JButton 的系统外观会自己刷白色底，
     * 设的半透明 background 被无视 → 白字印白底看不见。必须自绘：
     * 关掉 contentAreaFilled/borderPainted，自己画圆角深玻璃底 + 白字，
     * hover 提亮、按下再提亮。
     */
    class GlassButton(text: String, private val primary: Boolean = false) : JButton(text) {
        init {
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isOpaque = false
            isRolloverEnabled = true
            // 默认 margin 会把窄按钮文字挤成省略号（步进减号显示成「…」），清零并居中
            margin = java.awt.Insets(0, 0, 0, 0)
            horizontalAlignment = SwingConstants.CENTER
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        override fun paintComponent(g: Graphics) {
            val g2 = g as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val pressed = model.isPressed
            val hover = model.isRollover
            val fill: Color = when {
                primary -> {
                    val base = accentColor()
                    val f = when { pressed -> 0.75f; hover -> 1.15f; else -> 1f }
                    Color(
                        (base.red * f).toInt().coerceIn(0, 255),
                        (base.green * f).toInt().coerceIn(0, 255),
                        (base.blue * f).toInt().coerceIn(0, 255), 235
                    )
                }
                dark -> Color(255, 255, 255, when { pressed -> 64; hover -> 46; else -> 32 })
                else -> Color(0, 0, 0, when { pressed -> 44; hover -> 30; else -> 20 })
            }
            val shape = java.awt.geom.RoundRectangle2D.Float(
                0.75f, 0.75f, (width - 1.5f), (height - 1.5f), 20f, 20f
            )
            g2.color = fill
            g2.fill(shape)
            g2.color = if (dark) Color(255, 255, 255, 56) else Color(0, 0, 0, 36)
            g2.stroke = BasicStroke(1f)
            g2.draw(shape)
            super.paintComponent(g)
        }
    }

    /** 建玻璃按钮：字色深玻璃白字/浅玻璃深字，primary 为强调色底白字 */
    fun glassButton(text: String, fontSize: Int = 16, primary: Boolean = false): JButton =
        GlassButton(text, primary).apply {
            font = Font(Font.SANS_SERIF, Font.PLAIN, fontSize)
            foreground = if (primary || dark) Color.WHITE else textColor()
        }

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
    fun showRows(owner: Window, title: String, rows: List<Row>, width: Int = 260, anchor: Component? = null) {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        rows.forEachIndexed { index, row ->
            val rowPanel = JPanel(BorderLayout()).apply {
                isOpaque = false
                border = EmptyBorder(0, 16, 0, 16)
                preferredSize = Dimension(width, 48)
                maximumSize = Dimension(Int.MAX_VALUE, 48)
                alignmentX = Component.LEFT_ALIGNMENT
                cursor = Cursor.getPredefinedCursor(
                    if (row.enabled) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR
                )
            }
            val label = JLabel(row.label).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
                foreground = if (row.enabled) textColor() else subColor()
            }
            rowPanel.add(label, BorderLayout.WEST)
            if (row.checked) {
                val check = JLabel("✓").apply {
                    font = Font(Font.SANS_SERIF, Font.BOLD, 18)
                    foreground = accentColor()
                }
                rowPanel.add(check, BorderLayout.EAST)
            }
            if (row.enabled) {
                val click = object : MouseAdapter() {
                    override fun mouseClicked(e: MouseEvent) {
                        if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 1) return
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
                    preferredSize = Dimension(width - 32, 1)
                    maximumSize = Dimension(Int.MAX_VALUE, 1)
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                val wrap = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    border = EmptyBorder(0, 16, 0, 16)
                    alignmentX = Component.LEFT_ALIGNMENT
                    add(divider, BorderLayout.CENTER)
                }
                panel.add(wrap)
            }
        }
        show(owner, "", panel, width, anchor)
    }

    /** 自定义内容卡片（弹幕设置步进器/输入框/视频信息） */
    fun show(owner: Window, title: String, content: JComponent, width: Int = 380, anchor: Component? = null) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { show(owner, title, content, width, anchor) }
            return
        }
        dismiss()
        // 定位基准必须是最顶层主窗口：调用方传的 owner 是工具栏 JWindow（子窗口），
        // 它的 bounds 同步滞后/小于主窗口时，按它算右缘会差一大截（1.0.426 实测
        // 卡片右缘离窗口右缘约 200dp）。选集面板 owner 是主窗口 JFrame 故贴右；
        // 这里爬 owner 链到顶层窗口，与选集卡右缘对齐。弹窗父级仍用原 owner。
        var topOwner: Window = owner
        while (true) {
            val p = topOwner.owner ?: break
            topOwner = p
        }
        val ownerLoc = try { topOwner.locationOnScreen } catch (_: Exception) { Point(0, 0) }
        val cardW = width.coerceAtMost(380).coerceAtMost((topOwner.width - 64).coerceAtLeast(320))
        // 先按内容算高度（上限窗口高减顶栏边距，超出滚动）
        val titleBarH = if (title.isEmpty()) 12 else 56
        val prefH = content.preferredSize.height + titleBarH + 16
        val maxH = minOf(topOwner.height - 180, 620).coerceAtLeast(240)
        val cardH = prefH.coerceIn(140, maxH)
        // 位置：有锚点=按钮上方右对齐（原 FrostedPopup），
        // 无锚点（弹幕设置/视频信息/输入框）=靠右，与选集面板同侧对齐：
        // x=主窗口右缘−卡宽−12，y=顶栏下方 +80（同 EpisodePanel），不再居中
        var targetX = ownerLoc.x + topOwner.width - cardW - 12
        var targetY = ownerLoc.y + 80
        if (anchor != null) {
            try {
                val gc = anchor.graphicsConfiguration
                    ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration
                val bounds = gc.bounds
                val anchorLoc = anchor.locationOnScreen
                targetX = (anchorLoc.x + anchor.width - cardW)
                    .coerceIn(bounds.x, (bounds.x + bounds.width - cardW).coerceAtLeast(bounds.x))
                targetY = anchorLoc.y - cardH - 8
                if (targetY < bounds.y) targetY = anchorLoc.y + anchor.height + 8
                targetY = targetY.coerceAtMost((bounds.y + bounds.height - cardH).coerceAtLeast(bounds.y))
            } catch (_: Exception) { }
        }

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
                    1f, 1f, (width - 2).toFloat(), (height - 2).toFloat(), 32f, 32f
                )
                val oldClip = g2.clip
                g2.clip(shape)
                if (backdrop != null) {
                    g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    g2.drawImage(backdrop, 0, 0, width, height, null)
                }
                // tint
                // 统一 M 玻璃：抓帧模糊底 + 白纱（安卓 #55FFFFFF 为 85，视频上保可读取 110）
                g2.color = if (dark) Color(24, 30, 38, 150) else Color(255, 255, 255, 110)
                g2.fill(shape)
                // 顶部高光
                val grad = GradientPaint(
                    0f, 0f, if (dark) Color(255, 255, 255, 36) else Color(255, 255, 255, 153),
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
            border = EmptyBorder(14, 20, 4, 14)
            preferredSize = Dimension(cardW, titleBarH)
        }
        header.add(JLabel(title).apply {
            font = Font(Font.SANS_SERIF, Font.BOLD, 20)
            foreground = textColor()
        }, BorderLayout.WEST)
        val closeBtn = JButton("✕").apply {
            font = Font(Font.SANS_SERIF, Font.PLAIN, 18)
            foreground = subColor()
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { dismiss() }
        }
        header.add(closeBtn, BorderLayout.EAST)
        if (title.isNotEmpty()) root.add(header, BorderLayout.NORTH)

        val scroll = JScrollPane(content).apply {
            isOpaque = false
            viewport.isOpaque = false
            border = EmptyBorder(0, 4, 10, 4)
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
        // 入场动画：自定义面板从右侧滑入（+32px→目标位），行菜单保持 12px 上浮
        val startX = if (anchor == null) targetX + 32 else targetX
        val startY = if (anchor == null) targetY else targetY + 12
        dlg.setLocation(startX, startY)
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
                d.setLocation(
                    startX + ((targetX - startX) * eased).toInt(),
                    startY + ((targetY - startY) * eased).toInt()
                )
                if (p >= 1f) slideTimer?.stop()
            }
        }.apply { start() }
    }

    /**
     * 抓区域画面做真平滑磨砂模糊底；黑帧（mpv 硬件层抓不到）或失败返回 null。
     * 旧版只降采样到 1/10 再放大，放大无平滑 = 粗马赛克、人脸五官可辨。
     * 新版：双线性逐步降采样到 1/4 → 三遍可分离盒式模糊（半径 8，等效全尺寸约 24dp）
     * → 双线性放大回卡片尺寸预渲染，paint 时不再放大。模糊后只剩色块渐变。
     * 选集面板共用同一套。
     */
    fun captureBlur(rect: Rectangle): BufferedImage? {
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
            // 双线性逐步降采样（每次至多减半，避免大倍率直缩丢细节出块）
            val targetW = (rect.width / 4).coerceAtLeast(1)
            val targetH = (rect.height / 4).coerceAtLeast(1)
            var cur: BufferedImage = shot
            while (cur.width > targetW * 2 || cur.height > targetH * 2) {
                cur = scaleBilinear(cur, maxOf(targetW, cur.width / 2), maxOf(targetH, cur.height / 2))
            }
            var small = scaleBilinear(cur, targetW, targetH)
            // 三遍盒式模糊 ≈ 高斯，半径 8（1/4 尺寸）等效全尺寸 32px
            repeat(3) { small = boxBlur(small, 8) }
            // 双线性放大回卡片尺寸
            scaleBilinear(small, rect.width.coerceAtLeast(1), rect.height.coerceAtLeast(1))
        } catch (_: Exception) {
            null
        }
    }

    private fun scaleBilinear(src: BufferedImage, w: Int, h: Int): BufferedImage {
        if (src.width == w && src.height == h) return src
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, 0, 0, w, h, null)
        g.dispose()
        return out
    }

    /** 可分离盒式模糊（横+竖滑动窗口，边缘钳制），alpha 保持不透明 */
    private fun boxBlur(src: BufferedImage, radius: Int): BufferedImage {
        val w = src.width
        val h = src.height
        if (w <= 1 || h <= 1 || radius < 1) return src
        val px = src.getRGB(0, 0, w, h, null, 0, w)
        val tmp = IntArray(px.size)
        val out = IntArray(px.size)
        val win = radius * 2 + 1
        // 横向
        for (yy in 0 until h) {
            val row = yy * w
            var sr = 0; var sg = 0; var sb = 0
            for (i in -radius..radius) {
                val c = px[row + i.coerceIn(0, w - 1)]
                sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
            }
            for (xx in 0 until w) {
                tmp[row + xx] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val cOut = px[row + (xx - radius).coerceIn(0, w - 1)]
                val cIn = px[row + (xx + radius + 1).coerceIn(0, w - 1)]
                sr += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                sg += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                sb += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
        // 纵向
        for (xx in 0 until w) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -radius..radius) {
                val c = tmp[i.coerceIn(0, h - 1) * w + xx]
                sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
            }
            for (yy in 0 until h) {
                out[yy * w + xx] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val cOut = tmp[(yy - radius).coerceIn(0, h - 1) * w + xx]
                val cIn = tmp[(yy + radius + 1).coerceIn(0, h - 1) * w + xx]
                sr += ((cIn shr 16) and 0xFF) - ((cOut shr 16) and 0xFF)
                sg += ((cIn shr 8) and 0xFF) - ((cOut shr 8) and 0xFF)
                sb += (cIn and 0xFF) - (cOut and 0xFF)
            }
        }
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, w, h, out, 0, w)
        return img
    }
}
