package com.muse.gomepc.ui

import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.*
import javax.swing.border.EmptyBorder
import com.muse.gomepc.player.MpvPlayer
import com.muse.gomepc.player.DebugLog

/**
 * AWT 原生工具栏面板：1:1 移植安卓端 activity_player.xml。
 *
 * 顶栏：返回(X) + 标题(居中20sp粗体) + 右上网速/电量
 * 底栏：进度行(信息图标+当前时间+SeekBar+总时长) + 控制行(左5/中3/右5)
 */
class AwtToolbarPanel(
    private var player: MpvPlayer,
    private val itemName: String,
    private val onBack: () -> Unit,
    private val onFullscreen: () -> Unit,
    private val isVisibleState: () -> Boolean,
    private val getPaused: () -> Boolean,
    private var getTimePos: () -> Double,
    private var getDuration: () -> Double,
    private var onSeek: (Double) -> Unit,
    private val onAspect: (() -> Unit)? = null,
    private val onSpeed: (() -> Unit)? = null,
    private val onAudio: (() -> Unit)? = null,
    private val onSubtitle: (() -> Unit)? = null,
    private val onDanmakuMenu: (() -> Unit)? = null,
    private val onMore: (() -> Unit)? = null,
    private val onPlaylist: (() -> Unit)? = null,
    private val onPrev: (() -> Unit)? = null,
    private val onNext: (() -> Unit)? = null,
    private val getNetSpeed: (() -> String)? = null,
    private val onToggleDanmaku: (() -> Unit)? = null,
    private val isDanmakuEnabled: (() -> Boolean)? = null,
    private val onDanmakuSearch: ((String) -> Unit)? = null,
    private val onDanmakuImport: ((String) -> Int)? = null,
    private val onDanmakuStyleChanged: (() -> Unit)? = null,
    /** 版本按钮：参数为按钮锚点，弹窗逻辑在 PlayerScreen（现取 PlaybackInfo） */
    private val onVersion: ((Component) -> Unit)? = null,
    /** 音频轨手动选择回调（PlayerScreen 切轨 + 存每剧记忆）；null 时面板直切 */
    private val onAudioTrackPicked: ((MpvPlayer.TrackInfo) -> Unit)? = null,
    /** 字幕手动选择回调（null 参数=关闭字幕）；null 时面板直切 */
    private val onSubtitleTrackPicked: ((MpvPlayer.TrackInfo?) -> Unit)? = null,
    /** 顶部标题（第X集+集名）；null 则用 itemName */
    private val getTopTitle: (() -> String)? = null
) : JPanel() {

    private fun icon(name: String, size: Int): Icon {
        return try {
            VectorIcon.get(name, size)
        } catch (_: Exception) {
            // 兜底：空图标
            object : Icon {
                override fun getIconWidth() = size
                override fun getIconHeight() = size
                override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {}
            }
        }
    }

    private lateinit var titleLabel: ShadowLabel
    private lateinit var speedLabel: ShadowLabel
    private lateinit var posLabel: ShadowLabel
    private lateinit var durLabel: ShadowLabel
    private lateinit var seekBar: SeekBar
    private lateinit var introMarkBtn: SkipMarkButton
    private lateinit var outroMarkBtn: SkipMarkButton
    private var onIntroMarkCb: (() -> Unit)? = null
    private var onOutroMarkCb: (() -> Unit)? = null

    /** 片头/片尾标记（安卓 btnIntroMark/btnOutroMark：进度条上方左右端 52x32 白字 bg_skip_mark） */
    fun updateSkipMarks(
        showIntro: Boolean, introSet: Boolean,
        showOutro: Boolean, outroSet: Boolean,
        onIntro: (() -> Unit)?, onOutro: (() -> Unit)?,
    ) {
        onIntroMarkCb = onIntro
        onOutroMarkCb = onOutro
        if (!::introMarkBtn.isInitialized) return
        introMarkBtn.isVisible = showIntro
        introMarkBtn.alphaFrac = if (introSet) 1f else 0.7f
        outroMarkBtn.isVisible = showOutro
        outroMarkBtn.alphaFrac = if (outroSet) 1f else 0.7f
        introMarkBtn.repaint(); outroMarkBtn.repaint()
    }
    private lateinit var volumeBar: VolumeBar
    private var refreshTimer: javax.swing.Timer? = null
    private var tipTimer: javax.swing.Timer? = null

    private lateinit var playBtn: PlButton
    private lateinit var lockBtn: PlButton
    private var isLocked = false
    private val speedOptions = listOf(0.5, 1.0, 1.5, 2.0)
    private var speedIndex = 1
    private val aspectModes = listOf("-1" to "自适应", "16:9" to "16:9", "4:3" to "4:3")
    private var aspectIndex = 0
    private val rotateModes = listOf(0, 90, 180, 270)
    private var rotateIndex = 0

    // 可更新的回调（单例复用时更新）
    private var onPrevCb: (() -> Unit)? = onPrev
    private var onNextCb: (() -> Unit)? = onNext
    private var onPlaylistCb: (() -> Unit)? = onPlaylist
    private var getNetSpeedCb: (() -> String)? = getNetSpeed
    private var getTopTitleCb: (() -> String)? = getTopTitle
    // 单例复用时必须更新：切集后旧的 onBack 会回到旧集、旧 itemName 会显示旧剧名
    private var onBackCb: () -> Unit = onBack
    private var itemNameState: String = itemName
    private var onVolumeChangeCb: ((Float) -> Unit)? = null

    /** 单例复用时更新返回回调（切集后返回上报错集的根因） */
    fun updateBackCallback(cb: () -> Unit) {
        onBackCb = cb
    }

    /** 单例复用时更新剧名 */
    fun updateItemName(name: String) {
        itemNameState = name
    }

    /** 单例复用时更新音量变化回调（音量单一状态源：面板拖动 → 回写 PlayerScreen 的 volume） */
    fun updateVolumeCallback(cb: ((Float) -> Unit)?) {
        onVolumeChangeCb = cb
    }

    /**
     * 单例复用时同步音量（PlayerScreen 的 volume 是唯一状态源，刻度全程 0-100）。
     * 拖动中不回写：同步定时器 200ms 一刷，拖动中刷回会把滑块拽走。
     */
    fun updateVolume(vol: Float) {
        if (!::volumeBar.isInitialized) return
        if (volumeBar.dragging) return
        val frac = (vol / 100f).coerceIn(0f, 1f)
        if (kotlin.math.abs(volumeBar.volFrac - frac) > 0.005f) {
            volumeBar.volFrac = frac
            volumeBar.repaint()
        }
    }

    /** 切集时更新 player 引用（旧 player 已销毁） */
    fun updatePlayer(p: MpvPlayer) {
        player = p
    }

    /** 单例复用时更新进度条回调（切集后必须调用，否则SeekBar用旧回调） */
    fun updateSeekCallbacks(
        getTimePos: () -> Double,
        getDuration: () -> Double,
        onSeek: (Double) -> Unit
    ) {
        this.getTimePos = getTimePos
        this.getDuration = getDuration
        this.onSeek = onSeek
    }

    /** 刷新顶部标题回调 */
    fun updateTopTitleCallback(cb: (() -> String)?) {
        getTopTitleCb = cb
    }

    private lateinit var prevBtn: PlButton
    private lateinit var nextBtn: PlButton
    private lateinit var playlistBtn: PlButton

    /** 单例复用时更新剧集导航回调 */
    fun updateEpisodeCallbacks(
        onPrev: (() -> Unit)?,
        onNext: (() -> Unit)?,
        onPlaylist: (() -> Unit)?
    ) {        onPrevCb = onPrev
        onNextCb = onNext
        onPlaylistCb = onPlaylist
        if (::prevBtn.isInitialized) {
            prevBtn.putClientProperty("baseEnabled", onPrev != null)
            nextBtn.putClientProperty("baseEnabled", onNext != null)
            playlistBtn.putClientProperty("baseEnabled", onPlaylist != null)
            applyEnabledStates()
        }
    }

    fun updateNetSpeedCallback(getNetSpeed: (() -> String)?) {
        getNetSpeedCb = getNetSpeed
    }

    // 播放连续性回调（版本/音轨/字幕手动选择，单例复用时切集更新，仿 updateEpisodeCallbacks）
    private var onVersionCb: ((Component) -> Unit)? = onVersion
    private var onAudioTrackPickedCb: ((MpvPlayer.TrackInfo) -> Unit)? = onAudioTrackPicked
    private var onSubtitleTrackPickedCb: ((MpvPlayer.TrackInfo?) -> Unit)? = onSubtitleTrackPicked
    private lateinit var versionBtn: PlButton

    /** 单例复用时更新播放连续性回调（切集后必须调用，否则用旧集的版本/记忆回调） */
    fun updateContinuityCallbacks(
        onVersion: ((Component) -> Unit)?,
        onAudioTrackPicked: ((MpvPlayer.TrackInfo) -> Unit)?,
        onSubtitleTrackPicked: ((MpvPlayer.TrackInfo?) -> Unit)?
    ) {
        onVersionCb = onVersion
        onAudioTrackPickedCb = onAudioTrackPicked
        onSubtitleTrackPickedCb = onSubtitleTrackPicked
        if (::versionBtn.isInitialized) {
            versionBtn.putClientProperty("baseEnabled", onVersion != null)
            applyEnabledStates()
        }
    }

    private var onToggleDanmakuCb: (() -> Unit)? = onToggleDanmaku
    private var isDanmakuEnabledCb: (() -> Boolean)? = isDanmakuEnabled
    private var onDanmakuSearchCb: ((String) -> Unit)? = onDanmakuSearch
    private var onDanmakuImportCb: ((String) -> Int)? = onDanmakuImport
    private var onDanmakuStyleChangedCb: (() -> Unit)? = onDanmakuStyleChanged
    private lateinit var danmakuBtn: PlButton

    fun updateDanmakuCallbacks(
        onToggleDanmaku: (() -> Unit)?,
        isDanmakuEnabled: (() -> Boolean)?
    ) {
        onToggleDanmakuCb = onToggleDanmaku
        isDanmakuEnabledCb = isDanmakuEnabled
        updateDanmakuBtnState()
    }

    /** 单例复用时更新弹幕动作回调（搜索/导入/样式） */
    fun updateDanmakuActionCallbacks(
        onDanmakuSearch: ((String) -> Unit)?,
        onDanmakuImport: ((String) -> Int)?,
        onDanmakuStyleChanged: (() -> Unit)?
    ) {
        onDanmakuSearchCb = onDanmakuSearch
        onDanmakuImportCb = onDanmakuImport
        onDanmakuStyleChangedCb = onDanmakuStyleChanged
    }

    private fun updateDanmakuBtnState() {
        if (!::danmakuBtn.isInitialized) return
        val on = try { isDanmakuEnabledCb?.invoke() } catch (_: Exception) { null } ?: true
        // 安卓：D 按钮关闭时 dim (alpha 0.4)，仍可点击
        danmakuBtn.dimmed = !on
        danmakuBtn.repaint()
    }

    /** 弹幕菜单（1:1 安卓） */
    private fun showDanmakuMenu() {
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = danmakuBtn
        val enabled = try { isDanmakuEnabledCb?.invoke() } catch (_: Exception) { null } ?: true
        val srcs = com.muse.gomepc.emby.Prefs.danmakuSources
        val apiLabel = when {
            srcs.isEmpty() -> "API（未设置）"
            else -> "API（${srcs.count { it.enabled }} / ${srcs.size} 已启用）"
        }
        val rows = listOf(
            PlayerGlassCard.Row(
                label = "搜索弹幕",
                action = { showDanmakuSearch() }
            ),
            PlayerGlassCard.Row(
                label = "本地导入",
                action = { importDanmakuFile() }
            ),
            PlayerGlassCard.Row(
                label = "＞ $apiLabel",
                action = { showDanmakuApiList() }
            ),
            PlayerGlassCard.Row(
                label = if (enabled) "禁用弹幕" else "启用弹幕",
                action = {
                    onToggleDanmakuCb?.invoke()
                    updateDanmakuBtnState()
                }
            ),
            PlayerGlassCard.Row(
                label = "弹幕设置",
                action = { showDanmakuSettings() }
            )
        )
        PlayerGlassCard.showRows(owner, "弹幕", rows, width = 260, anchor = anchor)
    }

    /** API 选择子菜单（1:1 Android：多源，每条可开关） */
    private fun showDanmakuApiList() {
        val prefs = com.muse.gomepc.emby.Prefs
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = danmakuBtn
        val rows = mutableListOf<PlayerGlassCard.Row>()
        prefs.danmakuSources.forEach { s ->
            val label = (if (s.enabled) "✓ " else "✕ ") + s.url.take(38)
            rows.add(
                PlayerGlassCard.Row(
                    label = label,
                    checked = s.enabled,
                    action = {
                        prefs.setDanmakuSourceEnabled(s.url, !s.enabled)
                        showTip(if (!s.enabled) "已启用" else "已禁用")
                        showDanmakuApiList()
                    }
                )
            )
        }
        rows.add(
            PlayerGlassCard.Row(
                label = "＋ 添加弹幕源",
                action = { showDanmakuApiInput() }
            )
        )
        if (prefs.danmakuSources.isNotEmpty()) {
            rows.add(
                PlayerGlassCard.Row(
                    label = "清空全部",
                    action = {
                        prefs.danmakuSources = emptyList()
                        showTip("API已清空")
                    }
                )
            )
        }
        PlayerGlassCard.showRows(owner, "弹幕 API", rows, width = 300, anchor = anchor)
    }

    /** 玻璃卡输入框（替代 JOptionPane 系统白框） */
    private fun showGlassInput(title: String, hint: String, onOk: (String) -> Unit) {
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(6, 20, 14, 20)
        }
        if (hint.isNotEmpty()) {
            panel.add(JLabel(hint).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 15)
                foreground = PlayerGlassCard.subColor()
                alignmentX = Component.LEFT_ALIGNMENT
            })
            panel.add(Box.createVerticalStrut(12))
        }
        val input = JTextField().apply {
            font = Font(Font.SANS_SERIF, Font.PLAIN, 17)
            foreground = PlayerGlassCard.textColor()
            background = if (PlayerGlassCard.dark) Color(255, 255, 255, 28) else Color(255, 255, 255, 140)
            caretColor = PlayerGlassCard.accentColor()
            border = EmptyBorder(10, 12, 10, 12)
            maximumSize = Dimension(Int.MAX_VALUE, 48)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        panel.add(input)
        panel.add(Box.createVerticalStrut(18))
        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 12, 0)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 56)
        }
        fun glassBtn(txt: String, primary: Boolean, act: () -> Unit) =
            PlayerGlassCard.glassButton(txt, 16, primary).apply {
                preferredSize = Dimension(96, 42)
                addActionListener { act() }
            }
        btnRow.add(glassBtn("取消", false) { PlayerGlassCard.dismiss() })
        btnRow.add(glassBtn("确定", true) {
            val v = input.text
            PlayerGlassCard.dismiss()
            onOk(v)
        })
        panel.add(btnRow)
        input.addActionListener {
            val v = input.text
            PlayerGlassCard.dismiss()
            onOk(v)
        }
        PlayerGlassCard.show(owner, title, panel, width = 380)
        SwingUtilities.invokeLater { input.requestFocusInWindow() }
    }

    /** 添加弹幕源（1:1 Android） */
    private fun showDanmakuApiInput() {
        val prefs = com.muse.gomepc.emby.Prefs
        showGlassInput("添加弹幕源", "dandanplay 兼容的 API 地址（如自建 danmu_api）") { text ->
            val ok = prefs.addDanmakuSource(text)
            showTip(if (ok) "已添加" else "地址为空或已存在")
            if (ok) showDanmakuApiList()
        }
    }

    /** 搜索弹幕：输入关键词，用已启用的第一个 API 搜索（1:1 Android） */
    private fun showDanmakuSearch() {
        val prefs = com.muse.gomepc.emby.Prefs
        val first = prefs.enabledDanmakuUrls().firstOrNull()
        if (first == null) {
            showTip("请先添加并启用弹幕API")
            showDanmakuApiInput()
            return
        }
        showGlassInput("搜索弹幕", "输入关键词") { text ->
            val kw = text.trim()
            if (kw.isNotEmpty()) {
                onDanmakuSearchCb?.invoke(kw)
                showTip("正在搜索「$kw」…")
                DebugLog.d("UI", "搜索弹幕: $kw")
            }
        }
    }

    /** 本地导入：文件选择器 → importFromText（1:1 Android） */
    private fun importDanmakuFile() {
        val chooser = JFileChooser().apply {
            dialogTitle = "选择弹幕文件（B站 XML / JSON）"
        }
        val result = chooser.showOpenDialog(this)
        if (result == JFileChooser.APPROVE_OPTION) {
            try {
                val text = chooser.selectedFile.readText()
                val n = onDanmakuImportCb?.invoke(text) ?: 0
                showTip(if (n > 0) "已导入 $n 条弹幕" else "未能识别弹幕文件")
            } catch (e: Exception) {
                showTip("导入失败：${e.message?.take(40)}")
            }
            DebugLog.d("UI", "导入弹幕文件: ${chooser.selectedFile.absolutePath}")
        }
    }

    /** 弹幕设置：步进器面板（1:1 Android showDanmakuSettingsPanel） */
    private fun showDanmakuSettings() {
        val prefs = com.muse.gomepc.emby.Prefs
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(6, 20, 14, 20)
        }
        fun fmtDelay(v: Float) = "${if (v % 1f == 0f) v.toInt().toString() else v.toString()} s"
        fun addStepper(
            label: String,
            getValue: () -> String,
            onMinus: () -> Unit,
            onPlus: () -> Unit
        ) {
            val row = JPanel(BorderLayout(8, 0)).apply {
                isOpaque = false
                border = EmptyBorder(6, 0, 6, 0)
                maximumSize = Dimension(Int.MAX_VALUE, 56)
            }
            val tvLabel = JLabel(label).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 17)
                foreground = PlayerGlassCard.textColor()
            }
            val tvValue = JLabel(getValue()).apply {
                horizontalAlignment = SwingConstants.CENTER
                font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
                foreground = PlayerGlassCard.subColor()
            }
            tvValue.preferredSize = Dimension(84, 36)
            fun stepperBtn(txt: String, act: () -> Unit): JButton {
                return PlayerGlassCard.glassButton(txt, 20).apply {
                    preferredSize = Dimension(44, 40)
                    addActionListener {
                        act()
                        tvValue.text = getValue()
                        onDanmakuStyleChangedCb?.invoke()
                    }
                }
            }
            val btnBox = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
                isOpaque = false
                add(tvValue); add(stepperBtn("-", onMinus)); add(stepperBtn("+", onPlus))
            }
            row.add(tvLabel, BorderLayout.WEST)
            row.add(btnBox, BorderLayout.EAST)
            panel.add(row)
            panel.add(JSeparator())
        }
        addStepper("延迟显示", { fmtDelay(prefs.danmakuDelay) },
            { prefs.danmakuDelay = (prefs.danmakuDelay - 0.5f).coerceAtLeast(0f) },
            { prefs.danmakuDelay = (prefs.danmakuDelay + 0.5f).coerceAtMost(10f) })
        addStepper("字体大小", { "${prefs.danmakuFontSize}" },
            { prefs.danmakuFontSize = (prefs.danmakuFontSize - 1).coerceAtLeast(12) },
            { prefs.danmakuFontSize = (prefs.danmakuFontSize + 1).coerceAtMost(36) })
        addStepper("描边大小", { "${prefs.danmakuStroke}" },
            { prefs.danmakuStroke = (prefs.danmakuStroke - 0.5f).coerceAtLeast(0f) },
            { prefs.danmakuStroke = (prefs.danmakuStroke + 0.5f).coerceAtMost(4f) })
        addStepper("弹幕速度", { "${prefs.danmakuSpeed}%" },
            { prefs.danmakuSpeed = (prefs.danmakuSpeed - 10).coerceAtLeast(50) },
            { prefs.danmakuSpeed = (prefs.danmakuSpeed + 10).coerceAtMost(200) })
        addStepper("不透明度", { "${prefs.danmakuOpacity}%" },
            { prefs.danmakuOpacity = (prefs.danmakuOpacity - 10).coerceAtLeast(10) },
            { prefs.danmakuOpacity = (prefs.danmakuOpacity + 10).coerceAtMost(100) })
        addStepper("显示区域", { "${(prefs.danmakuArea * 100).toInt()}%" },
            { prefs.danmakuArea = (prefs.danmakuArea - 0.05f).coerceAtLeast(0.1f) },
            { prefs.danmakuArea = (prefs.danmakuArea + 0.05f).coerceAtMost(1f) })
        addStepper("弹幕密度", { "${prefs.danmakuDensity}%" },
            { prefs.danmakuDensity = (prefs.danmakuDensity - 10).coerceAtLeast(50) },
            { prefs.danmakuDensity = (prefs.danmakuDensity + 10).coerceAtMost(200) })
        addStepper("弹幕间隔", { "${prefs.danmakuLineSpacing}%" },
            { prefs.danmakuLineSpacing = (prefs.danmakuLineSpacing - 10).coerceAtLeast(50) },
            { prefs.danmakuLineSpacing = (prefs.danmakuLineSpacing + 10).coerceAtMost(200) })
        if (panel.componentCount > 0) panel.remove(panel.componentCount - 1)
        PlayerGlassCard.show(owner, "弹幕设置", panel, width = 380)
    }


    init {
        isOpaque = false
        layout = BorderLayout()
        buildTopBar()
        buildBottomBar()

        // 定时刷新 UI（保存引用，面板隐藏/销毁时可 stop，避免 Timer 永不停）
        startRefreshTimer()
    }

    /** 启动刷新 Timer（已在跑则不重复启动） */
    fun startRefreshTimer() {
        if (refreshTimer?.isRunning == true) return
        refreshTimer = Timer(500) {
            SwingUtilities.invokeLater { refresh() }
        }.apply { start() }
    }

    /** 停止刷新 Timer（工具栏隐藏时调用，避免后台空转） */
    fun stopRefreshTimer() {
        try { refreshTimer?.stop() } catch (_: Exception) { }
        refreshTimer = null
    }

    private fun toolButton(
        iconName: String,
        tooltip: String,
        isLockButton: Boolean = false,
        onClick: (() -> Unit)?
    ): PlButton {
        return PlButton(iconName, tooltip, onClick, isLockButton)
    }

    private fun buildTopBar() {
        val topBar = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = EmptyBorder(8, 8, 8, 8)
        }

        // 左：关闭 32dp（ic_pl_close 无圆圈，borderless）
        val backBtn = toolButton("ic_pl_close", "关闭", onClick = { onBackCb() })
        val leftPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            add(backBtn)
        }

        // 中：标题 20sp 白加粗居中，maxWidth 280dp，阴影
        titleLabel = ShadowLabel(itemNameState, 20, bold = true).apply {
            horizontalAlignment = SwingConstants.CENTER
            preferredSize = Dimension(280, 36)
            maximumSize = Dimension(280, 36)
        }
        val centerPanel = JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)).apply {
            isOpaque = false
            add(titleLabel)
        }

        // 右：网速 15sp 白加粗（电池图标已删）
        speedLabel = ShadowLabel("", 15, bold = true)
        val rightPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            isOpaque = false
            add(speedLabel)
        }

        topBar.add(leftPanel, BorderLayout.WEST)
        topBar.add(centerPanel, BorderLayout.CENTER)
        topBar.add(rightPanel, BorderLayout.EAST)
        add(topBar, BorderLayout.NORTH)
    }

    private fun buildBottomBar() {
        val bottomBar = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = EmptyBorder(8, 12, 12, 12)
        }

        // 进度行：18dp info图标 + 12sp当前时间 + SeekBar(6dp三色轨道) + 12sp时长
        posLabel = ShadowLabel("00:00", 12, bold = false)
        durLabel = ShadowLabel("-00:00", 12, bold = false)
        val progressRow = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 48)
        }
        val infoIcon = JLabel(icon("ic_pl_info", 18))
        infoIcon.border = EmptyBorder(0, 0, 0, 6)
        infoIcon.alignmentY = Component.CENTER_ALIGNMENT
        progressRow.add(infoIcon)
        progressRow.add(posLabel)

        seekBar = SeekBar { frac ->
            val dur = getDuration().coerceAtLeast(1.0)
            val pos = frac.toDouble() * dur
            com.muse.gomepc.player.DebugLog.d("UI", "AWT进度条拖动 seek 到 $pos 秒")
            onSeek(pos)
        }
        // 安卓：标记按钮在进度条 FrameLayout 内上方左右端（start|top / end|top，
        // margin 7dp，52x32），seekBar 在底部。PC 同构：seekWrap 高48，标记贴上左右。
        introMarkBtn = SkipMarkButton("片头") { onIntroMarkCb?.invoke() }
        outroMarkBtn = SkipMarkButton("片尾") { onOutroMarkCb?.invoke() }
        introMarkBtn.isVisible = false
        outroMarkBtn.isVisible = false
        val seekWrap = JPanel(null).apply {
            isOpaque = false
            preferredSize = Dimension(200, 48)
            minimumSize = Dimension(0, 48)
            maximumSize = Dimension(Int.MAX_VALUE, 48)
            alignmentY = Component.CENTER_ALIGNMENT
            add(introMarkBtn); add(outroMarkBtn); add(seekBar)
            addComponentListener(object : java.awt.event.ComponentAdapter() {
                override fun componentResized(e: java.awt.event.ComponentEvent) {
                    seekBar.setBounds(0, height - 32, width, 32)
                    introMarkBtn.setBounds(7, 0, 52, 32)
                    outroMarkBtn.setBounds(width - 7 - 52, 0, 52, 32)
                }
            })
        }
        progressRow.add(seekWrap)
        progressRow.add(durLabel)

        // 控制行：左5 / 中3 / 右5，全部 32×32dp 自定义绘制按钮
        val controlRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            border = EmptyBorder(4, 0, 0, 0)
        }

        // 左组：全屏 + 音量（用户要求）
        val leftGroup = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply { isOpaque = false }
        leftGroup.add(toolButton("ic_pl_fullscreen", "全屏") { onFullscreen() })
        // 音量条（样式同进度条；拖动后回写 PlayerScreen 的 volume 单一状态源）
        volumeBar = VolumeBar { vol ->
            // 真写 mpv volume（0-100）；回写 PlayerScreen 同刻度 0-100。
            // 旧代码回写 vol/100（0-1），同步定时器再除 100，滑块松手就被刷回近 0，
            // 切集 init 还把 0-1 当音量写进新 player——拖动像假的根因。
            player.setVolume(vol.toDouble())
            onVolumeChangeCb?.invoke(vol.toFloat())
        }
        leftGroup.add(volumeBar)

        // 中组：上一集 / 播放暂停 / 下一集
        val centerGroup = JPanel(FlowLayout(FlowLayout.CENTER, 8, 0)).apply { isOpaque = false }
        prevBtn = toolButton("ic_pl_prev", "上一集") { onPrevCb?.invoke() }
        centerGroup.add(prevBtn)
        playBtn = toolButton("ic_pl_play", "播放/暂停") { player.togglePause() }
        centerGroup.add(playBtn)
        nextBtn = toolButton("ic_pl_next", "下一集") { onNextCb?.invoke() }
        centerGroup.add(nextBtn)

        // 右组：版本 / 音频 / 字幕 / 弹幕(D) / 更多 / 剧集列表（版本钮首位，对齐安卓）
        val rightGroup = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        versionBtn = toolButton("ic_detail_version", "版本") { onVersionCb?.invoke(versionBtn) }
        versionBtn.putClientProperty("baseEnabled", onVersionCb != null)
        rightGroup.add(versionBtn)
        rightGroup.add(toolButton("ic_pl_audio", "音频") { showAudioDialog() })
        rightGroup.add(toolButton("ic_pl_subtitle", "字幕") { showSubtitleDialog() })
        danmakuBtn = toolButton("ic_pl_definition", "弹幕") { showDanmakuMenu() }
        rightGroup.add(danmakuBtn)
        rightGroup.add(toolButton("ic_pl_more", "更多") { showMoreMenu() })
        // 对齐安卓独立锁屏按钮：锁定后它是唯一保留可点的控制，避免只能从已禁用的“更多”菜单解锁。
        lockBtn = toolButton("ic_pl_lock", "锁屏", isLockButton = true) { toggleLock() }
        lockBtn.dimmed = true
        rightGroup.add(lockBtn)
        playlistBtn = toolButton("ic_pl_playlist", "剧集列表") { onPlaylistCb?.invoke() }
        rightGroup.add(playlistBtn)

        controlRow.add(leftGroup, BorderLayout.WEST)
        controlRow.add(centerGroup, BorderLayout.CENTER)
        controlRow.add(rightGroup, BorderLayout.EAST)

        bottomBar.add(progressRow, BorderLayout.NORTH)
        bottomBar.add(controlRow, BorderLayout.CENTER)
        add(bottomBar, BorderLayout.SOUTH)

        applyEnabledStates()
        updateDanmakuBtnState()
    }

    private fun refresh() {
        val visible = isVisibleState()
        isVisible = visible
        if (!visible) return

        // 播放/暂停图标（一体绘制，直接换 icon 重画）
        try {
            playBtn.setIcon(if (getPaused()) "ic_pl_play" else "ic_pl_pause")
        } catch (_: Exception) { }

        // 时间 + 进度（6dp 三色轨道：已播白 / 缓冲黄 / 未播半透明白）
        val pos = getTimePos()
        val dur = getDuration().coerceAtLeast(1.0)
        val dispPos = if (seekBar.dragging) seekBar.dragFraction.toDouble() * dur else pos
        posLabel.text = formatTime(dispPos)
        durLabel.text = "-${formatTime((dur - dispPos).coerceAtLeast(0.0))}"
        if (!seekBar.dragging) {
            seekBar.posFrac = (pos / dur).toFloat().coerceIn(0f, 1f)
        }
        try {
            val cacheDur = player.getPropertyDouble("demuxer-cache-duration") ?: 0.0
            val bufEnd = (pos + cacheDur).coerceIn(0.0, dur)
            seekBar.bufFrac = (bufEnd / dur).toFloat().coerceIn(0f, 1f)
        } catch (_: Exception) { }
        seekBar.repaint()

        // 标题（280dp 截断省略）：优先显示"第X集 集名"，无则用剧名
        try {
            val fm = titleLabel.getFontMetrics(titleLabel.font)
            var t = getTopTitleCb?.invoke()?.takeIf { it.isNotBlank() } ?: itemNameState
            if (fm.stringWidth(t) > 280) {
                while (t.isNotEmpty() && fm.stringWidth("$t…") > 280) t = t.dropLast(1)
                t += "…"
            }
            if (titleLabel.text != t) titleLabel.text = t
        } catch (_: Exception) { }

        // 网速
        try {
            val s = getNetSpeedCb?.invoke() ?: ""
            if (speedLabel.text != s) speedLabel.text = s
        } catch (_: Exception) { }

        // 弹幕按钮状态（D键/底栏切换后同步置灰）
        updateDanmakuBtnState()
    }

    private fun formatTime(sec: Double): String {
        val s = sec.toInt().coerceAtLeast(0)
        val h = s / 3600
        return if (h > 0) {
            "%d:%02d:%02d".format(h, (s % 3600) / 60, s % 60)
        } else {
            "%02d:%02d".format(s / 60, s % 60)
        }
    }

    /** 音频轨选择弹窗（磨砂风格，1:1 安卓）；轨道走 player.listTracks()，title 原样显示 */
    private fun showAudioDialog() {
        val tracks = player.listTracks().filter { it.type == "audio" }
        if (tracks.isEmpty()) {
            showTip("没有可用音频轨")
            return
        }
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = findButtonByTooltip("音频") ?: this
        val currentAid = player.getPropertyString("aid")
        val rows = tracks.map { t ->
            val base = t.title.ifEmpty { t.lang.ifEmpty { "audio ${t.id}" } }
            val label = "> $base${if (t.lang.isNotEmpty() && t.title.isNotEmpty()) " (${t.lang})" else ""}"
            PlayerGlassCard.Row(
                label = label,
                checked = currentAid == t.id.toString(),
                action = {
                    val cb = onAudioTrackPickedCb
                    if (cb != null) cb(t) else player.setAudioTrack(t.id)
                    DebugLog.d("UI", "音频轨切换: ${t.id}")
                }
            )
        }
        PlayerGlassCard.showRows(owner, "音频", rows, width = 260, anchor = anchor)
    }

    /** 字幕弹窗（1:1 安卓：关闭字幕 + 字幕大小） */
    private fun showSubtitleDialog() {
        val tracks = player.listTracks().filter { it.type == "sub" }
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = findButtonByTooltip("字幕") ?: this
        val currentSid = player.getPropertyString("sid")
        val rows = mutableListOf<PlayerGlassCard.Row>()

        // 关闭字幕
        rows.add(
            PlayerGlassCard.Row(
                label = "关闭字幕",
                checked = currentSid == "no" || currentSid == null,
                action = {
                    val cb = onSubtitleTrackPickedCb
                    if (cb != null) cb(null) else player.setSubtitleTrack(-1)
                    DebugLog.d("UI", "字幕关闭")
                }
            )
        )
        // 字幕轨
        tracks.forEach { t ->
            // title 原样保留不替换；为空才回落语言/序号
            val base = t.title.ifEmpty { t.lang.ifEmpty { "sub ${t.id}" } }
            val label = "$base${if (t.lang.isNotEmpty() && t.title.isNotEmpty()) " (${t.lang})" else ""}"
            rows.add(
                PlayerGlassCard.Row(
                    label = label,
                    checked = currentSid == t.id.toString(),
                    action = {
                        val cb = onSubtitleTrackPickedCb
                        if (cb != null) cb(t) else player.setSubtitleTrack(t.id)
                        DebugLog.d("UI", "字幕轨切换: ${t.id}")
                    }
                )
            )
        }
        // 字幕大小（安卓原版：直接跟在轨道后面，无标题行）
        val sizes = listOf("小" to 36, "中" to 48, "大" to 60, "特大" to 72)
        val currentSize = player.getPropertyDouble("sub-font-size")?.toInt() ?: 48
        sizes.forEach { (label, size) ->
            rows.add(
                PlayerGlassCard.Row(
                    label = label,
                    checked = currentSize == size,
                    action = {
                        player.setProperty("sub-font-size", size.toString())
                        DebugLog.d("UI", "字幕大小: $label")
                    }
                )
            )
        }
        PlayerGlassCard.showRows(owner, "字幕", rows, width = 260, anchor = anchor)
    }

    private fun findButtonByTooltip(tooltip: String): PlButton? {
        fun search(c: Container): PlButton? {
            for (child in c.components) {
                if (child is PlButton && child.toolTipText == tooltip) return child
                if (child is Container) {
                    val f = search(child)
                    if (f != null) return f
                }
            }
            return null
        }
        return search(this)
    }

    private var tipPopup: FrostedPopup? = null

    /** 轻提示（安卓 Toast 行为）：160dp 宽，1.5 秒自动消失，点外也消失 */
    private fun showTip(msg: String, anchorTooltip: String? = null) {
        try {
            val owner = SwingUtilities.getWindowAncestor(this) ?: return
            tipPopup?.dismiss()
            tipPopup = null
            try { tipTimer?.stop() } catch (_: Exception) { }
            tipTimer = null
            val anchor = anchorTooltip?.let { findButtonByTooltip(it) } ?: this
            val popup = FrostedPopup(owner, anchor)
            popup.show(listOf(FrostedPopup.Row(label = msg, enabled = false)), width = 160)
            tipPopup = popup
            tipTimer = Timer(1500) {
                try {
                    if (tipPopup === popup) {
                        popup.dismiss()
                        tipPopup = null
                    }
                } catch (_: Exception) { }
            }.apply {
                isRepeats = false
                start()
            }
        } catch (_: Exception) { }
    }

    /** 更多菜单（磨砂风格，1:1 安卓） */
    private fun showMoreMenu() {
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = findButtonByTooltip("更多") ?: this
        val rows = listOf(
            PlayerGlassCard.Row(
                label = "视频信息",
                action = { showMediaInfo() }
            ),
            // 倍速 / 画面比例 / 旋转 / 投屏 / 锁定：之前只有实现没有入口，是死代码，现接入更多菜单
            PlayerGlassCard.Row(
                label = "倍速：${speedOptions[speedIndex]}x",
                action = { cycleSpeed() }
            ),
            PlayerGlassCard.Row(
                label = "画面比例：${aspectModes[aspectIndex].second}",
                action = { cycleAspect() }
            ),
            PlayerGlassCard.Row(
                label = "旋转：${rotateModes[rotateIndex]}°",
                action = { cycleRotate() }
            ),
            PlayerGlassCard.Row(
                label = "投屏",
                action = { showCastDialog() }
            ),
            PlayerGlassCard.Row(
                label = if (isLocked) "解锁" else "锁定",
                action = { toggleLock() }
            ),
            PlayerGlassCard.Row(
                label = "打开日志目录",
                action = {
                    try {
                        java.awt.Desktop.getDesktop().open(java.io.File(System.getProperty("user.home"), ".gome"))
                    } catch (e: Exception) {
                        showTip("无法打开: ${e.message}")
                    }
                }
            )
        )
        PlayerGlassCard.showRows(owner, "更多", rows, width = 260, anchor = anchor)
    }

    /** 视频信息弹窗 */
    private fun showMediaInfo() {
        val info = StringBuilder()
        info.append("标题: $itemNameState\n")
        info.append("时长: ${formatTime(getDuration())}\n")
        info.append("当前: ${formatTime(getTimePos())}\n")
        info.append("速度: ${player.getPropertyDouble("speed") ?: 1.0}x\n")
        info.append("音量: ${(player.getPropertyDouble("volume") ?: 100.0).toInt()}%\n")
        player.getPropertyString("video-codec")?.let { info.append("视频编码: $it\n") }
        player.getPropertyString("audio-codec")?.let { info.append("音频编码: $it\n") }
        player.getPropertyDouble("width")?.let { w ->
            player.getPropertyDouble("height")?.let { h ->
                info.append("分辨率: ${w.toInt()}x${h.toInt()}\n")
            }
        }
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            border = EmptyBorder(6, 20, 14, 20)
        }
        info.toString().trim().lines().forEach { line ->
            panel.add(JLabel(line).apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 16)
                foreground = PlayerGlassCard.textColor()
                alignmentX = Component.LEFT_ALIGNMENT
                border = EmptyBorder(4, 0, 4, 0)
            })
        }
        PlayerGlassCard.show(owner, "视频信息", panel, width = 380)
    }

    override fun paintComponent(g: Graphics) {
        // 规格 7.3：控制栏无背景阴影，直接压视频上，保持透明（文字自带阴影保证可读）
        super.paintComponent(g)
    }

    // ================= 自定义绘制组件（圆圈+图标一体绘制） =================

    /** 32×32dp 播放器按钮：圆圈与图标在一次 paintComponent 内画完，不可能错位 */
    private inner class PlButton(
        private var iconName: String,
        tooltip: String,
        private val onClick: (() -> Unit)?,
        val isLockButton: Boolean = false
    ) : JComponent() {
        var dimmed: Boolean = false
        private var pressed = false

        init {
            preferredSize = Dimension(32, 32)
            minimumSize = Dimension(32, 32)
            maximumSize = Dimension(32, 32)
            alignmentY = Component.CENTER_ALIGNMENT
            toolTipText = tooltip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isOpaque = false
            putClientProperty("baseEnabled", onClick != null)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (!isEnabled) return
                    if (isLocked && !isLockButton) return
                    onClick?.invoke()
                }
                override fun mousePressed(e: MouseEvent) {
                    pressed = true
                    repaint()
                }
                override fun mouseReleased(e: MouseEvent) {
                    pressed = false
                    repaint()
                }
            })
        }

        fun setIcon(name: String) {
            if (iconName != name) {
                iconName = name
                repaint()
            }
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                var alpha = 1f
                if (!isEnabled || dimmed) alpha = 0.4f
                if (pressed) alpha *= 0.65f
                g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alpha)
                // 半透明背板：整个32×32都可点，不只线条
                g2.color = Color(0, 0, 0, 1)
                g2.fillOval(0, 0, width, height)
                // 圆圈+字形同一坐标系一次画完（留2px边距防裁边）
                try {
                    VectorIcon.get(iconName, 28).paintIcon(this, g2, 2, 2)
                } catch (_: Exception) { }
            } finally {
                g2.dispose()
            }
        }

        // 整个 32×32 都是点击区域，不只线条
        override fun contains(x: Int, y: Int): Boolean {
            return x in 0 until width && y in 0 until height
        }
    }

    /** 6dp 三色进度条：未播 #80FFFFFF / 缓冲 #FFD600 / 已播 #FFFFFF + 14dp 白圆 thumb */
    /** 安卓 bg_skip_mark：#80000000 + 白描边2 + 圆角16，白字 bold12，52x32 */
    private inner class SkipMarkButton(
        private val label: String,
        private val onClick: () -> Unit,
    ) : JComponent() {
        var alphaFrac = 0.7f
        init {
            isOpaque = false
            isFocusable = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) { if (!isLocked) onClick() }
            })
        }
        override fun getPreferredSize() = Dimension(52, 32)
        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, alphaFrac)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.color = Color(0, 0, 0, 128)
                g2.fillRoundRect(1, 1, width - 2, height - 2, 32, 32)
                g2.color = Color.WHITE
                g2.stroke = BasicStroke(2f)
                g2.drawRoundRect(1, 1, width - 3, height - 3, 32, 32)
                g2.font = Font("SansSerif", Font.BOLD, 12)
                val fm = g2.fontMetrics
                g2.drawString(label, (width - fm.stringWidth(label)) / 2, (height - fm.height) / 2 + fm.ascent)
            } finally { g2.dispose() }
        }
    }

    private inner class SeekBar(
        private val onSeekFrac: (Float) -> Unit
    ) : JComponent() {
        private val pad = 8
        var posFrac: Float = 0f
        var bufFrac: Float = 0f
        var dragging = false
        var dragFraction: Float = 0f
            private set

        init {
            preferredSize = Dimension(120, 28)
            maximumSize = Dimension(Int.MAX_VALUE, 28)
            alignmentY = Component.CENTER_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isOpaque = false
            val adapter = object : MouseAdapter() {
                private fun fracAt(x: Int): Float =
                    ((x - pad).toFloat() / (width - pad * 2).coerceAtLeast(1)).coerceIn(0f, 1f)
                override fun mousePressed(e: MouseEvent) {
                    if (!isEnabled) return
                    dragging = true
                    dragFraction = fracAt(e.x)
                    repaint()
                }
                override fun mouseDragged(e: MouseEvent) {
                    if (!dragging) return
                    dragFraction = fracAt(e.x)
                    repaint()
                }
                override fun mouseReleased(e: MouseEvent) {
                    if (!dragging) return
                    dragging = false
                    dragFraction = fracAt(e.x)
                    onSeekFrac(dragFraction)
                    repaint()
                }
            }
            addMouseListener(adapter)
            addMouseMotionListener(adapter)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val trackH = 6
                val cy = height / 2f
                val y = (cy - trackH / 2f).toInt()
                val x0 = pad
                val w = (width - pad * 2).coerceAtLeast(1)
                val frac = if (dragging) dragFraction else posFrac
                // 未播 #80FFFFFF
                g2.color = Color(255, 255, 255, 128)
                g2.fillRoundRect(x0, y, w, trackH, trackH, trackH)
                // 缓冲 #FFD600
                val bw = (w * bufFrac).toInt()
                if (bw > 2) {
                    g2.color = Color(255, 214, 0)
                    g2.fillRoundRect(x0, y, bw, trackH, trackH, trackH)
                }
                // 已播 #FFFFFF
                val pw = (w * frac).toInt()
                if (pw > 2) {
                    g2.color = Color.WHITE
                    g2.fillRoundRect(x0, y, pw, trackH, trackH, trackH)
                }
                // thumb 14dp 白圆
                val tx = x0 + w * frac
                g2.color = if (isEnabled) Color.WHITE else Color(160, 160, 160)
                g2.fillOval((tx - 7).toInt(), (cy - 7).toInt(), 14, 14)
            } finally {
                g2.dispose()
            }
        }
    }

    /** 音量条：样式同 SeekBar（6dp轨道+14dp白圆），拖动调音量 */
    private inner class VolumeBar(
        private val onVolume: (Int) -> Unit
    ) : JComponent() {
        private val pad = 8
        var volFrac: Float = 1f
        var dragging = false
        private var dragFraction: Float = 1f
        private var lastSentVol = -1

        init {
            preferredSize = Dimension(100, 28)
            maximumSize = Dimension(100, 28)
            alignmentY = Component.CENTER_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isOpaque = false
            val adapter = object : MouseAdapter() {
                private fun fracAt(x: Int): Float =
                    ((x - pad).toFloat() / (width - pad * 2).coerceAtLeast(1)).coerceIn(0f, 1f)
                // 按下/拖动/松手都实时写音量（旧代码只在松手写，拖动全程无声变化）
                private fun applyAt(x: Int) {
                    dragFraction = fracAt(x)
                    volFrac = dragFraction
                    val vol = kotlin.math.round(volFrac * 100).toInt()
                    if (vol != lastSentVol) {
                        lastSentVol = vol
                        onVolume(vol)
                    }
                    repaint()
                }
                override fun mousePressed(e: MouseEvent) {
                    if (!isEnabled) return
                    dragging = true
                    applyAt(e.x)
                }
                override fun mouseDragged(e: MouseEvent) {
                    if (!isEnabled || !dragging) return
                    applyAt(e.x)
                }
                override fun mouseReleased(e: MouseEvent) {
                    if (!isEnabled || !dragging) return
                    applyAt(e.x)
                    dragging = false
                    repaint()
                }
            }
            addMouseListener(adapter)
            addMouseMotionListener(adapter)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val trackH = 6
                val cy = height / 2f
                val y = (cy - trackH / 2f).toInt()
                val x0 = pad
                val w = (width - pad * 2).coerceAtLeast(1)
                val frac = if (dragging) dragFraction else volFrac
                g2.color = Color(255, 255, 255, 128)
                g2.fillRoundRect(x0, y, w, trackH, trackH, trackH)
                val pw = (w * frac).toInt()
                if (pw > 2) {
                    g2.color = Color.WHITE
                    g2.fillRoundRect(x0, y, pw, trackH, trackH, trackH)
                }
                val tx = x0 + w * frac
                g2.color = Color.WHITE
                g2.fillOval((tx - 7).toInt(), (cy - 7).toInt(), 14, 14)
            } finally {
                g2.dispose()
            }
        }

        override fun contains(x: Int, y: Int): Boolean {
            return x in 0 until width && y in 0 until height
        }
    }

    /** 带阴影文字（#CC000000 dy1）：顶栏/时间文字全部加阴影 */
    private class ShadowLabel(text: String, size: Int, bold: Boolean) : JLabel(text) {
        init {
            foreground = Color.WHITE
            font = Font(Font.SANS_SERIF, if (bold) Font.BOLD else Font.PLAIN, size)
            isOpaque = false
            alignmentY = Component.CENTER_ALIGNMENT
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.font = font
                val fm = g2.fontMetrics
                val t = text ?: ""
                val tw = fm.stringWidth(t)
                val x = when (horizontalAlignment) {
                    SwingConstants.CENTER -> (width - tw) / 2
                    SwingConstants.RIGHT -> width - tw - 2
                    else -> 2
                }
                val y = (height - fm.height) / 2 + fm.ascent
                g2.color = Color(0, 0, 0, 204)
                g2.drawString(t, x, y + 1)
                g2.color = foreground
                g2.drawString(t, x, y)
            } finally {
                g2.dispose()
            }
        }
    }

    // ================= 按钮行为 =================

    private fun forEachPlButton(action: (PlButton) -> Unit) {
        fun search(c: Container) {
            for (child in c.components) {
                if (child is PlButton) action(child)
                if (child is Container) search(child)
            }
        }
        search(this)
    }

    /** 按锁定状态 + 各按钮自身可用状态刷新 enable */
    private fun applyEnabledStates() {
        forEachPlButton { btn ->
            val base = (btn.getClientProperty("baseEnabled") as? Boolean) ?: true
            btn.isEnabled = if (btn.isLockButton) true else (base && !isLocked)
            btn.repaint()
        }
        if (::seekBar.isInitialized) {
            seekBar.isEnabled = !isLocked
            seekBar.repaint()
        }
        if (::volumeBar.isInitialized) {
            volumeBar.isEnabled = !isLocked
            volumeBar.repaint()
        }
        if (::lockBtn.isInitialized) {
            lockBtn.dimmed = !isLocked
            lockBtn.toolTipText = if (isLocked) "已锁定，点按解锁" else "锁屏"
            lockBtn.repaint()
        }
    }

    private fun toggleLock() {
        isLocked = !isLocked
        applyEnabledStates()
        showTip(
            if (isLocked) "已锁定" else "已解锁",
            if (::lockBtn.isInitialized) lockBtn.toolTipText else null
        )
    }

    private fun cycleSpeed() {
        speedIndex = (speedIndex + 1) % speedOptions.size
        val s = speedOptions[speedIndex]
        player.setProperty("speed", s.toString())
        showTip("倍速：${s}x", "倍速")
    }

    private fun cycleAspect() {
        aspectIndex = (aspectIndex + 1) % aspectModes.size
        val (v, label) = aspectModes[aspectIndex]
        player.setProperty("video-aspect-override", v)
        showTip("画面比例：$label", "画面比例")
    }

    private fun cycleRotate() {
        rotateIndex = (rotateIndex + 1) % rotateModes.size
        player.setProperty("video-rotate", rotateModes[rotateIndex].toString())
        showTip("旋转：${rotateModes[rotateIndex]}°", "旋转")
    }

    private fun showCastDialog() {
        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val anchor = findButtonByTooltip("投屏") ?: this
        // 对齐安卓 PlayerActivity.showCastDialog：当前版本不支持投屏，不做假搜索；点行即关弹窗。
        val rows = listOf(
            PlayerGlassCard.Row(label = "当前版本不支持投屏")
        )
        PlayerGlassCard.showRows(owner, "投屏", rows, width = 250, anchor = anchor)
    }
}
