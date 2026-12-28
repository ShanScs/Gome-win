package com.muse.gomepc.ui

import java.awt.*
import java.awt.event.AWTEventListener
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.swing.*
import javax.swing.border.EmptyBorder
import com.muse.gomepc.emby.YambyClient

/**
 * 剧集面板：1:1 还原安卓 item_episode_row.xml。
 * 参数：
 * - 缩略图 110x62dp，12dp 圆角
 * - 行 padding：左右 12dp，上下 10dp
 * - 行背景：透明 16dp 圆角；当前集 #B3FFFFFF 16dp 圆角
 * - 标题 14sp 粗体 #1A1A1A，单行
 * - meta 12sp #8E8E93，上边距 4dp，单行
 * - 文字区左边距 12dp
 */
class EpisodePanel(
    private val owner: Window,
    private val episodes: List<EpisodeInfo>,
    private val currentIndex: Int,
    private val onSelect: (EpisodeInfo, Int) -> Unit
) {
    data class EpisodeInfo(
        val id: String,
        val index: Int,
        val name: String,
        val width: Int = 0,
        val height: Int = 0,
        val durationTicks: Long = 0L,
        val sizeBytes: Long = 0L,
        val playTicks: Long = 0L
    )

    private var dialog: JDialog? = null
    private var outsideClickListener: AWTEventListener? = null
    private var liveSession: LiveGlass.Session? = null
    private var guardDetach: (() -> Unit)? = null
    // 缩略图加载：固定线程池 + 任务列表（关闭面板时取消未完成的）+ URL→图标缓存
    private val thumbFutures = mutableListOf<Future<*>>()

    companion object {
        /** 当前打开的选集面板（退出播放器时统一关闭） */
        @Volatile var current: EpisodePanel? = null
        fun isOpen(): Boolean = current?.dialog?.isShowing == true
        fun dismissCurrent() { try { current?.dismiss() } catch (_: Throwable) { } }
        private val thumbExecutor = Executors.newFixedThreadPool(4)
        private val thumbCache = ConcurrentHashMap<String, ImageIcon>()
        private const val THUMB_MAX_BYTES = 10 * 1024 * 1024
    }

    // dp = px
    private val THUMB_W = 221
    private val THUMB_H = 124
    private val THUMB_RADIUS = 36
    private val ROW_RADIUS = 36
    private val ROW_PAD_H = 3
    private val ROW_PAD_V = 4
    private val TITLE_SIZE = 14
    private val TITLE_MARGIN_TOP = 2
    private val PANEL_W = 265
    private val CARD_SPACING = 6

    fun show() {
        dismiss()
        thumbFutures.clear()
        val dlg = JDialog(owner as? Frame, "剧集", false).apply {
            isUndecorated = true
            background = Color(0, 0, 0, 0)
            // 不置顶：alwaysOnTop 会让面板切应用后仍盖住其他窗口（1.0.556 修）。
            // owner 是主窗口，z 序随主窗口；弹幕 JWindow 同为子窗口，
            // 本面板后创建且 show 时 toFront，滚轮落点不受影响。
        }

        var backdrop: BufferedImage? = null
        var acrylic = false
        val content = object : JPanel() {
            init {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = EmptyBorder(0, 0, 0, 0)
            }
            override fun paintComponent(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                // 磨砂玻璃表面：平滑模糊底（同 PlayerGlassCard.captureBlur）+ 足够不透明的
                // tint + 顶部高光 + 描边；底下弹幕/视频文字不能透出来干扰集数标题
                // 白纱/高光整矩形填充，不按内容圆角 clip：系统模糊层 DWM
                // 小圆角与内容半径 16 两弧之间环带无白纱，四角露深色月牙
                // （James 1.0.563）。整矩形填满，圆角外形由窗口裁剪决定。
                // 命中测试保险：alpha=0 区域点击/滚轮穿透，整矩形 alpha=1。
                g2.color = Color(255, 255, 255, 1)
                g2.fillRect(0, 0, width, height)
                if (!acrylic) {
                    backdrop?.let {
                        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                        g2.drawImage(it, 0, 0, width, height, null)
                    }
                }
                // BlurBehind 只模糊无白纱，白纱本地全覆盖绘制
                g2.color = if (acrylic) Color(255, 255, 255, 0) else if (PlayerGlassCard.dark) Color(24, 30, 38, 195) else Color(255, 255, 255, 175)
                g2.fillRect(0, 0, width, height)
                g2.paint = GradientPaint(0f, 0f,
                    if (PlayerGlassCard.dark) Color(255, 255, 255, 36) else Color(255, 255, 255, 153),
                    0f, height * 0.4f, Color(255, 255, 255, 0))
                g2.fillRect(0, 0, width, height)
                // 描边内缩半线宽全落窗内，外半不再被窗口区域裁掉致白线不均；
                // 外形半径仍 16，描边弧同心（James 1.0.563 四角/底边）
                val strokeShape = java.awt.geom.RoundRectangle2D.Float(
                    0.75f, 0.75f, width - 1.5f, height - 1.5f, 14.5f, 14.5f)
                g2.color = if (PlayerGlassCard.dark) Color(255, 255, 255, 60) else Color(255, 255, 255, 170)
                g2.stroke = BasicStroke(1.5f)
                g2.draw(strokeShape)
                super.paintComponent(g)
            }
        }
        content.isOpaque = false

        // 标题
        val titleLabel = JLabel("剧集").apply {
            font = Font(Font.SANS_SERIF, Font.BOLD, 17)
            foreground = PlayerGlassCard.textColor()
            border = EmptyBorder(16, 20, 10, 20)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        content.add(titleLabel)

        // 剧集列表：用垂直BoxLayout，每行固定高度不拉伸
        val listPanel = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
        }
        episodes.forEachIndexed { i, ep ->
            val row = createEpisodeRow(ep, i, i == currentIndex)
            // 包装一层防止拉伸
            val wrapper = JPanel(BorderLayout()).apply {
                isOpaque = false
                alignmentX = Component.LEFT_ALIGNMENT
                maximumSize = Dimension(PANEL_W - 12, row.preferredSize.height + 8)
                add(row, BorderLayout.CENTER)
            }
            listPanel.add(wrapper)
            listPanel.add(Box.createVerticalStrut(CARD_SPACING))
        }
        val scroll = JScrollPane(listPanel).apply {
            isOpaque = false
            viewport.isOpaque = false
            border = EmptyBorder(0, 6, 8, 6)
            verticalScrollBarPolicy = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
            // 隐藏滚动条但保留滚轮滚动功能
            verticalScrollBar.preferredSize = java.awt.Dimension(0, 0)
            horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = Dimension(320, 333)
            // 鼠标滚轮加速
            verticalScrollBar.unitIncrement = 40
            // 滚轮：显式处理，关默认。默认处理器在缩略图异步加载（revalidate）
            // 与弹幕 JWindow 周期性 setBounds 重定位的共同作用下，滚动路径会中途
            // 被抢走/改变，滑着滑着方向看起来就翻了。这里只留一个处理器：方向
            // 固定为标准（滚轮向下 wheelRotation>0 → bar.value 增大 → 看后面的集），
            // 事件消费掉不冒泡，值钳在合法范围。
            // 注意：1.0.342 的显式处理用了减号（取反），那是错的；这里用加号。
            isWheelScrollingEnabled = false
            addMouseWheelListener { e ->
                val bar = verticalScrollBar
                val delta = if (e.scrollType == java.awt.event.MouseWheelEvent.WHEEL_BLOCK_SCROLL) {
                    e.wheelRotation * bar.visibleAmount
                } else {
                    val units = if (e.preciseWheelRotation != 0.0) e.preciseWheelRotation else e.unitsToScroll.toDouble()
                    (units * bar.unitIncrement).toInt()
                }
                if (delta != 0) {
                    val lo = bar.minimum
                    val hi = (bar.maximum - bar.visibleAmount).coerceAtLeast(lo)
                    val next = (bar.value + delta).coerceIn(lo, hi)
                    if (next != bar.value) {
                        bar.value = next
                        e.consume()
                    }
                }
            }
        }
        content.add(scroll)

        dlg.contentPane = content
        dlg.pack()
        dlg.size = Dimension(PANEL_W, 400)

        try {
            val ownerLoc = owner.locationOnScreen
            val x = ownerLoc.x + owner.width - dlg.width - 12
            val y = ownerLoc.y + (owner.height - dlg.height) / 2
            dlg.setLocation(x, y)
        } catch (_: Throwable) {
            dlg.setLocationRelativeTo(owner)
        }

        // ESC 关闭面板
        dlg.rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
            .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "closePanel")
        dlg.rootPane.actionMap.put("closePanel", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) { dismiss() }
        })

        // 点击面板外部关闭（对齐安卓底部弹窗点外部关闭）
        outsideClickListener = AWTEventListener { event ->
            if (event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED) {
                val d = dialog
                if (d != null && d.isVisible) {
                    try {
                        if (!d.bounds.contains(event.locationOnScreen)) {
                            SwingUtilities.invokeLater { dismiss() }
                        }
                    } catch (_: Throwable) { }
                }
            }
        }
        Toolkit.getDefaultToolkit().addAWTEventListener(outsideClickListener, AWTEvent.MOUSE_EVENT_MASK)

        dialog = dlg
        current = this
        guardDetach = PanelWindowGuard.attach(dlg, PanelWindowGuard.topWindow(owner), PanelWindowGuard.Mode.HIDE_RESTORE) { dismiss() }
        // 位置恢复 421 前原位：右侧、上下距窗口边框 80（靠左是设置卡规格，不是选集）
        try {
            val ownerH = owner.height
            val topBottomMargin = 80
            // 下边距 100 避开底部控制栏（进度行+按钮行约 88），防压进度条
            val panelH = (ownerH - topBottomMargin - 100).coerceAtLeast(300)
            val ownerLoc = owner.locationOnScreen
            val x = ownerLoc.x + owner.width - PANEL_W - 12
            val y = ownerLoc.y + topBottomMargin
            dlg.setSize(PANEL_W, panelH)
            dlg.setLocation(x, y)
            // 显示前抓面板区域画面做平滑模糊底（黑帧/失败退回不透明 tint）
            backdrop = PlayerGlassCard.captureBlur(Rectangle(x, y, PANEL_W, panelH))
        } catch (_: Throwable) {
            try { dlg.setLocationRelativeTo(owner) } catch (_: Throwable) { }
        }
        // 窗口圆角裁剪：acrylic 整矩形模糊不裁形状底部呈方角
        try {
            dlg.shape = java.awt.geom.RoundRectangle2D.Float(
                0f, 0f, dlg.width.toFloat(), dlg.height.toFloat(), 16f, 16f)
        } catch (_: Throwable) { }
        dlg.isVisible = true
        dlg.toFront()
        // 实时模糊优先 DWM acrylic，失败回退抓帧活模糊
        acrylic = WinAcrylic.apply(dlg, if (PlayerGlassCard.dark) 0x55181E26.toInt() else 0x55FFFFFF.toInt(), 8)
        WinAcrylic.roundCorners(dlg, 8)
        if (acrylic) content.repaint()
        liveSession = if (acrylic) null else LiveGlass.start({ dlg.bounds }) { img ->
            if (dialog === dlg && dlg.isVisible) {
                backdrop = img
                content.repaint()
            }
        }
        // 只做滚动，不调尺寸
        SwingUtilities.invokeLater {
            try {
                val compIndex = currentIndex * 2
                if (compIndex < listPanel.componentCount) {
                    val comp = listPanel.getComponent(compIndex)
                    val rect = comp.bounds
                    if (rect.height > 0) {
                        val viewRect = scroll.viewport.viewRect
                        val y = rect.y - (viewRect.height - rect.height) / 2
                        scroll.viewport.viewPosition = java.awt.Point(0, y.coerceAtLeast(0))
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun createEpisodeRow(ep: EpisodeInfo, index: Int, isCurrent: Boolean): JPanel {
        // 主题强调色：原版蓝
        val accentColor = Color(0x2F, 0x7C, 0xF6)
        val bgColor = if (isCurrent) accentColor else Color.WHITE
        val titleColor = if (isCurrent) accentColor else PlayerGlassCard.textColor()
        val row = object : JPanel() {
            init {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = EmptyBorder(ROW_PAD_V, ROW_PAD_H, ROW_PAD_V, ROW_PAD_H)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                alignmentX = Component.LEFT_ALIGNMENT
                // 卡片高度：缩略图112 + 间距8 + 标题约20 + 上下padding
                val rowH = ROW_PAD_V * 2 + THUMB_H + TITLE_MARGIN_TOP + 22
                preferredSize = Dimension(PANEL_W - 12, rowH)
                maximumSize = Dimension(PANEL_W - 12, rowH)
                minimumSize = Dimension(PANEL_W - 12, rowH)
            }
            override fun paintComponent(g: Graphics) {
                // 取消小卡片背景：透明，不画圆角矩形
                super.paintComponent(g)
            }
        }

        // 缩略图 (221x124, arc 36)，居中，白框/当前蓝框
        // 白框用浅灰以便在白底上可见
        // 边框与图片用同一个圆角形状（同一 rect + 同一 arc）：旧代码边框画在
        // (1,1,226,129) arc 36，图片却放在 (3,3,221,124) arc 30，两个圆角
        // 不同心不等大，边框四个角与图片角错开，看起来像批锋/毛刺。
        val borderColor = if (isCurrent) accentColor else (Color(0xE0, 0xE0, 0xE0))
        val borderWidth = if (isCurrent) 3 else 2
        val thumbPanel = object : JPanel(null) {
            init {
                isOpaque = false
                preferredSize = Dimension(THUMB_W + 8, THUMB_H + 8)
                maximumSize = Dimension(THUMB_W + 8, THUMB_H + 8)
                minimumSize = Dimension(THUMB_W + 8, THUMB_H + 8)
                alignmentX = Component.CENTER_ALIGNMENT
            }
            override fun paint(g: Graphics) {
                super.paint(g)
                // 在子组件之后画边框：边框完整压在图片边缘上，与图片同心同弧，
                // 选中/未选中都用同一形状，只变颜色和线宽。
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = borderColor
                g2.stroke = BasicStroke(borderWidth.toFloat())
                g2.drawRoundRect(4, 4, THUMB_W, THUMB_H, THUMB_RADIUS, THUMB_RADIUS)
            }
        }
        val thumbLabel = JLabel().apply {
            setBounds(4, 4, THUMB_W, THUMB_H)
            horizontalAlignment = SwingConstants.CENTER
            verticalAlignment = SwingConstants.CENTER
        }
        thumbPanel.add(thumbLabel)
        // 当前集：缩略图左上角"播放中"徽标
        if (isCurrent) {
            val badge = JLabel("播放中").apply {
                font = Font(Font.SANS_SERIF, Font.BOLD, 9)
                foreground = accentColor
                background = Color(255, 255, 255)
                isOpaque = true
                border = EmptyBorder(2, 7, 2, 7)
                setBounds(6, 6, 44, 18)
            }
            thumbPanel.add(badge)
        }
        // 异步加载并圆角裁剪：固定线程池 + 连接/读取超时 + 面板关闭时取消 + 内存缓存
        val thumbUrl = YambyClient.imageUrl(ep.id, "Primary", 400)
        thumbCache[thumbUrl]?.let { thumbLabel.icon = it }
        if (thumbLabel.icon == null) {
            val future = thumbExecutor.submit {
                try {
                    val conn = java.net.URL(thumbUrl).openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 15000
                    try {
                        if (conn.responseCode !in 200..299) return@submit
                        val bytes = readUpTo(conn.inputStream, THUMB_MAX_BYTES) ?: return@submit
                        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes))
                            ?: return@submit
                        // 内图与边框用同一圆角（同一 rect + 同一 arc = THUMB_RADIUS），同心无批锋
                        val rounded = makeRounded(img, THUMB_W, THUMB_H, THUMB_RADIUS)
                        val icon = ImageIcon(rounded)
                        thumbCache[thumbUrl] = icon
                        SwingUtilities.invokeLater {
                            // 面板已关闭则丢弃，避免往已 dispose 的组件写图标
                            if (dialog != null) thumbLabel.icon = icon
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (_: Exception) {
                    // 加载失败：保持空白，不显示占位符
                }
            }
            thumbFutures.add(future)
        }

        row.add(thumbPanel)
        row.add(Box.createVerticalStrut(TITLE_MARGIN_TOP))

        // 文字：只显示第几集的剧集名字，居中
        val titleText = truncateTo10(ep.name)
        val titleLabel = JLabel(titleText).apply {
            font = Font(Font.SANS_SERIF, Font.BOLD, TITLE_SIZE)
            foreground = titleColor
            alignmentX = Component.CENTER_ALIGNMENT
            horizontalAlignment = SwingConstants.CENTER
        }
        // 限制宽度，居中
        val titleWrapper = JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)).apply {
            isOpaque = false
            alignmentX = Component.CENTER_ALIGNMENT
            maximumSize = Dimension(THUMB_W, 24)
        }
        titleWrapper.add(titleLabel)
        row.add(titleWrapper)

        // Swing 事件不冒泡：点击监听加到行及其全部后代组件上（缩略图/徽标/标题都会截获事件）
        val rowClickListener = object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 1) return
                dismiss()
                onSelect(ep, index)
            }
        }
        fun attachAll(c: Component) {
            c.addMouseListener(rowClickListener)
            if (c is Container) {
                for (child in c.components) attachAll(child)
            }
        }
        attachAll(row)

        return row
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

    /** 截断到10个汉字宽度，超出加省略号；去重"第X集"前缀 */
    private fun truncateTo10(s: String): String {
        // 去重：如果名字里已经有"第X集"，只保留一次
        var text = s
        val dupPattern = Regex("^第\\d+集\\s+第\\s*\\d+\\s*集")
        if (dupPattern.containsMatchIn(text)) {
            // 取后面的"第 X 集"部分
            val m = Regex("第\\s*\\d+\\s*集.*$").find(text)
            if (m != null) text = m.value
        }
        var width = 0.0
        val sb = StringBuilder()
        for (c in text) {
            // 汉字/全角算1，半角算0.5
            val w = if (c.code > 0xFF) 1.0 else 0.5
            if (width + w > 10) {
                sb.append("…")
                break
            }
            sb.append(c)
            width += w
        }
        return sb.toString()
    }

    private fun makeRounded(src: Image, w: Int, h: Int, radius: Int): BufferedImage {
        // 同步缩放到目标尺寸（getScaledInstance 是异步的，直接画会有残缺）
        val scaled = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val sg = scaled.createGraphics()
        sg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        sg.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        sg.drawImage(src, 0, 0, w, h, null)
        sg.dispose()
        // 先画白色圆角遮罩，再用 SrcAtop 把图片画进遮罩（边缘抗锯齿，比 clip 平滑）
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g2 = out.createGraphics()
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = java.awt.Color.WHITE
        g2.fillRoundRect(0, 0, w, h, radius, radius)
        g2.composite = java.awt.AlphaComposite.SrcAtop
        g2.drawImage(scaled, 0, 0, null)
        g2.dispose()
        return out
    }

    fun dismiss() {
        if (current === this) current = null
        try { guardDetach?.invoke() } catch (_: Throwable) { }
        guardDetach = null
        try { liveSession?.stop() } catch (_: Throwable) { }
        liveSession = null
        // 取消未完成的缩略图加载任务，避免关闭后仍在后台下载/写已销毁组件
        for (f in thumbFutures) {
            try { f.cancel(true) } catch (_: Exception) { }
        }
        thumbFutures.clear()
        try {
            outsideClickListener?.let { Toolkit.getDefaultToolkit().removeAWTEventListener(it) }
        } catch (_: Throwable) { }
        outsideClickListener = null
        try { dialog?.isVisible = false } catch (_: Throwable) { }
        try { dialog?.dispose() } catch (_: Throwable) { }
        dialog = null
    }
}
