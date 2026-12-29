package com.muse.gomepc.ui

import androidx.compose.ui.awt.SwingPanel
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muse.gomepc.danmaku.DanmakuEngine
import com.muse.gomepc.player.MpvPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.muse.gomepc.player.Win32Util
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import javax.swing.SwingUtilities
import kotlin.math.roundToInt

fun formatTime(sec: Double): String {
    val s = sec.coerceAtLeast(0.0).roundToInt()
    val h = s / 3600
    return if (h > 0) "%d:%02d:%02d".format(h, (s % 3600) / 60, s % 60)
    else "%02d:%02d".format(s / 60, s % 60)
}

/** 自动跳集解析结果：找到下一集 / 已是最后一集 / 无法确定（网络或数据异常） */
private sealed class NextEpResult {
    data class Found(val episode: UiEpisode) : NextEpResult()
    object LastEpisode : NextEpResult()
    object Unresolved : NextEpResult()
}

/** 播放/暂停小按钮（Canvas 绘制，避免字体缺字形） */
@Composable
private fun PlayPauseButton(paused: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier.size(40.dp).clip(RoundedCornerShape(20.dp))
            .background(Color.White.copy(alpha = 0.15f))
            .clickable(onClick = onClick)
    ) {
        val c = size.minDimension
        if (paused) {
            // 三角形播放
            val p = Path().apply {
                moveTo(c * 0.38f, c * 0.28f)
                lineTo(c * 0.38f, c * 0.72f)
                lineTo(c * 0.68f, c * 0.5f)
                close()
            }
            drawPath(p, Color.White)
        } else {
            // 双竖条暂停
            val bw = c * 0.12f
            drawRect(Color.White, topLeft = Offset(c * 0.36f, c * 0.3f),
                size = androidx.compose.ui.geometry.Size(bw, c * 0.4f))
            drawRect(Color.White, topLeft = Offset(c * 0.54f, c * 0.3f),
                size = androidx.compose.ui.geometry.Size(bw, c * 0.4f))
        }
    }
}

/**
 * 播放器页。
 *
 * 结构：顶栏 / 视频区(SwingPanel+AWT Canvas, mpv wid 嵌入) / 底控制条(M玻璃)。
 * 注意：AWT Canvas 是 heavyweight，Compose 的覆盖层会被压在视频下面，
 * 所以顶栏/控制条采用上下布局（不悬浮压在视频上）；弹幕用独立透明 JWindow
 * 悬浮在视频区上方（owner=主窗口，随主窗口移动）。
 *
 * @param vo/hwdec 演示默认 x11/no（Xvfb 无 GPU）；真机用 gpu-next/auto。
 *   Windows 默认 gpu-next/d3d11va（平台自适应，见 defaultVo/defaultHwdec）。
 */
private fun isWindows(): Boolean =
    System.getProperty("os.name", "").lowercase().contains("win")

/** 平台自适应默认 vo：Windows→gpu-next（HDR 直通），Linux→x11（Xvfb 测试）/真机可传参覆盖 */
private fun defaultVo(): String =
    System.getProperty("ui.vo") ?: if (isWindows()) "gpu-next" else "x11"

/** 平台自适应默认 hwdec：Windows→d3d11va，Linux→no（Xvfb 无 GPU） */
private fun defaultHwdec(): String =
    System.getProperty("ui.hwdec") ?: if (isWindows()) "d3d11va" else "no"

/**
 * 视频渲染区独立组件：与工具栏显隐状态隔离，避免 controlsVisible 变化时触发重构
 * 导致 SwingPanel 重建、HWND 被 Windows DWM 拉到顶层压死 Compose 轻量级 UI。
 */
/**
 * 播放器悬浮按钮（跳过片头/设片头/设片尾/下一集倒计时/提示）。
 * Compose 轻量覆盖层会被 heavyweight 视频 Canvas 压住（1.0.568 实机剩余 1:11
 * 片尾标记按钮不出现），改 AWT JWindow 悬浮在 Canvas 上方，位置/文案同原 Compose 版。
 */
private enum class OverlayStyle { SKIP, MARK, HINT }

private data class OverlayBtn(
    val text: String,
    val bottomEnd: Boolean,
    val bottomOffset: Int,
    val center: Boolean = false,
    val style: OverlayStyle = OverlayStyle.SKIP,
    /** >=0 时贴顶偏移（返回钮），否则按 bottomOffset 贴底 */
    val topOffset: Int = -1,
    /** 跟随控制栏显隐（返回/标记），跳过/倒计时/提示独立显示 */
    val followControls: Boolean = false,
    val alphaFrac: Float = 1f,
    val action: (() -> Unit)? = null,
)

/**
 * 悬浮按钮自绘组件。不能用 JButton/JLabel：Windows LAF 的 JButton 不认
 * setBackground（自绘白色按钮面），白字压白底变白矩形无字（1.0.569 实机
 * 左下设片头）。自绘半透明黑底+白字，底色文字同层不依赖 LAF。
 */
private class OverlayButtonComponent(
    private val label: String,
    private val style: OverlayStyle,
    private val alphaFrac: Float = 1f,
    private val action: (() -> Unit)?,
) : javax.swing.JComponent() {
    init {
        isOpaque = false
        isFocusable = false
        // 安卓真值：跳过按钮 14sp 深色字，标记按钮 12sp bold 白字
        font = java.awt.Font(
            "SansSerif",
            if (style == OverlayStyle.MARK) java.awt.Font.BOLD else java.awt.Font.PLAIN,
            if (style == OverlayStyle.MARK) 12 else 14,
        )
        if (action != null) {
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            addMouseListener(object : java.awt.event.MouseAdapter() {
                // 按下即触发，不用 mouseClicked：悬浮窗 300ms 同步重建组件/
                // 工具栏 toFront 时 press 与 release 可能不在同一组件实例，
                // clicked 被吞（1.0.572 实机片头无法点击）。focusable=false
                // 本身不挡鼠标，挡的是透明像素命中穿透（见 paint alpha=1 填充）。
                override fun mousePressed(e: java.awt.event.MouseEvent) { action.invoke() }
            })
        }
    }

    /** 整矩形命中：不按圆角/透明像素缩小命中区 */
    override fun contains(x: Int, y: Int): Boolean = x in 0 until width && y in 0 until height

    override fun getPreferredSize(): java.awt.Dimension {
        val fm = getFontMetrics(font)
        // 安卓：标记 52x32dp 固定，跳过 padding 20/10dp
        return if (style == OverlayStyle.MARK) java.awt.Dimension(52, 32)
        else java.awt.Dimension(fm.stringWidth(label) + 40, fm.height + 20)
    }

    override fun paintComponent(g: java.awt.Graphics) {
        val g2 = g.create() as java.awt.Graphics2D
        try {
            g2.setRenderingHint(
                java.awt.RenderingHints.KEY_ANTIALIASING,
                java.awt.RenderingHints.VALUE_ANTIALIAS_ON,
            )
            g2.setRenderingHint(
                java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,
                java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON,
            )
            // 背板统一毛玻璃（James 定）：窗口 acrylic 合成器实时模糊。
            // 只留一层：本地白纱/高光整矩形填充，外形只由 DWM 圆角裁剪
            // 决定，不再本地画圆角16填充+描边——DWM 系统圆角约8与本地
            // 圆角16两弧之间环带呈双层边框（1.0.572 实机片头两层背板），
            // 同三面板 1.0.564 整矩形填充盖环带的做法。
            // alpha=1 命中填充：透明窗口按像素 alpha 命中，acrylic 合成器
            // 层不参与命中，白纱 alpha85/高光下半 alpha0 处点击穿透到
            // 视频/工具栏，按钮像点不动（同 1.0.557 面板命中区根因）。
            g2.color = java.awt.Color(255, 255, 255, 1)
            g2.fillRect(0, 0, width, height)
            g2.composite = java.awt.AlphaComposite.getInstance(
                java.awt.AlphaComposite.SRC_OVER, alphaFrac)
            g2.color = java.awt.Color(255, 255, 255, 85)
            g2.fillRect(0, 0, width, height)
            val grad = java.awt.GradientPaint(
                0f, 0f, java.awt.Color(255, 255, 255, 153),
                0f, height.toFloat(), java.awt.Color(255, 255, 255, 0))
            g2.paint = grad
            g2.fillRect(0, 0, width, height)
            g2.color = java.awt.Color(0x1A, 0x1A, 0x1A)
            g2.font = font
            val fm = g2.fontMetrics
            val x = (width - fm.stringWidth(label)) / 2
            val y = (height - fm.height) / 2 + fm.ascent
            g2.drawString(label, x, y)
        } finally {
            g2.dispose()
        }
    }
}

@Composable
private fun VideoCanvasArea(
    episodeId: String,
    controlsVisibleState: androidx.compose.runtime.MutableState<Boolean>,
    lastInteraction: java.util.concurrent.atomic.AtomicLong,
    onCanvasReadyOnce: (java.awt.Canvas) -> Unit,
    modifier: Modifier = Modifier
) {
    // 切集重置通知标志。不能用 remember(episodeId) 状态：SwingPanel factory
    // 只在首次创建时跑一次，闭包捕获的是首集的 hasNotified/onCanvasReadyOnce，
    // 切集后新状态对象/新回调 factory 根本看不到，通知发给旧集回调、
    // 新集 pendingCanvas 恒 null，10s 后报 Canvas 未就绪（1.0.574 切第16集复发，
    // 1.0.569 只修了 0x0 漏通知没修捕获过期）。改 AtomicBoolean 不键控 +
    // rememberUpdatedState 读最新回调，切集时重置并对已就绪 Canvas 立即补通知。
    val notifiedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val canvasRef = remember { java.util.concurrent.atomic.AtomicReference<java.awt.Canvas?>(null) }
    val currentOnCanvasReady by androidx.compose.runtime.rememberUpdatedState(onCanvasReadyOnce)
    LaunchedEffect(episodeId) {
        notifiedRef.set(false)
        val c = canvasRef.get()
        if (c != null && c.isShowing && c.width > 0 && c.height > 0 &&
            notifiedRef.compareAndSet(false, true)) {
            currentOnCanvasReady(c)
        }
    }

    SwingPanel(
        background = Color.Black,
        factory = {
            // paint/update 空实现：视频由 mpv wid 或 GPU swapchain 直接呈现，
            // AWT 重画背景会闪黑/盖住 swapchain 内容。
            object : java.awt.Canvas() {
                override fun paint(g: java.awt.Graphics?) { }
                override fun update(g: java.awt.Graphics?) { }
            }.apply {
                background = java.awt.Color.BLACK
                val canvas = this
                com.muse.gomepc.player.DebugLog.d("UI", "Canvas 已创建: ${width}x${height}")
                // isShowing 要求 peer 已创建（AWT：peer 为空时 isShowing 恒 false），
                // 因此通知触发即保证 tryInitPlayer 的 isDisplayable 等待能立即成功，
                // 不会再出现“已通知却 15 秒等不到 peer”的情况。
                canvasRef.set(canvas)
                fun tryNotify() {
                    if (isShowing && width > 0 && height > 0 &&
                        notifiedRef.compareAndSet(false, true)) {
                        currentOnCanvasReady(canvas)
                    }
                }
                addComponentListener(object : ComponentAdapter() {
                    override fun componentResized(e: ComponentEvent) {
                        tryNotify()
                    }
                    override fun componentShown(e: ComponentEvent) {
                        tryNotify()
                    }
                })
                // 兜底：componentResized/componentShown 可能漏发（如加入时已是最终尺寸、
                // 或布局未走 resize 事件）。Hierarchy 事件在加入容器/显隐变化时必发；
                // 再加一次 invokeLater 强制 validate，布局跑完后复查一次。
                addHierarchyListener { e ->
                    if (e.changeFlags and java.awt.event.HierarchyEvent.PARENT_CHANGED.toLong() != 0L ||
                        e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                        tryNotify()
                    }
                }
                SwingUtilities.invokeLater {
                    try { canvas.parent?.validate() } catch (_: Throwable) { }
                    tryNotify()
                }
                // 切集时新 Canvas 可能先以 0x0 创建、布局后才有尺寸，单次 invokeLater
                // 太早会漏通知（1.0.568 切第15集 Canvas 未就绪）。周期复查直到通知成功，
                // Canvas 被移除（parent 为空且已通知过/超时 15s）停表。
                val notifyTimer = javax.swing.Timer(250) { e ->
                    try { canvas.parent?.validate() } catch (_: Throwable) { }
                    tryNotify()
                    if (notifiedRef.get()) (e.source as javax.swing.Timer).stop()
                }
                notifyTimer.start()
                javax.swing.Timer(15000) { notifyTimer.stop() }.apply { isRepeats = false; start() }
                val playerMouseListener = object : java.awt.event.MouseAdapter() {
                    private fun wakeUpControls() {
                        lastInteraction.set(System.currentTimeMillis())
                        if (!controlsVisibleState.value) {
                            SwingUtilities.invokeLater {
                                controlsVisibleState.value = true
                            }
                        }
                    }

                    override fun mouseMoved(e: java.awt.event.MouseEvent?) {
                        wakeUpControls()
                    }

                    override fun mouseDragged(e: java.awt.event.MouseEvent?) {
                        wakeUpControls()
                    }

                    override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                        wakeUpControls()
                    }

                    override fun mousePressed(e: java.awt.event.MouseEvent?) {
                        wakeUpControls()
                    }

                    override fun mouseWheelMoved(e: java.awt.event.MouseWheelEvent?) {
                        wakeUpControls()
                    }
                }
                addMouseListener(playerMouseListener)
                addMouseMotionListener(playerMouseListener)
                addMouseWheelListener(playerMouseListener)
            }
        },
        update = { /* init 由外部 LaunchedEffect(canvasReady) 触发 */ },
        modifier = modifier.fillMaxSize()
    )
}


@Composable
fun PlayerScreen(
    itemId: String,
    itemName: String,
    episodeId: String,
    episodeIndex: Int,
    owner: java.awt.Window,
    vo: String = defaultVo(),
    hwdec: String = defaultHwdec(),
    /** 断点续播位置（秒），0=从头播 */
    startPositionSec: Double = 0.0,
    /** 详情页选的版本（MediaSourceId），空=未指定（按剧存版本名找源，再默认） */
    mediaSourceId: String = "",
    /** 详情页选的音轨 Emby 流 Index（按 ff-index 匹配），-1=未选择 */
    audioIndex: Int = -1,
    /** 详情页选的字幕 Emby 流 Index，-1=关闭字幕，-2=未选择（走每剧记忆/默认简中） */
    subtitleIndex: Int = -2,
    /** 详情页选中的是外挂字幕（只详情入口；切集/切版本不带） */
    subtitleExternal: Boolean = false,
    subtitleExternalIndex: Int = -1,
    subtitleExternalCodec: String = "",
    onBack: () -> Unit,
    onFullscreen: () -> Unit,
    onSwitchEpisode: ((episodeId: String, episodeIndex: Int, resumeSec: Double) -> Unit)? = null
) {
    val player = remember(episodeId) { MpvPlayer() }
    val prefs = remember { com.muse.gomepc.emby.Prefs }
    // ---------- 播放连续性状态（1.0.568） ----------
    /** 每剧记忆键：剧用 seriesId（即 itemId），电影用 itemId 本身，与安卓 audioPrefKey/subPrefKey 同规则 */
    val seriesKey = itemId
    /** 电影门控：电影的 episodeId == itemId（标记按钮/手动片头片尾不出现） */
    val isMovie = episodeId == itemId
    /** 当前在播源 id：详情指定起步，切集清旧 id（参数变空）后按剧存版本名找源；切版本时同步更新 */
    var currentMediaSourceId by remember(episodeId) { mutableStateOf(mediaSourceId) }
    val currentSourceRef = remember { java.util.concurrent.atomic.AtomicReference(mediaSourceId) }
    fun setCurrentSource(id: String) {
        currentMediaSourceId = id
        currentSourceRef.set(id)
    }
    /** 按剧存的版本名（内存副本）：切版本时同步更新，切集跟随（安卓切集不跟随是 bug，不照抄） */
    var seriesPickedVersionName by remember(episodeId) {
        mutableStateOf(prefs.pickedSourceName(seriesKey))
    }
    // 详情页指定的一次性选择（可变副本：应用一次即消费，切版本时清掉重走每剧记忆）
    var detailAudioIndex by remember(episodeId) { mutableStateOf(audioIndex) }
    var detailSubtitleIndex by remember(episodeId) { mutableStateOf(subtitleIndex) }
    var detailSubExternal by remember(episodeId) { mutableStateOf(subtitleExternal) }
    var detailSubExternalIndex by remember(episodeId) { mutableStateOf(subtitleExternalIndex) }
    var detailSubExternalCodec by remember(episodeId) { mutableStateOf(subtitleExternalCodec) }
    /** 切版本进行中：期间暂停片尾判定，fileLoaded 后清 */
    var switchingVersion by remember(episodeId) { mutableStateOf(false) }
    /** 切版本后要恢复的位置/暂停态（新文件 fileLoaded + duration 就绪后应用） */
    var pendingVersionSeek by remember(episodeId) { mutableStateOf<Double?>(null) }
    var pendingVersionPaused by remember(episodeId) { mutableStateOf(false) }
    /** 播放代际：每次 play/切地址/切版本递增，外挂字幕下载与轨道应用用它丢弃过期结果 */
    val playGenRef = remember { java.util.concurrent.atomic.AtomicInteger(0) }
    /** 用户在本文件手动选过轨的代际：轨道应用重试不许覆盖手动选择 */
    val manualPickedGenRef = remember { java.util.concurrent.atomic.AtomicInteger(-1) }
    /** 播放器轻提示（外挂失败/标记拒绝/切版本结果），4 秒自动消失 */
    var playerHint by remember(episodeId) { mutableStateOf<String?>(null) }
    /** 标记按钮状态版本号：Prefs 不是 Compose 状态，标记后递增触发重组 */
    var skipMarkVersion by remember(episodeId) { mutableStateOf(0) }
    /** 片尾倒计时重置键：用户 seek 时递增，倒计时从 5 重数 */
    var countdownResetKey by remember(episodeId) { mutableStateOf(0) }
    /** 服务器章节片头区间（秒），null=无数据 */
    var introRange by remember(episodeId) { mutableStateOf<Pair<Double, Double>?>(null) }
    // fileLoaded/resumeApplied 提前声明：片头片尾判定在文件靠前处就要读它们
    var fileLoaded by remember(episodeId) { mutableStateOf(false) }
    // 加载窗定时器/回调在 EDT 读最新 fileLoaded：只靠 LaunchedEffect 边沿
    // 关闭时，fileLoaded 先 true、加载窗后创建就永远不关，黑屏盖住画面
    // （1.0.575 实机加载中黑屏，日志已起播续播 961 秒）。
    val fileLoadedRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    fileLoadedRef.set(fileLoaded)
    var resumeApplied by remember(episodeId) { mutableStateOf(false) }
    /** 把 Prefs 里的弹幕样式应用到引擎（1:1 Android applyDanmakuStyle） */
    fun applyDanmakuStyleToEngine(e: DanmakuEngine) {
        e.setAreaRatio(prefs.danmakuArea)
        e.setDensityPct(prefs.danmakuDensity)
        e.setLineSpacingPct(prefs.danmakuLineSpacing)
        e.setSpeedFactor(prefs.danmakuSpeed / 100f)
        e.setDelaySec(prefs.danmakuDelay)
        e.applyStyle(prefs.danmakuFontSize, prefs.danmakuStroke, prefs.danmakuOpacity)
    }
    val engine = remember {
        DanmakuEngine().apply {
            applyDanmakuStyleToEngine(this)
            // 1:1 Android：总开关 && 非永久禁用
            if (prefs.danmakuEnabled) prefs.danmakuDisabled = false
            val on = prefs.danmakuEnabled && !prefs.danmakuDisabled
            setEnabled(on)
            onError = { msg ->
                com.muse.gomepc.player.DebugLog.d("Danmaku", "加载失败: $msg")
            }
        }
    }
    // 弹幕组新接口（已落地）：setCurrentTime / onSeek / 带集号的 loadFromApiMulti，直接调用。
    // 注意：引擎的 episodeIndex 是 0 起（内部按 episodes.number == episodeIndex + 1 匹配），
    // 而本页 episodeIndex 参数是 1-based 的 UiEpisode.index，传之前减 1；若按 1-based 直传会取到下一集的弹幕。
    fun engineSetCurrentTime(sec: Float) {
        try { engine.setCurrentTime(sec) } catch (_: Exception) { }
    }
    fun engineOnSeek() {
        try { engine.onSeek() } catch (_: Exception) { }
    }
    fun engineLoadFromApiMulti(urls: List<String>, title: String, epIndex1Based: Int) {
        try { engine.loadFromApiMulti(urls, title, (epIndex1Based - 1).coerceAtLeast(0)) } catch (_: Exception) { }
    }
    // 弹幕按集加载：remember 只跑一次，切集不会重拉（旧 bug：切集后池子还是上一集的、首次失败后永不重试）。
    // 放到 LaunchedEffect(episodeId)，首播和每次切集都清池重拉；引擎实例不变，JWindow 面板继续引用同一引擎。
    androidx.compose.runtime.LaunchedEffect(episodeId) {
        val allSources = prefs.danmakuSources
        com.muse.gomepc.player.DebugLog.d("Danmaku", "所有弹幕源（engine#${System.identityHashCode(engine)}）: $allSources")
        val urls = prefs.enabledDanmakuUrls()
        com.muse.gomepc.player.DebugLog.d("Danmaku", "启用的URL: $urls")
        // 无条件先清空：无源时旧集弹幕也不能残留
        engine.setDanmakuList(emptyList())
        if (urls.isNotEmpty()) {
            engineLoadFromApiMulti(urls, itemName, episodeIndex)
        }
    }
    var inited by remember(episodeId) { mutableStateOf(false) }
    var initError by remember(episodeId) { mutableStateOf<String?>(null) }
    var paused by remember(episodeId) { mutableStateOf(false) }
    var timePos by remember(episodeId) { mutableStateOf(0.0) }
    // 用于退出时上报：DisposableEffect 捕获的是旧值，用 ref 存最新位置
    val timePosRef = remember { java.util.concurrent.atomic.AtomicReference(0.0) }
    androidx.compose.runtime.LaunchedEffect(timePos) { timePosRef.set(timePos) }
    var duration by remember(episodeId) { mutableStateOf(0.0) }
    val durationRef = remember { java.util.concurrent.atomic.AtomicReference(0.0) }
    androidx.compose.runtime.LaunchedEffect(duration) { durationRef.set(duration) }
    // 跳过片头/片尾状态
    var showSkipIntro by remember(episodeId) { mutableStateOf(false) }
    /** 章节片头跳过目标（章末秒数） */
    var skipIntroTarget by remember(episodeId) { mutableStateOf<Double?>(null) }
    var showNextEp by remember(episodeId) { mutableStateOf(false) }
    /** 片尾倒计时是"退出播放器"（最后一集）而非"跳到下一集" */
    var outroIsExit by remember(episodeId) { mutableStateOf(false) }
    var nextEpCountdown by remember(episodeId) { mutableStateOf(5) }
    // —— 自动跳集状态（1.0.356 修复方案，在 1.0.354 备份代码上重新落地）——
    // outroDismissed 按集键控：倒计时被取消/解析失败后，本集内不再被进度重算弹回
    val outroDismissed = remember { mutableStateMapOf<String, Boolean>() }
    // 任一入口（倒计时/EOF/点击）已发起切集后置 true，防重复触发
    var switchInitiated by remember(episodeId) { mutableStateOf(false) }
    // 时间兜底已触发标记：流在结尾卡住、mpv 不发 END_FILE 时靠它进最后 1 秒触发自动跳集；同一集只触发一次
    var timeFallbackFired by remember(episodeId) { mutableStateOf(false) }
    // 自动跳集提示（已是最后一集/无法获取下一集），4 秒后自动消失
    var autoNextHint by remember(episodeId) { mutableStateOf<String?>(null) }
    // 当前集 id 的引用副本：异步解析返回时核对，解析期间用户已切走则放弃，避免误切
    val currentEpRef = remember { java.util.concurrent.atomic.AtomicReference(episodeId) }
    LaunchedEffect(episodeId) { currentEpRef.set(episodeId) }
    val navScope = androidx.compose.runtime.rememberCoroutineScope()
    var introSkipped by remember(episodeId) { mutableStateOf(false) }
    // 取剧集列表（带缓存）：放倒计时前面，自动跳集要从这里查下一集的真实 id
    var episodeList by remember { mutableStateOf<List<UiEpisode>>(emptyList()) }
    // 季列表与缓存季 id：自动跳集逐季扫描当前集所在季时用（Repo.episodes 只带回默认季的集）
    var episodeSeasons by remember { mutableStateOf<List<UiSeason>>(emptyList()) }
    var cachedSeasonId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(itemId) {
        Repo.getCachedEpisodes(itemId)?.let { episodeList = it.episodes; episodeSeasons = it.seasons; cachedSeasonId = it.currentSeasonId }
        try {
            val data = Repo.episodes(itemId)
            episodeList = data.episodes
            episodeSeasons = data.seasons
            cachedSeasonId = data.currentSeasonId
        } catch (_: Exception) { }
    }
    // 服务器章节片头（每集现取；演示模式不发请求）
    LaunchedEffect(episodeId) {
        introRange = if (Repo.demoMode) null else try {
            com.muse.gomepc.emby.YambyClient.getIntroRange(episodeId)
        } catch (_: Exception) { null }
    }
    // 片头/片尾判定（对齐安卓 updateSkipButton）：
    // 章节片头区间内出"跳过片头"按钮 seek 章末、不自动；手动片头 fileLoaded 后自动 seek 一次；
    // 手动片尾 remain<manualOutro+5 起 5 秒倒计时（提前量=倒计时长度）；
    // 门控：fileLoaded、切版本期间暂停判定、集列表未到不立倒计时、电影无手动片头片尾。
    androidx.compose.runtime.LaunchedEffect(
        timePos, duration, fileLoaded, introRange, switchingVersion, episodeList, skipMarkVersion
    ) {
        val manualIntro = if (isMovie) 0 else prefs.getSkipIntroSec(seriesKey)
        val manualOutro = if (isMovie) 0 else prefs.getSkipOutroSec(seriesKey)
        val range = introRange
        val inChapterIntro = range != null && fileLoaded && !switchingVersion &&
            timePos >= range.first && timePos < range.second
        showSkipIntro = inChapterIntro
        skipIntroTarget = if (inChapterIntro && range != null) range.second else null
        // 手动片头自动跳一次：等续播 seek 落地（否则与续播抢位置）、不在章节片头区间内
        if (!inChapterIntro && manualIntro > 0 && !introSkipped && fileLoaded && !switchingVersion &&
            pendingVersionSeek == null && (startPositionSec <= 0 || resumeApplied) &&
            timePos >= 0 && timePos < manualIntro
        ) {
            introSkipped = true
            player.seek(manualIntro.toDouble())
            engineOnSeek()
            com.muse.gomepc.player.DebugLog.d("UI", "手动片头自动跳过 -> ${manualIntro}s")
        }
        // 手动片尾倒计时
        val remain = duration - timePos
        val inOutroWindow = manualOutro > 0 && duration > 0 && fileLoaded && !switchingVersion &&
            outroDismissed[episodeId] != true && onSwitchEpisode != null &&
            remain < manualOutro + 5 && remain > 0
        if (!inOutroWindow) {
            showNextEp = false
            outroIsExit = false
        } else if (episodeList.isEmpty()) {
            // 集列表未到：不知道有没有下一集，不立倒计时（列表到了本 effect 重算）
            showNextEp = false
            outroIsExit = false
        } else {
            val idx = episodeList.indexOfFirst { it.id == episodeId }
            val seasonIdx = episodeSeasons.indexOfFirst { it.id == cachedSeasonId }
            val hasLaterSeason = seasonIdx >= 0 && seasonIdx < episodeSeasons.lastIndex
            // 确定是最后一集（在本季列表末位且无后续季）才走退出；定位不到按有下一集处理，
            // 到点由 requestAutoAdvance 三级解析兜底
            outroIsExit = idx >= 0 && idx == episodeList.lastIndex && !hasLaterSeason
            showNextEp = true
        }
    }
    /** 从第 fromIdx 季之后找第一个非空季的第一集（跨季续播用）；没有返回 null */
    suspend fun firstEpOfLaterSeason(fromIdx: Int): UiEpisode? {
        for (s in episodeSeasons.drop(fromIdx + 1)) {
            val eps = try { Repo.seasonEpisodes(itemId, s.id) } catch (_: Exception) { emptyList() }
            if (eps.isNotEmpty()) return eps.first()
        }
        return null
    }
    /**
     * 解析下一集（三级回退，任何路径都不静默失败）：
     * 1) 快路径：缓存的默认季列表里找当前集；
     * 2) 重拉 Repo.episodes（启动取列表失败被空 catch 吞时靠这里补救），刷新缓存后重查；
     * 3) 逐季 Repo.seasonEpisodes 扫描（当前集在非默认季时靠这里找到）。
     * 季末且后面还有季 → 跨季取下一季第一集；确为全剧最后一集 → LastEpisode；
     * 任何一级都定位不到当前集 → Unresolved（调用方给用户提示，不再静默）。
     */
    suspend fun resolveNextEpisode(): NextEpResult {
        // 在 list（属于第 seasonIdx 季）里定位当前集：有下一集→Found，季末→跨季或LastEpisode，没找到→null
        suspend fun resolveIn(list: List<UiEpisode>, seasonIdx: Int): NextEpResult? {
            val i = list.indexOfFirst { it.id == episodeId }
            if (i < 0) return null
            list.getOrNull(i + 1)?.let { return NextEpResult.Found(it) }
            firstEpOfLaterSeason(seasonIdx)?.let { return NextEpResult.Found(it) }
            return NextEpResult.LastEpisode
        }
        // 1) 快路径
        resolveIn(episodeList, episodeSeasons.indexOfFirst { it.id == cachedSeasonId })?.let { return it }
        // 2) 重拉默认季数据并刷新缓存
        val data = try { Repo.episodes(itemId) } catch (_: Exception) { null }
        if (data != null) {
            episodeList = data.episodes
            episodeSeasons = data.seasons
            cachedSeasonId = data.currentSeasonId
            resolveIn(data.episodes, data.seasons.indexOfFirst { it.id == data.currentSeasonId })?.let { return it }
        }
        // 3) 逐季扫描（缓存季已在 1/2 查过，跳过）
        for ((si, s) in episodeSeasons.withIndex()) {
            if (s.id == cachedSeasonId) continue
            val eps = try { Repo.seasonEpisodes(itemId, s.id) } catch (_: Exception) { emptyList() }
            resolveIn(eps, si)?.let { return it }
        }
        return NextEpResult.Unresolved
    }
    /**
     * 发起自动跳集（倒计时结束 / EOF 自然播完 / 点击“跳到下一集”三入口共用）：
     * 解析到下一集才切；最后一集/解析失败给用户提示并标记本集已取消（outroDismissed），不再弹回。
     */
    fun requestAutoAdvance(source: String) {
        if (switchInitiated || onSwitchEpisode == null) return
        val epAtStart = episodeId
        navScope.launch {
            when (val r = resolveNextEpisode()) {
                is NextEpResult.Found -> {
                    // 解析期间用户已手动切走、或已有入口发起切换：放弃，避免误切
                    if (currentEpRef.get() != epAtStart || switchInitiated) return@launch
                    switchInitiated = true
                    com.muse.gomepc.player.DebugLog.d("UI", "自动跳集：$epAtStart -> ${r.episode.id}（$source）")
                    onSwitchEpisode?.invoke(r.episode.id, r.episode.index, 0.0)
                }
                NextEpResult.LastEpisode -> {
                    com.muse.gomepc.player.DebugLog.d("UI", "自动跳集：已是最后一集（$epAtStart，$source）")
                    outroDismissed[epAtStart] = true
                    showNextEp = false
                    // 单集内容（电影正片）播完属正常结束，不弹“最后一集”提示
                    if (episodeSeasons.isNotEmpty() || episodeList.size > 1) autoNextHint = "已是最后一集"
                }
                NextEpResult.Unresolved -> {
                    com.muse.gomepc.player.DebugLog.d("UI", "自动跳集：无法获取下一集（$epAtStart，$source）")
                    outroDismissed[epAtStart] = true
                    showNextEp = false
                    autoNextHint = "无法获取下一集"
                }
            }
        }
    }
    /** 最后一集片尾跳过：标已看、退出播放器（对齐安卓 exitPlayerAsLastEpisodeFinished） */
    fun exitPlayerAsLastEpisodeFinished() {
        if (switchInitiated) return
        switchInitiated = true
        outroDismissed[episodeId] = true
        showNextEp = false
        com.muse.gomepc.player.DebugLog.d("UI", "最后一集片尾跳过→标已看退出: $episodeId")
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try { com.muse.gomepc.emby.YambyClient.setPlayed(episodeId, true) } catch (_: Throwable) { }
        }
        onBack()
    }
    // 片尾倒计时（下一集/退出播放器共用）；用户 seek 时 countdownResetKey 递增，倒计时重置
    androidx.compose.runtime.LaunchedEffect(showNextEp, countdownResetKey) {
        if (showNextEp) {
            nextEpCountdown = 5
            while (nextEpCountdown > 0 && showNextEp) {
                kotlinx.coroutines.delay(1000)
                nextEpCountdown--
            }
            if (showNextEp && nextEpCountdown <= 0) {
                if (outroIsExit) {
                    exitPlayerAsLastEpisodeFinished()
                } else {
                    // 倒计时结束：走统一解析（三级回退 + 失败提示），不再静默不切
                    requestAutoAdvance("片尾倒计时")
                }
            }
        }
    }
    // 时间兜底：流在最后 1 秒卡住、mpv 不发 END_FILE 时也能自动跳集（同一集只触发一次）；
    // 与 END_FILE 入口都走 requestAutoAdvance，switchInitiated 防重复切集
    androidx.compose.runtime.LaunchedEffect(timePos, duration) {
        if (!timeFallbackFired && !switchInitiated && outroDismissed[episodeId] != true
            && fileLoaded && !switchingVersion
            && duration > 0 && timePos >= 0 && timePos >= duration - 1.0 && onSwitchEpisode != null) {
            timeFallbackFired = true
            com.muse.gomepc.player.DebugLog.d("UI", "自动跳集：时间兜底触发 timePos=$timePos duration=$duration")
            requestAutoAdvance("时间兜底")
        }
    }
    // 自动跳集提示 4 秒后自动消失
    LaunchedEffect(autoNextHint) {
        if (autoNextHint != null) {
            kotlinx.coroutines.delay(4000)
            autoNextHint = null
        }
    }
    // 播放器轻提示 4 秒后自动消失（只清自己那条，不误清后来的）
    LaunchedEffect(playerHint) {
        val hint = playerHint
        if (hint != null) {
            kotlinx.coroutines.delay(4000)
            if (playerHint == hint) playerHint = null
        }
    }
    // 音量唯一状态源，刻度 0-100（工具栏拖动回写同刻度，init 时 setVolume 直写）
    var volume by remember { mutableStateOf(80f) }
    var dragging by remember(episodeId) { mutableStateOf(false) }
    var dragPos by remember(episodeId) { mutableStateOf(0f) }
    val lastTimePosUpdate = remember { java.util.concurrent.atomic.AtomicLong(0) }
    // 控制条自动隐藏 - 状态对象单独持有，供视频区独立组件使用（避免重构连带）
    val controlsVisibleState = remember { mutableStateOf(true) }
    var controlsVisible by controlsVisibleState
    // 线程安全的可见性（供 Swing EDT 的工具栏 Timer 读取，避免 Compose State 跨线程读不到更新）
    // 用 remember 持有 AtomicBoolean，避免重组时重置
    val toolbarVisibleFlag = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    // 最后交互时间戳，每次鼠标动刷新，3秒无交互自动隐藏
    val lastInteraction = remember { java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis()) }
    // dragging 按集键控，自动隐藏协程 LaunchedEffect(Unit) 捕获的是首集
    // 状态，切集后拖进度条时读到的永远是首集 dragging（恒 false），
    // 控制栏可能在拖动中自动隐藏。用引用现读最新集状态。
    val draggingRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    draggingRef.set(dragging)
    // 显示后3秒自动隐藏（时间戳方式，每次交互重置）
    LaunchedEffect(Unit) {
        var lastPointer: java.awt.Point? = null
        while (true) {
            kotlinx.coroutines.delay(100)
            // 鼠标位置轮询唤出：工具栏/弹幕/悬浮按钮窗口盖住 Canvas 时
            // mouseMoved 到不了 Canvas 监听，靠事件唤出会失效（控制栏不出现）。
            try {
                val p = java.awt.MouseInfo.getPointerInfo()?.location
                if (p != null && p != lastPointer) {
                    val moved = lastPointer != null
                    lastPointer = p
                    val rootWin = javax.swing.SwingUtilities.getRoot(owner) ?: owner
                    if (moved && rootWin.isShowing && rootWin.bounds.contains(p)) {
                        lastInteraction.set(System.currentTimeMillis())
                        if (!controlsVisibleState.value) controlsVisibleState.value = true
                    }
                }
            } catch (_: Throwable) { }
            val visible = controlsVisibleState.value
            toolbarVisibleFlag.set(visible)
            if (visible && !draggingRef.get()) {
                if (System.currentTimeMillis() - lastInteraction.get() > 3000) {
                    com.muse.gomepc.player.DebugLog.d("UI", "controlsVisible 自动隐藏")
                    controlsVisibleState.value = false
                }
            }
        }
    }
    // 兼容旧日志：controlsVisible变化时打日志
    LaunchedEffect(controlsVisible) {
        com.muse.gomepc.player.DebugLog.d("UI", "controlsVisible 变化: $controlsVisible")
    }
    val mpvLogs = remember { mutableStateListOf<String>() }
    var showLogs by remember { mutableStateOf(false) }
    var urlTestResult by remember { mutableStateOf<String?>(null) }
    // fileLoaded/resumeApplied 已在文件靠前处声明（片头片尾判定要用）；
    // 断点续播：文件加载完成后只应用一次，接近片尾（剩余不足60秒）则从头开始
    LaunchedEffect(fileLoaded, duration) {
        // 💡 只有当这一集真正的文件加载完成、并且有了真实的 duration 之后，才允许执行续播 seek
        // 监听 duration：fileLoaded 先变 true 时 duration 可能还是 0，等 duration 有了再触发一次
        com.muse.gomepc.player.DebugLog.d("UI", "续播检查: fileLoaded=$fileLoaded resumeApplied=$resumeApplied startPositionSec=$startPositionSec duration=$duration")
        if (fileLoaded && !resumeApplied && startPositionSec > 0) {
            val dur = duration
            if (dur > 0) { // 确保拿到了真实的视频总长度
                resumeApplied = true
                if (startPositionSec < dur - 60) {
                    player.seek(startPositionSec)
                    engineOnSeek()
                    com.muse.gomepc.player.DebugLog.d("UI", "断点续播成功 seek 到 $startPositionSec 秒")
                } else {
                    com.muse.gomepc.player.DebugLog.d("UI", "续播跳过: 接近片尾 startPositionSec=$startPositionSec dur=$dur")
                }
            } else {
                com.muse.gomepc.player.DebugLog.d("UI", "续播跳过: duration=0")
            }
        }
    }
    // 弹幕开关统一状态（工具栏按钮 / 底栏文字 / D键 共用，1:1 Android 会话语义）
    var danmakuUiOn by remember { mutableStateOf(engine.isDanmakuOn()) }
    // 真实播放地址（演示模式走 Repo.playbackUrls 的测试视频）
    var videoUrl by remember(episodeId) { mutableStateOf<String?>(null) }
    var urlError by remember(episodeId) { mutableStateOf<String?>(null) }
    /** 播放地址候选列表（DirectStreamUrl + Static 兜底）：首个失败时自动切下一个，不静默卡死 */
    var videoUrls by remember(episodeId) { mutableStateOf<List<String>>(emptyList()) }
    /** 当前正在尝试的候选地址下标 */
    var videoUrlIndex by remember(episodeId) { mutableStateOf(0) }
    /** 播放尝试计数：每次 play() 成功调用后 +1，驱动 FILE_LOADED 看门狗 */
    var playAttempt by remember(episodeId) { mutableStateOf(0) }
    /** 初始化检查+置位的原子锁：canvas 回调（EDT）与 LaunchedEffect(videoUrl)（Main）可能同时进入 */
    val initGuard = remember(episodeId) { Any() }
    // 待初始化的 Canvas（按集键控）：等 videoUrl 就绪后触发播放。
    // 必须按集键控——无 key 时切集会沿用旧集 Canvas（已从容器移除、peer 已销毁），
    // tryInitPlayer 拿它等 isDisplayable 会永远 false（1.0.337 切集黑屏根因）。
    var pendingCanvas by remember(episodeId) { mutableStateOf<java.awt.Canvas?>(null) }
    var danmakuPanelRef by remember { mutableStateOf<com.muse.gomepc.danmaku.AwtDanmakuPanel?>(null) }
    var danmakuWindowRef by remember { mutableStateOf<javax.swing.JWindow?>(null) }
    var loadingWindowRef by remember { mutableStateOf<javax.swing.JWindow?>(null) }
    var loadingLabelRef by remember { mutableStateOf<javax.swing.JLabel?>(null) }
    var loadingTimerRef by remember { mutableStateOf<javax.swing.Timer?>(null) }
    // 弹幕位置同步 Timer：保存引用，退出/切集时 stop，避免每个 Canvas 建一个永不停的 Timer
    var danmakuPosTimer by remember { mutableStateOf<javax.swing.Timer?>(null) }
    // GPU 弹幕层状态：Windows + gpu-next 时先试 libmpv D3D11 render API 同帧合成，
    // 失败回退 wid + AWT 透明覆盖层。player 按集更换，renderer 随 player 一起换。
    val playerRef = remember { java.util.concurrent.atomic.AtomicReference<MpvPlayer?>(null) }
    val gpuActiveRef = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val gpuRendererRef = remember {
        java.util.concurrent.atomic.AtomicReference<com.muse.gomepc.danmaku.GpuDanmakuRenderer?>(null)
    }
    val canvasRootRef = remember { java.util.concurrent.atomic.AtomicReference<javax.swing.JFrame?>(null) }
    // 悬浮按钮 AWT 窗口：Compose 覆盖层被 Canvas 压住，按钮改 JWindow 悬浮
    val overlayBtnsRef = remember { java.util.concurrent.atomic.AtomicReference<List<OverlayBtn>>(emptyList()) }
    // 每按钮独立 JWindow + acrylic 毛玻璃实时模糊（整画布窗口开 acrylic
    // 会模糊整个视频，只能逐按钮小窗口）
    val overlayWindowsRef = remember {
        java.util.concurrent.atomic.AtomicReference<List<javax.swing.JWindow>>(emptyList())
    }
    val overlaySigRef = remember { java.util.concurrent.atomic.AtomicReference("") }
    // pendingCanvas 按 episodeId 键控，切集换新状态对象；同步协程
    // LaunchedEffect(Unit) 捕获的是旧集变量，切集后读到的永远是已移除的
    // 旧 Canvas（isShowing=false），返回/片头全被隐藏且不再恢复
    // （1.0.574 实机切集后控制栏在、返回/片头不见）。改 AtomicReference
    // 每帧组合时写入最新 Canvas，协程读引用跟随新画布。
    val pendingCanvasRef = remember {
        java.util.concurrent.atomic.AtomicReference<java.awt.Canvas?>(null)
    }
    pendingCanvasRef.set(pendingCanvas)
    // 悬浮按钮签名必须带集号：Canvas 切集不换对象、按钮文案位置不变时
    // 签名相同会走位置跟随分支，组件不重建，点击动作仍是上一集的闭包
    // （返回把进度写进上一集、片头提示写进上一集状态）。同步协程是
    // LaunchedEffect(Unit)，集号同样不能直接捕获，用引用现读。
    val episodeIdRef = remember {
        java.util.concurrent.atomic.AtomicReference(episodeId)
    }
    episodeIdRef.set(episodeId)
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(300)
            javax.swing.SwingUtilities.invokeLater {
                try {
                    // 状态在 EDT 执行时现读，不在排队前捕获：加载阶段 EDT
                    // 忙，invokeLater 排队期间控制栏已隐藏/锚点已 null，
                    // 旧捕获仍把返回/片头按旧位置显示，黑屏上悬在左下
                    // （1.0.575 实机加载中截图，日志锚点 null 与正常交替）。
                    val btns = overlayBtnsRef.get()
                    val canvas = pendingCanvasRef.get()
                    val root = canvasRootRef.get()
                    // 跟随工具栏窗口实际可见：只看 controlsVisible 标志时失焦隐藏
                    // 标志仍 true，返回/标记悬着不隐藏（1.0.571 实机截图）。
                    val controlsOn = ToolbarWindowManager.isToolbarShowing()
                    val seekBounds = ToolbarWindowManager.seekBoundsOnScreen()
                    val rowBounds = ToolbarWindowManager.progressRowBoundsOnScreen()
                    val anchorBounds = ToolbarWindowManager.markAnchorBoundsOnScreen()
                    // 标记按钮锚不到进度行就隐藏，绝不落回 bottomOffset 贴底
                    // （锚点为空时落左下压音量条，James 实机截图）。
                    val visibleBtns = btns.filter {
                        (!it.followControls || controlsOn) &&
                            !(it.style == OverlayStyle.MARK && it.topOffset < 0 && anchorBounds == null)
                    }
                    if (visibleBtns.isEmpty() || canvas == null || root == null || !canvas.isShowing) {
                        overlayWindowsRef.get().forEach { it.isVisible = false }
                        // 清签名：新 Canvas 就绪后整组重建显示，不走旧签名
                        // 的位置跟随分支（切集后窗口层级/内容可能已失效）
                        overlaySigRef.set("")
                        return@invokeLater
                    }
                    val loc = canvas.locationOnScreen
                    val sig = visibleBtns.joinToString("|") {
                        it.text + "@" + it.bottomOffset + "/" + it.topOffset + it.bottomEnd + it.center + it.alphaFrac
                    } + "#" + canvas.width + "x" + canvas.height + "@" + loc.x + "," + loc.y +
                        "#seek" + (seekBounds?.let { "${it.x},${it.y},${it.width}" } ?: "null") +
                        "#row" + (rowBounds?.let { "${it.x},${it.width}" } ?: "null") +
                        "#anchor" + (anchorBounds?.let { "${it.x},${it.y},${it.width}" } ?: "null") +
                        "#ep" + episodeIdRef.get()
                    // 标记按钮（MARK 且非返回钮）定位进度条上方左右端，52x32。
                    // 横向左缘=信息图标左缘、右缘=时长右缘，纵向贴 SeekBar
                    // 上方。锚点直取组件 locationOnScreen（markAnchorBounds），
                    // 不经 progressRow 容器 bounds、不兜底 SeekBar 左缘——
                    // 1.0.573 实机片头仍偏右压时间标签，偏移正好一个标签宽。
                    fun btnPos(b: OverlayBtn, sz: java.awt.Dimension): java.awt.Point {
                        if (b.style == OverlayStyle.MARK && b.topOffset < 0 && anchorBounds != null) {
                            val x = if (b.bottomEnd) anchorBounds.x + anchorBounds.width - sz.width
                            else anchorBounds.x
                            return java.awt.Point(x, anchorBounds.y - sz.height - 4)
                        }
                        val x = loc.x + when {
                            b.center -> (canvas.width - sz.width) / 2
                            b.bottomEnd -> canvas.width - 24 - sz.width
                            else -> 24
                        }
                        val y = if (b.topOffset >= 0) loc.y + b.topOffset
                            else loc.y + canvas.height - b.bottomOffset - sz.height
                        return java.awt.Point(x, y)
                    }
                    var wins = overlayWindowsRef.get()
                    if (sig != overlaySigRef.get()) {
                        overlaySigRef.set(sig)
                        com.muse.gomepc.player.DebugLog.d("UI",
                            "悬浮按钮锚点 anchor=$anchorBounds seek=$seekBounds row=$rowBounds")
                        // 池大小对齐，多余隐藏
                        if (wins.size < visibleBtns.size) {
                            val extra = (wins.size until visibleBtns.size).map {
                                javax.swing.JWindow(root).apply {
                                    // 不抢焦点：可聚焦悬浮窗 toFront 后主窗口失焦，
                                    // 工具栏失焦隐藏且 anyFocused 恒 false 唤不回
                                    // （1.0.571 实机控制栏不出现、返回/标记悬着）。
                                    focusableWindowState = false
                                    background = java.awt.Color(0, 0, 0, 0)
                                    contentPane.layout = java.awt.BorderLayout()
                                    (contentPane as javax.swing.JComponent).isOpaque = false
                                }
                            }
                            wins = wins + extra
                            overlayWindowsRef.set(wins)
                        }
                        wins.forEachIndexed { i, win ->
                            if (i >= visibleBtns.size) { win.isVisible = false; return@forEachIndexed }
                            val b = visibleBtns[i]
                            val comp = OverlayButtonComponent(b.text, b.style, b.alphaFrac, b.action)
                            val sz = comp.preferredSize
                            val pos = btnPos(b, sz)
                            // 首次显示即正确位置：先隐藏再换内容/定 bounds，
                            // 池复用窗口带着旧位置（贴底）先露一帧再移上来
                            // （James 实机片头先在底部然后才上来）。
                            if (win.isVisible) win.isVisible = false
                            win.contentPane.removeAll()
                            win.contentPane.add(comp, java.awt.BorderLayout.CENTER)
                            win.bounds = java.awt.Rectangle(pos.x, pos.y, sz.width, sz.height)
                            win.isVisible = true
                            // 毛玻璃实时模糊 + 圆角裁剪。半径统一 8 与 DWM
                            // 系统圆角一层（同三面板 1.0.565 定版）：半径16
                            // 时 DWM 只裁约8，两弧间环带+窗口投影呈右下
                            // 双层影（1.0.573 实机）。关 DWM 阴影。
                            WinAcrylic.apply(win, 0x55FFFFFF, 8)
                            WinAcrylic.roundCorners(win, 8)
                            WinAcrylic.disableShadow(win)
                            win.toFront()
                        }
                    } else {
                        // 位置跟随（窗口移动/缩放）不重建内容
                        wins.forEachIndexed { i, win ->
                            if (i >= visibleBtns.size) { win.isVisible = false; return@forEachIndexed }
                            val b = visibleBtns[i]
                            val pos = btnPos(b, win.size)
                            if (win.x != pos.x || win.y != pos.y) win.setLocation(pos.x, pos.y)
                            if (!win.isVisible) win.isVisible = true
                            // 标记按钮压在工具栏窗口区域上方，工具栏同步
                            // toFront 后会盖住按钮抢点击；每轮同步压回顶层
                            // （focusable=false，toFront 不抢焦点）。
                            win.toFront()
                        }
                    }
                } catch (t: Throwable) {
                    // 不静默吞：同步异常会让旧按钮窗口残留悬着
                    com.muse.gomepc.player.DebugLog.d("UI", "悬浮按钮同步失败: ${t.message}")
                    try { overlayWindowsRef.get().forEach { it.isVisible = false } } catch (_: Throwable) { }
                    overlaySigRef.set("")
                }
            }
        }
    }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            try {
                overlayWindowsRef.get().forEach { it.isVisible = false; it.dispose() }
            } catch (_: Throwable) { }
            overlayWindowsRef.set(emptyList())
        }
    }
    // 是否走 GPU 路径尝试：只有 Windows 默认 gpu-next 才试（用户显式改 vo 时尊重其选择走 wid）
    val gpuEligible = isWindows() && vo == "gpu-next"

    /** 销毁 AWT 弹幕覆盖层（窗口/面板/Timer 全停），切集/退出/GPU 接管时调用。 */
    fun disposeAwtOverlay() {
        try { danmakuPosTimer?.stop() } catch (_: Throwable) { }
        danmakuPosTimer = null
        try { danmakuPanelRef?.stop() } catch (_: Throwable) { }
        danmakuPanelRef = null
        try {
            danmakuWindowRef?.isVisible = false
            danmakuWindowRef?.dispose()
        } catch (_: Throwable) { }
        danmakuWindowRef = null
    }

    /**
     * 同步弹幕显隐到当前渲染路径：GPU 接管时 AWT 覆盖层保持隐藏/暂停；
     * 回退 AWT 时按开关恢复。GPU 路径本身每帧读 engine.enabled，无需额外通知。
     */
    fun syncDanmakuVisibility() {
        val on = engine.isDanmakuOn()
        val gpu = gpuActiveRef.get()
        javax.swing.SwingUtilities.invokeLater {
            try {
                if (gpu) {
                    danmakuPanelRef?.pauseRendering()
                    danmakuPanelRef?.isVisible = false
                    danmakuWindowRef?.isVisible = false
                } else {
                    danmakuPanelRef?.resumeRendering()
                    danmakuPanelRef?.isVisible = on
                    if (!on) danmakuWindowRef?.isVisible = false
                    // on 时窗口显隐由 posTimer 按面板 wantVisible 驱动
                }
            } catch (_: Throwable) { }
        }
    }
    /**
     * 创建 AWT 弹幕覆盖层（透明 JWindow + 面板 + 位置同步 Timer）。
     * GPU 路径成功时不创建；GPU 初始化失败回退 wid 后、或非 Windows 时才创建，
     * 避免 AWT 面板与 GPU 渲染线程同时 step 同一引擎（双倍速度）。
     * 必须在 EDT 调用。
     */
    fun createAwtOverlay(canvas: java.awt.Canvas) {
        if (danmakuPanelRef != null) return
        val root = canvasRootRef.get() ?: return
        try {
            disposeAwtOverlay()
            val danmakuWindow = javax.swing.JWindow(root)
            danmakuWindow.focusableWindowState = false
            danmakuWindow.background = java.awt.Color(0, 0, 0, 0)
            val danmakuPanel = com.muse.gomepc.danmaku.AwtDanmakuPanel(engine, null, { player.timePos }) {
                lastInteraction.set(System.currentTimeMillis())
                javax.swing.SwingUtilities.invokeLater {
                    if (!controlsVisibleState.value) {
                        controlsVisibleState.value = true
                    }
                }
            }
            danmakuWindow.contentPane.add(danmakuPanel)
            // 跟随视频 Canvas 位置（尊重面板的可见性意愿，无弹幕时不强制显示）
            val updatePos = {
                try {
                    if (canvas.width > 0 && canvas.height > 0) {
                        if (canvas.isShowing) {
                            val p = canvas.locationOnScreen
                            val nb = java.awt.Rectangle(p.x, p.y, canvas.width, canvas.height)
                            if (danmakuWindow.bounds != nb) danmakuWindow.setBounds(nb)
                        } else {
                            danmakuWindow.setSize(canvas.width, canvas.height)
                        }
                        if (gpuActiveRef.get()) {
                            if (danmakuWindow.isVisible) danmakuWindow.isVisible = false
                        } else if (danmakuPanel.wantVisible && !danmakuWindow.isVisible) {
                            danmakuWindow.isVisible = true
                        }
                    }
                } catch (_: Throwable) { }
            }
            updatePos()
            val posTimer = javax.swing.Timer(500) { updatePos() }
            posTimer.start()
            danmakuPosTimer = posTimer
            danmakuPanelRef = danmakuPanel
            danmakuWindowRef = danmakuWindow
            com.muse.gomepc.player.DebugLog.d("Danmaku", "弹幕渲染路径：AWT CPU 覆盖层（回退）")
            syncDanmakuVisibility()
        } catch (e: Throwable) {
            com.muse.gomepc.player.DebugLog.d("Danmaku", "AWT 弹幕覆盖层创建失败: ${e.message}")
        }
    }

    // 退出播放器时关闭弹幕窗口与 GPU 渲染层
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            try { engine.onPoolChanged = null } catch (_: Throwable) { }
            disposeAwtOverlay()
            try { gpuRendererRef.getAndSet(null)?.detach() } catch (_: Throwable) { }
            gpuActiveRef.set(false)
        }
    }

    // player 按集更换：更新 ref（GPU renderer 在 tryInitPlayer 里随新 player 创建）
    LaunchedEffect(player) {
        playerRef.set(player)
    }
    /** 切换弹幕：永久禁用后再次启用=解除；否则翻转引擎开关 */
    fun toggleDanmaku() {
        if (prefs.danmakuDisabled) {
            prefs.danmakuDisabled = false
            engine.setEnabled(true)
            danmakuUiOn = true
        } else {
            val on = !engine.isDanmakuOn()
            engine.setEnabled(on)
            danmakuUiOn = on
        }
        // 手动重开时立即重载（工具栏开关后弹幕要马上回来，不等下次切集）
        if (danmakuUiOn) {
            val urls = prefs.enabledDanmakuUrls()
            if (urls.isNotEmpty()) {
                engine.setDanmakuList(emptyList())
                engineLoadFromApiMulti(urls, itemName, episodeIndex)
            }
        }
        // 显隐同步到当前渲染路径（GPU 每帧读 engine.enabled，AWT 面板按开关显隐）
        syncDanmakuVisibility()
    }
    /** 弹幕样式变化后重新应用（工具栏弹幕设置面板调用）；GPU/AWT 每帧读引擎设置，立即生效 */
    fun refreshDanmakuStyle() {
        applyDanmakuStyleToEngine(engine)
        syncDanmakuVisibility()
    }
    var mpvInitDone by remember(episodeId) { mutableStateOf(false) }

    // D 键直接开关弹幕（1:1 Android；输入框聚焦时不触发）
    // 按集键控：Unit 只注册一次会捕获首集 toggleDanmaku，切集后按 D
    // 重开弹幕会按首集剧名/集号重拉，弹幕串集。工具栏开关每集刷新
    // 回调不受影响，只有 D 键这条。
    androidx.compose.runtime.DisposableEffect(episodeId, episodeIndex, itemName) {
        val dispatcher = java.awt.KeyEventDispatcher { e ->
            if (e.id == java.awt.event.KeyEvent.KEY_PRESSED &&
                e.keyCode == java.awt.event.KeyEvent.VK_D &&
                !e.isControlDown && !e.isAltDown && !e.isMetaDown
            ) {
                val focusOwner =
                    java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
                if (focusOwner is javax.swing.text.JTextComponent) return@KeyEventDispatcher false
                javax.swing.SwingUtilities.invokeLater { toggleDanmaku() }
                return@KeyEventDispatcher true
            }
            false
        }
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
            .addKeyEventDispatcher(dispatcher)
        onDispose {
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
                .removeKeyEventDispatcher(dispatcher)
        }
    }


    // 取播放地址（urlRetryKey：错误层点"重试"时重拉）
    // 起播顺序：详情指定 id > 按剧存版本名找源 > 默认；切集时参数 id 已清、走按名找源。
    // 重试时 currentMediaSourceId 已有值（详情/按名/切版本命中过）就严格按它重取。
    var urlRetryKey by remember { mutableStateOf(0) }
    LaunchedEffect(episodeId, urlRetryKey) {
        try {
            val pickedId = currentMediaSourceId
            val urls: List<String> = when {
                pickedId.isNotEmpty() -> Repo.playbackUrlsForSource(episodeId, pickedId)
                seriesPickedVersionName.isNotEmpty() -> {
                    val byName = Repo.playbackUrlsForVersion(episodeId, seriesPickedVersionName)
                    if (byName != null && byName.urls.isNotEmpty()) {
                        setCurrentSource(byName.mediaSourceId)
                        byName.urls
                    } else {
                        Repo.playbackUrls(episodeId)
                    }
                }
                else -> Repo.playbackUrls(episodeId)
            }
            if (urls.isEmpty()) {
                urlError = "没有可用播放地址"
            } else {
                // 默认取址挑中的源也登记为当前源（版本弹窗画勾/上报用）
                if (currentMediaSourceId.isEmpty()) {
                    val resolved = com.muse.gomepc.emby.YambyClient.getResolvedSourceId(episodeId)
                    if (resolved.isNotEmpty()) setCurrentSource(resolved)
                }
                // 存完整候选列表：首个地址失败时自动切下一个（Static 兜底），不再只用 first() 后卡死
                videoUrls = urls
                videoUrlIndex = 0
                videoUrl = urls.first()
            }
            // 上报正在播放：放取地址之后异步发，不阻塞取地址/初始化。
            // play() 成功后 tryInitPlayer 还会再上报一次，本处只补首播的会话记录。
            val reportSource = currentMediaSourceId
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try { Repo.reportPlaying(episodeId, reportSource) } catch (_: Exception) { }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            urlError = "获取播放地址失败：${e.message?.take(120)}"
        }
    }

    // 取剧集列表已在上方（倒计时前面）声明，供自动跳集/工具栏上下集使用

    // 网速监测：用 mpv 的音视频码率估算
    var netSpeedText by remember(episodeId) { mutableStateOf("") }
    val netSpeedRef = remember { java.util.concurrent.atomic.AtomicReference("") }
    LaunchedEffect(videoUrl) {
        if (videoUrl == null) return@LaunchedEffect
        var lastPos = -1L; var lastAt = 0L
        while (true) {
            try {
                kotlinx.coroutines.delay(500)
                val pos = player.getPropertyLong("stream-pos") ?: -1L
                val now = System.currentTimeMillis()
                val measured = if (pos >= 0 && lastPos >= 0 && pos > lastPos && now > lastAt) (pos - lastPos) * 1000.0 / (now - lastAt) else 0.0
                if (pos >= 0) { lastPos = pos; lastAt = now }
                val total = measured.takeIf { it > 0 } ?: (player.getPropertyLong("cache-speed") ?: 0L).toDouble()
                com.muse.gomepc.player.DebugLog.d("UI", "网速 pos=$pos measured=$measured cache=${player.getPropertyLong("cache-speed")}")
                netSpeedText = if (total >= 0) {
                    when {
                        total > 1024 * 1024 -> "%.1f MB/s".format(total / 1024 / 1024)
                        total > 1024 -> "%.0f KB/s".format(total / 1024)
                        else -> "%.0f B/s".format(total)
                    }
                } else ""
                netSpeedRef.set(netSpeedText)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { break }
        }
    }

    LaunchedEffect(fileLoaded) {
        if (fileLoaded) {
            kotlinx.coroutines.delay(500)
            try { loadingTimerRef?.stop() } catch (_: Throwable) { }
            try { loadingWindowRef?.isVisible = false; loadingWindowRef?.dispose() } catch (_: Throwable) { }
            loadingWindowRef = null
        }
    }
    LaunchedEffect(initError, urlError) {
        if (initError != null || urlError != null) {
            try { loadingTimerRef?.stop() } catch (_: Throwable) { }
            try { loadingWindowRef?.isVisible = false; loadingWindowRef?.dispose() } catch (_: Throwable) { }
            loadingWindowRef = null
        }
    }
    DisposableEffect(episodeId) {
        onDispose {
            try { loadingTimerRef?.stop() } catch (_: Throwable) { }
            try { loadingWindowRef?.isVisible = false; loadingWindowRef?.dispose() } catch (_: Throwable) { }
        }
    }
    LaunchedEffect(netSpeedText) { loadingLabelRef?.text = if (netSpeedText.isBlank()) "加载中…" else "加载中…  $netSpeedText" }
    // canvas 有实际尺寸 + 拿到播放地址后才 init mpv（0x0 时无法渲染）
    // 监听器跟随当前 episode 的 player：切集时旧 player 销毁、新 player 重新挂监听
    var initializing by remember(episodeId) { mutableStateOf(false) }
    /**
     * 尝试下一个备用播放地址（首个 DirectStreamUrl 失败时自动切 Static 兜底）。
     * 返回 null = 已切到下一个地址并开始播放；返回错误信息 = 已无备用地址。
     * 注意：不改 videoUrl 状态（避免 LaunchedEffect(videoUrl) 重复 play），直接调 player.play。
     * 注意：必须定义在 setupPlayerListener 之前——Kotlin 局部函数不能前向引用。
     */
    fun tryAdvanceUrl(reason: String): String? {
        val list = videoUrls
        val next = videoUrlIndex + 1
        if (next >= list.size) {
            return "全部 ${list.size} 个播放地址均失败，最后错误：$reason"
        }
        videoUrlIndex = next
        playGenRef.incrementAndGet()
        fileLoaded = false
        initError = null
        urlError = null
        timePos = 0.0
        duration = 0.0
        val nextUrl = list[next]
        com.muse.gomepc.player.DebugLog.d("UI", "备用地址 ${next + 1}/${list.size} 开始播放（上一个失败：$reason）")
        val playErr = try {
            player.play(nextUrl)
        } catch (e: Throwable) {
            "play异常: ${e.message}"
        }
        if (playErr != null) {
            // 同步 play 失败：递归尝试再下一个
            return tryAdvanceUrl("play: $playErr")
        }
        playAttempt++
        return null
    }

    // 提取 listener 设置为函数，确保 tryInitPlayer 里也能调用（避免时序问题）
    fun setupPlayerListener(p: MpvPlayer) {
        p.listener = object : MpvPlayer.Listener {
            override fun onFileLoaded() {
                SwingUtilities.invokeLater { fileLoaded = true }
            }
            override fun onEndFile() {}
            override fun onEndFileReason(reason: Int) {
                // 只认自然播完（EOF=0）：手动切集(STOP)/退出(QUIT)/出错(ERROR)不触发自动跳集
                if (reason != com.muse.gomepc.player.MpvEndFileReason.EOF) return
                SwingUtilities.invokeLater {
                    com.muse.gomepc.player.DebugLog.d("UI", "END_FILE reason=0（自然播完）")
                    requestAutoAdvance("END_FILE")
                }
            }
            override fun onEndFileError(msg: String) {
                SwingUtilities.invokeLater {
                    // 主地址播放失败：自动尝试下一个备用地址；全部失败才显示真实错误
                    val advErr = tryAdvanceUrl(msg)
                    if (advErr != null) {
                        initError = advErr
                        com.muse.gomepc.player.DebugLog.d("UI", "全部播放地址失败: $advErr")
                    }
                }
            }
            override fun onError(msg: String) {
                SwingUtilities.invokeLater { initError = msg }
            }
            override fun onTimePos(sec: Double, dur: Double) {
                SwingUtilities.invokeLater {
                    // 1. 如果用户正在拖动，绝对不要让底层传来的旧进度覆盖 UI
                    if (dragging) return@invokeLater
                    // 2. 节流：避免高频更新卡UI
                    val now = System.currentTimeMillis()
                    if (now - lastTimePosUpdate.get() < 500) return@invokeLater
                    lastTimePosUpdate.set(now)
                    // 3. 严格的 NaN 和有效值保护
                    if (!sec.isNaN() && sec >= 0) {
                        timePos = sec
                        // 弹幕按播放进度对齐：把 timePos 喂给弹幕引擎
                        engineSetCurrentTime(sec.toFloat())
                    }
                    if (!dur.isNaN() && dur > 0) {
                        duration = dur
                    }
                }
            }
            override fun onPause(pausedState: Boolean) {
                SwingUtilities.invokeLater { paused = pausedState }
            }
            override fun onLog(prefix: String, level: String, text: String) {
                SwingUtilities.invokeLater {
                    mpvLogs.add("[$level][$prefix] $text")
                    if (mpvLogs.size > 50) mpvLogs.removeAt(0)
                }
            }
        }
    }
    // 播放时防息屏，暂停时恢复；息屏唤醒后音视频时钟错位会倍速追赶
    LaunchedEffect(episodeId, paused) {
        try { com.sun.jna.platform.win32.Kernel32.INSTANCE.SetThreadExecutionState(if (paused) -2147483648 else -2147483645) } catch (_: Throwable) { }
    }
    DisposableEffect(episodeId) {
        val p = player
        setupPlayerListener(p)
        onDispose {
            LiveGlass.unregister(p)
            // 上报停止（1:1 Android）：切集或退出时把当前进度同步到服务器。
            // 全文件仅此一处 reportStopped（旧的 runBlocking 版已删，避免重复上报+主线程网络卡顿）。
            // 用 timePosRef 取最新位置（直接读 timePos 是 DisposableEffect 创建时的旧值）。
            try {
                val ticks = (timePosRef.get() * 10_000_000).toLong()
                if (ticks > 0) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        try {
                            com.muse.gomepc.emby.YambyClient.reportStopped(episodeId, ticks, currentSourceRef.get())
                            val dur = durationRef.get()
                            if (dur > 0 && (dur - timePosRef.get() <= 180 || timePosRef.get() / dur > if (dur < 1200) 0.7 else 0.9)) {
                                com.muse.gomepc.emby.YambyClient.setPlayed(episodeId, true)
                            }
                        } catch (_: Throwable) { }
                    }
                    com.muse.gomepc.ui.Repo.updateEpisodeProgress(itemId, episodeId, ticks)
                }
            } catch (_: Throwable) { }
            // destroy 放后台线程：mpv_terminate_destroy + 事件线程 join(2000) 是同步阻塞，
            // 放组合线程会冻住新集的组合/布局/新 Canvas peer 创建，切集白白多等 2 秒+。
            // 旧 player 与新 player 是不同实例，mpv ctx 独立，后台销毁不影响新集 init。
            try { com.sun.jna.platform.win32.Kernel32.INSTANCE.SetThreadExecutionState(-2147483648) } catch (_: Throwable) { }
            Thread({
                try { p.destroy() } catch (_: Throwable) { }
            }, "mpv-destroy-$episodeId").apply { isDaemon = true; start() }
        }
    }

    // 尝试初始化播放器：canvas 和 videoUrl 都就绪且未初始化过才执行
    fun tryInitPlayer() {
        val canvas = pendingCanvas
        val url = videoUrl
        if (canvas == null || url == null) return
        // detached 的旧 Canvas（已从容器移除，如错误层隐藏 Canvas 后重试时序）：
        // 不要消费 guard，直接返回，等新 Canvas 回调触发 tryInitPlayer。
        // 若这里消费了 guard，新回调的 tryInitPlayer 会因 mpvInitDone=true 而早退，卡死。
        if (canvas.parent == null) return
        // 检查+置位必须原子化：canvas 回调（EDT）与 LaunchedEffect(videoUrl)（Main）可能同时进入，
        // 否则两个 init 线程并发，第二个会报 "already initialized" 并覆盖已成功的播放。
        val shouldStart = synchronized(initGuard) {
            if (mpvInitDone || initializing || canvas == null || url == null) false
            else {
                mpvInitDone = true
                initializing = true
                true
            }
        }
        if (!shouldStart) return
        // canvas 在 synchronized lambda 里判空，智能转换进不了 Thread lambda（两个不同 lambda），这里显式收窄为非空。
        val c = canvas ?: return
        com.muse.gomepc.player.DebugLog.d("UI", "开始初始化播放器, url=$url")
        Thread {
            // 画布就绪 + 初始化最多试 3 次：布局/peer 创建可能慢于 URL 返回，
            // 单次 300ms 等待不够，且失败后无任何自动重试时首播会永久卡在"无法播放"。
            // 失败只在 3 次都耗尽后才报 initError（错误层"重试"仍可手动再试）。
            var lastErr: String? = null
            var initOk = false
            var gpuFailed = false
            // 当前画布：等待期间若 pendingCanvas 换成新 Canvas（切集/重建），跟随新 Canvas，
            // 而不是拿旧 Canvas（peer 已销毁）空等——旧写法在此等 15 秒后报错（1.0.337 切集黑屏）。
            var cur = c
            for (attempt in 0..2) {
                // 跟随最新画布（切集时新 Canvas 回调已更新 pendingCanvas）
                val latest = pendingCanvas
                if (latest != null && latest !== cur) {
                    cur = latest
                    com.muse.gomepc.player.DebugLog.d("UI", "初始化跟随新画布")
                }
                // 等画布就绪：每 50ms 查一次，最多等 5s；画布被移除（detached）时立即退出，不空等。
                var waited = 0
                while (!cur.isDisplayable && waited < 5000 && cur.parent != null) {
                    try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                    waited += 50
                    // 等待期间画布切换：跟随新画布，重新等。
                    val l2 = pendingCanvas
                    if (l2 != null && l2 !== cur) { cur = l2; waited = 0 }
                }
                if (!cur.isDisplayable) {
                    lastErr = "视频画布未就绪（Canvas 未显示），请点重试"
                } else {
                    val wid: Long = try {
                        val id = Win32Util.nativeWindowId(cur)
                        if (id == 0L) {
                            lastErr = "视频画布句柄无效（wid=0），请点重试"
                            -1L
                        } else id
                    } catch (e: Throwable) {
                        lastErr = "wid: ${e.message}"
                        -1L
                    }
                    if (wid > 0) {
                        val err = try {
                            val prefs = com.muse.gomepc.emby.Prefs
                            var initErr: String? = null
                            if (gpuEligible && !gpuFailed && !player.isRenderApiMode) {
                                // GPU 弹幕层：libmpv D3D11 render API 同帧合成（gpu-next，不降画质）。
                                // 失败（旧 libmpv/D3D 不可用等）回退 wid + AWT 覆盖层，不静默降级。
                                val renderer = com.muse.gomepc.danmaku.GpuDanmakuRenderer(
                                    engine,
                                    { pendingCanvas },
                                    { player.timePos },
                                    { player.isPaused }
                                )
                                gpuRendererRef.set(renderer)
                                initErr = player.initRenderApi(
                                    renderer, hwdec = hwdec,
                                    cacheEnabled = prefs.cacheEnabled, cacheSizeGb = prefs.cacheSizeGb
                                )
                                if (initErr == null) {
                                    gpuActiveRef.set(true)
                                    com.muse.gomepc.player.DebugLog.d("Danmaku", "GPU 弹幕层已接管（render API 同帧合成）")
                                } else {
                                    gpuFailed = true
                                    gpuActiveRef.set(false)
                                    gpuRendererRef.set(null)
                                    com.muse.gomepc.player.DebugLog.d("Danmaku", "GPU 弹幕层不可用，回退 wid + AWT 覆盖层: $initErr")
                                    initErr = player.init(wid, vo = vo, hwdec = hwdec, cacheEnabled = prefs.cacheEnabled, cacheSizeGb = prefs.cacheSizeGb)
                                    if (initErr == null) {
                                        val c2 = cur
                                        javax.swing.SwingUtilities.invokeLater { createAwtOverlay(c2) }
                                    }
                                }
                            } else {
                                initErr = player.init(wid, vo = vo, hwdec = hwdec, cacheEnabled = prefs.cacheEnabled, cacheSizeGb = prefs.cacheSizeGb)
                                if (initErr == null && gpuFailed) {
                                    val c2 = cur
                                    javax.swing.SwingUtilities.invokeLater { createAwtOverlay(c2) }
                                }
                            }
                            initErr
                        } catch (e: Throwable) {
                            "init异常: ${e.message}"
                        }
                        if (err == null) {
                            initOk = true
                            break
                        }
                        lastErr = err
                    }
                }
                if (attempt < 2) {
                    com.muse.gomepc.player.DebugLog.d("UI", "初始化第 ${attempt + 1} 次失败（$lastErr），1s 后自动重试")
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                }
            }
            SwingUtilities.invokeLater {
                initializing = false
                if (!initOk) {
                    initError = lastErr ?: "播放器初始化失败"
                    // 初始化失败：mpvInitDone 复位，错误层"重试"按钮才能再次初始化
                    mpvInitDone = false
                    com.muse.gomepc.player.DebugLog.d("UI", "播放器初始化失败: $lastErr")
                } else {
                    inited = true
                    player.setVolume(volume.toDouble())
                    if (System.getProperty("ui.loop", "false") == "true") {
                        player.setLoop(true)
                    }
                    // 确保 listener 已设置（避免 DisposableEffect 时序问题导致 onTimePos 不回调）
                    try { setupPlayerListener(player) } catch (_: Throwable) { }
                    // 播放当前最新地址（重试可能已换地址，不用 init 时捕获的旧 url）；
                    // 若地址为空（重试已重置、正在重拉），不报错、不播放，等 LaunchedEffect(videoUrl) 触发 tryPlay。
                    val curUrl = videoUrl
                    if (curUrl == null) {
                        com.muse.gomepc.player.DebugLog.d("UI", "初始化成功但地址为空，等待重拉地址")
                        return@invokeLater
                    }
                    val playErr = try {
                        player.play(curUrl)
                    } catch (e: Throwable) {
                        "play异常: ${e.message}"
                    }
                    if (playErr != null) {
                        // 同步 play 失败：自动尝试下一个备用地址；全部失败才报真实错误。
                        // 不复位 mpvInitDone：播放器已初始化，重试应直接 play 而非重复 init。
                        val advErr = tryAdvanceUrl("play: $playErr")
                        if (advErr != null) initError = advErr
                    } else {
                        playAttempt++
                        com.muse.gomepc.player.DebugLog.d("UI", "开始播放")
                        // 上报开始播放（1:1 Android）
                        try {
                            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                                try {
                                    com.muse.gomepc.player.DebugLog.d("UI", "上报开始播放: episodeId=$episodeId")
                                    val err = com.muse.gomepc.emby.YambyClient.reportPlaying(episodeId, currentSourceRef.get())
                                    if (err != null) {
                                        com.muse.gomepc.player.DebugLog.d("UI", "上报开始播放失败: $err")
                                    } else {
                                        com.muse.gomepc.player.DebugLog.d("UI", "上报开始播放成功")
                                    }
                                } catch (e: Throwable) {
                                    com.muse.gomepc.player.DebugLog.d("UI", "上报开始播放异常: ${e.message}")
                                }
                            }
                        } catch (_: Throwable) { }
                    }
                }
            }
        }.start()
    }

    /**
     * 播放指定地址：播放器已初始化则直接 play；未初始化则走 tryInitPlayer（初始化成功后会播放当前地址）。
     * 供 LaunchedEffect(videoUrl) 与重试使用——已初始化的播放器绝不能再 init（会报 "already initialized"）。
     * 注意：必须定义在 tryInitPlayer 之后——Kotlin 局部函数不能前向引用。
     */
    fun tryPlay(url: String?) {
        if (url == null) return
        if (inited) {
            val playErr = try {
                player.play(url)
            } catch (e: Throwable) {
                "play异常: ${e.message}"
            }
            if (playErr != null) {
                val advErr = tryAdvanceUrl("play: $playErr")
                if (advErr != null) initError = advErr
            } else {
                playAttempt++
            }
            return
        }
        tryInitPlayer()
    }

    // ---------- 统一轨道应用：详情指定 > 每剧记忆 > 默认（1.0.568） ----------

    /** 语言码归一（照抄安卓 PlayerActivity.normalizeAudioLang）：去地区后缀、统一 3 字母后精确比较 */
    fun normalizeAudioLang(code: String): String {
        val base = code.trim().lowercase().substringBefore('-').substringBefore('_')
        return when (base) {
            "en" -> "eng"
            "zh", "zho", "cmn" -> "chi"
            "ja", "jp" -> "jpn"
            "ko" -> "kor"
            else -> base
        }
    }

    /** 音轨身份序号：ff-index 跨集稳定优先，旧 libmpv 无 ff-index 时回落 mpv id */
    fun MpvPlayer.TrackInfo.identityIndex(): Int = if (ffIndex >= 0) ffIndex else id

    /** 保存一次音轨选择：语言 + codec|声道|序号 双存（语言为空也存身份，否则切集回默认） */
    fun saveAudioPref(t: MpvPlayer.TrackInfo) {
        try {
            if (t.lang.isNotEmpty()) prefs.setAudioLangForSeries(seriesKey, t.lang)
            prefs.setAudioTrackForSeries(seriesKey, "${t.codec}|${t.channels}|${t.identityIndex()}")
        } catch (_: Exception) { }
    }

    /** 每剧音轨记忆：语言归一匹配优先 default 轨，不中再按 codec+声道唯一/序号兜底 */
    fun applyAudioMemory(audios: List<MpvPlayer.TrackInfo>): Boolean {
        val langPref = prefs.getAudioLangForSeries(seriesKey)
        if (langPref.isNotEmpty()) {
            val want = normalizeAudioLang(langPref)
            val sameLang = audios.filter { normalizeAudioLang(it.lang) == want }
            if (sameLang.isNotEmpty()) {
                val match = sameLang.firstOrNull { it.isDefault } ?: sameLang.first()
                if (player.setAudioTrack(match.id)) return true
            }
        }
        val identity = prefs.getAudioTrackForSeries(seriesKey)
        val parts = identity.split("|")
        if (parts.size == 3) {
            val channels = parts[1].toIntOrNull()
            val idx = parts[2].toIntOrNull()
            if (channels != null && idx != null) {
                val same = audios.filter { it.codec == parts[0] && it.channels == channels }
                if (same.isNotEmpty()) {
                    val match = if (same.size == 1) same.first()
                        else same.firstOrNull { it.identityIndex() == idx } ?: same.first()
                    if (player.setAudioTrack(match.id)) return true
                }
            }
        }
        return false
    }

    /** 字幕每剧记忆（lang||title 全串精确匹配）> 默认简中 */
    fun applySubMemoryOrDefault(subs: List<MpvPlayer.TrackInfo>) {
        val sig = prefs.getManualSubTrack(seriesKey)
        if (sig.isNotEmpty()) {
            val match = subs.firstOrNull { "${it.lang}||${it.title}" == sig && !it.external }
            if (match != null && player.setSubtitleTrack(match.id)) return
        }
        player.selectDefaultChineseSubtitle()
    }

    /**
     * 外挂字幕管线（只详情入口）：下载（1MB 上限在 YambyClient）→ BOM 转 UTF-8 →
     * 写临时文件 sub-add select 置手动标志；失败提示并回落默认简中。
     * 代际校验：切集/切版本/手动选轨后过期结果一律作废。
     */
    fun launchExternalSubtitle(index: Int, codec: String, gen: Int) {
        val epAtStart = episodeId
        navScope.launch {
            try {
                val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val bytes = com.muse.gomepc.emby.YambyClient.downloadSubtitleBytes(epAtStart, index)
                    val text = when {
                        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
                            String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
                        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
                            String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
                        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() ->
                            String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
                        else -> String(bytes, Charsets.UTF_8)
                    }
                    if (text.isBlank()) throw Exception("外挂字幕解析为空")
                    val ext = when (codec.lowercase()) {
                        "ass" -> "ass"; "ssa" -> "ssa"; "vtt" -> "vtt"; else -> "srt"
                    }
                    val f = java.io.File.createTempFile("gome-extsub-", ".$ext")
                    f.writeText(text, Charsets.UTF_8)
                    f.deleteOnExit()
                    f
                }
                if (gen != playGenRef.get() || currentEpRef.get() != epAtStart) return@launch
                if (manualPickedGenRef.get() == gen) return@launch
                if (!player.addExternalSubtitle(file.absolutePath)) throw Exception("sub-add 失败")
                com.muse.gomepc.player.DebugLog.d("UI", "外挂字幕已加载 index=$index codec=$codec")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (gen == playGenRef.get() && currentEpRef.get() == epAtStart) {
                    playerHint = "外挂字幕加载失败（${e.message?.take(60)}），已使用默认中文字幕"
                    player.selectDefaultChineseSubtitle()
                }
            }
        }
    }

    /** fileLoaded 后统一应用音轨/字幕（详情指定 > 每剧记忆 > 默认）；轨道未就绪时重试 */
    suspend fun applyTracksOnFileLoaded(gen: Int) {
        repeat(8) { attempt ->
            if (gen != playGenRef.get()) return
            if (manualPickedGenRef.get() == gen) return
            val tracks = player.listTracks()
            if (tracks.isNotEmpty()) {
                val audios = tracks.filter { it.type == "audio" }
                val subs = tracks.filter { it.type == "sub" }
                // 音轨：详情 Index 按 ff-index 匹配，命中补身份；未命中走记忆，再不行留默认轨
                if (detailAudioIndex >= 0) {
                    val match = audios.firstOrNull { it.ffIndex == detailAudioIndex }
                    detailAudioIndex = -1
                    if (match != null) {
                        if (player.setAudioTrack(match.id)) saveAudioPref(match)
                    } else if (!applyAudioMemory(audios)) {
                        playerHint = "音轨不存在，未切换，已保留默认音轨"
                    }
                } else {
                    applyAudioMemory(audios)
                }
                // 字幕：外挂走下载管线；详情 Index 按 ff-index 匹配；关闭直关；其余记忆 > 默认简中
                when {
                    detailSubExternal -> {
                        val idx = detailSubExternalIndex
                        val codec = detailSubExternalCodec
                        detailSubExternal = false
                        detailSubExternalIndex = -1
                        detailSubExternalCodec = ""
                        detailSubtitleIndex = -2
                        if (idx >= 0) launchExternalSubtitle(idx, codec, gen)
                        else {
                            playerHint = "外挂字幕信息不完整，已使用默认中文字幕"
                            applySubMemoryOrDefault(subs)
                        }
                    }
                    detailSubtitleIndex == -1 -> {
                        detailSubtitleIndex = -2
                        player.setSubtitleTrack(-1)
                    }
                    detailSubtitleIndex >= 0 -> {
                        val want = detailSubtitleIndex
                        detailSubtitleIndex = -2
                        val match = subs.firstOrNull { it.ffIndex == want }
                        if (match != null) {
                            player.setSubtitleTrack(match.id)
                        } else {
                            playerHint = "所选字幕不存在，已使用默认中文字幕"
                            applySubMemoryOrDefault(subs)
                        }
                    }
                    else -> applySubMemoryOrDefault(subs)
                }
                return
            }
            if (attempt < 7) kotlinx.coroutines.delay(400)
        }
        // 轨道一直没出来：至少走默认简中（内部自动选字幕也会兜底）
        if (gen == playGenRef.get() && manualPickedGenRef.get() != gen) {
            player.selectDefaultChineseSubtitle()
        }
    }

    /** 工具栏手动选音轨：切轨 + 双存每剧记忆 */
    fun onManualAudioPicked(t: MpvPlayer.TrackInfo) {
        manualPickedGenRef.set(playGenRef.get())
        if (player.setAudioTrack(t.id)) saveAudioPref(t)
    }

    /** 工具栏手动选字幕：切轨 + 存签名；关闭清记忆；lang/title 双空不写 */
    fun onManualSubtitlePicked(t: MpvPlayer.TrackInfo?) {
        manualPickedGenRef.set(playGenRef.get())
        if (t == null) {
            player.setSubtitleTrack(-1)
            prefs.setManualSubTrack(seriesKey, "")
        } else if (player.setSubtitleTrack(t.id)) {
            if (t.lang.isNotEmpty() || t.title.isNotEmpty()) {
                prefs.setManualSubTrack(seriesKey, "${t.lang}||${t.title}")
            }
        }
    }

    /**
     * 切版本：严格取新源地址（不命中报错、不 Static 冒充），双写 picked id/名并同步内存，
     * 同一 mpv 实例 play 新址，fileLoaded 后 seek 回原位置、恢复暂停态，
     * 音轨字幕按每剧记忆重应用（详情指定/外挂不带），reportPlaying 新源。
     */
    fun switchVersion(srcId: String, srcName: String, desc: String) {
        if (switchingVersion || srcId.isEmpty() || srcId == currentMediaSourceId) return
        switchingVersion = true
        val resumePos = timePosRef.get()
        val wasPaused = player.isPaused
        navScope.launch {
            try {
                val urls = Repo.playbackUrlsForSource(episodeId, srcId)
                if (urls.isEmpty()) throw Exception("没有可用播放地址")
                prefs.setPickedSourceId(episodeId, srcId)
                prefs.setPickedSourceName(seriesKey, srcName)
                seriesPickedVersionName = srcName
                setCurrentSource(srcId)
                detailAudioIndex = -1
                detailSubtitleIndex = -2
                detailSubExternal = false
                detailSubExternalIndex = -1
                detailSubExternalCodec = ""
                videoUrls = urls
                videoUrlIndex = 0
                pendingVersionSeek = resumePos
                pendingVersionPaused = wasPaused
                resumeApplied = true
                playGenRef.incrementAndGet()
                fileLoaded = false
                duration = 0.0
                initError = null
                urlError = null
                // 不改 videoUrl 状态（避免 LaunchedEffect(videoUrl) 重复 play），同实例直接 play
                val playErr = try {
                    player.play(urls.first())
                } catch (e: Throwable) {
                    "play异常: ${e.message}"
                }
                if (playErr != null) {
                    val advErr = tryAdvanceUrl("play: $playErr")
                    if (advErr != null) {
                        initError = advErr
                        switchingVersion = false
                        pendingVersionSeek = null
                    }
                } else {
                    playAttempt++
                }
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    try { Repo.reportPlaying(episodeId, srcId) } catch (_: Exception) { }
                }
                playerHint = "已切换：$desc"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                switchingVersion = false
                playerHint = "切换版本失败：${e.message?.take(80)}"
            }
        }
    }

    /** 版本弹窗：现取 PlaybackInfo 列 MediaSource（Name+WxH，当前勾），点新源切版本 */
    fun showVersionDialog(anchor: java.awt.Component) {
        if (Repo.demoMode) {
            playerHint = "演示模式无版本信息"
            return
        }
        navScope.launch {
            try {
                val json = com.muse.gomepc.emby.YambyClient.getPlaybackInfoJson(episodeId)
                val sources = json.optJSONArray("MediaSources")
                if (sources == null || sources.length() == 0) {
                    playerHint = "无版本信息"
                    return@launch
                }
                val curId = currentMediaSourceId.ifEmpty {
                    com.muse.gomepc.emby.YambyClient.getResolvedSourceId(episodeId)
                }
                val rows = (0 until sources.length()).map { idx ->
                    val src = sources.getJSONObject(idx)
                    val name = src.optString("Name", "")
                    var desc = name
                    val streams = src.optJSONArray("MediaStreams")
                    if (streams != null) {
                        for (j in 0 until streams.length()) {
                            val st = streams.getJSONObject(j)
                            if (st.optString("Type") == "Video") {
                                val w = st.optInt("Width", 0)
                                val h = st.optInt("Height", 0)
                                if (w > 0 && h > 0) desc = "$name ${w}x$h"
                                break
                            }
                        }
                    }
                    if (desc.isEmpty()) desc = "版本 ${idx + 1}"
                    val srcId = src.optString("Id", "")
                    PlayerGlassCard.Row(
                        label = desc,
                        checked = srcId.isNotEmpty() && srcId == curId,
                        action = { switchVersion(srcId, name, desc) }
                    )
                }
                SwingUtilities.invokeLater {
                    PlayerGlassCard.showRows(owner, "版本", rows, width = 300, anchor = anchor)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                playerHint = "取版本失败"
            }
        }
    }

    /**
     * 错误层"重试"：统一重拉地址，新地址到达后 LaunchedEffect(videoUrl) 经 tryPlay 处理。
     * 注意：绝不能把 mpvInitDone 复位后调 tryInitPlayer——播放器若已初始化（init 成功、play 失败），
     * 再 init 会报 "already initialized"，重试永远失败（1.0.335 前的 bug）。已初始化时 tryPlay 会直接 play。
     */
    fun retryPlayback() {
        initError = null
        urlError = null
        fileLoaded = false
        videoUrls = emptyList()
        videoUrlIndex = 0
        videoUrl = null
        urlRetryKey++
        // 不直接调 tryInitPlayer：地址尚未拉回，tryInitPlayer 会因 url 为空早退；
        // 新地址到达后 LaunchedEffect(videoUrl) 会触发 tryPlay（已初始化则直接 play，未初始化则 init）。
    }

    // 文件加载完成后统一应用轨道（详情 > 每剧记忆 > 默认）
    LaunchedEffect(fileLoaded) {
        if (!fileLoaded) return@LaunchedEffect
        try {
            applyTracksOnFileLoaded(playGenRef.get())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { }
    }

    // 切版本恢复：新文件加载后 seek 回原位置、恢复暂停态（等 duration 就绪，最多 3 秒）
    LaunchedEffect(fileLoaded) {
        if (!fileLoaded) return@LaunchedEffect
        val target = pendingVersionSeek ?: return@LaunchedEffect
        var waited = 0
        while (duration <= 0 && waited < 3000) {
            kotlinx.coroutines.delay(100)
            waited += 100
        }
        if (pendingVersionSeek != target) return@LaunchedEffect
        pendingVersionSeek = null
        switchingVersion = false
        if (target > 0) {
            player.seek(if (duration > 0) target.coerceAtMost(duration) else target)
            engineOnSeek()
        }
        player.setPaused(pendingVersionPaused)
        paused = pendingVersionPaused
    }

    // videoUrl 就绪后尝试播放（canvas 可能先就绪）：已初始化则直接 play，未初始化则 init 后播放
    LaunchedEffect(videoUrl) {
        tryPlay(videoUrl)
        // 兜底：Canvas 就绪回调若一直没触发，pendingCanvas 恒为 null（或持有已移除的旧 Canvas），
        // tryInitPlayer 会静默早退、永不报错。切集时新 Canvas 创建/布局可能慢于 500ms，
        // 原 500ms 就报错且报错后 VideoCanvasArea 被移除、Canvas 永不再创建（1.0.568 切集失败）。
        // 改最长等 10s 轮询，Canvas 可用即触发初始化，超时才给真实错误。
        if (videoUrl != null && (pendingCanvas == null || pendingCanvas?.parent == null)) {
            var waited = 0
            while (waited < 10000 && videoUrl != null && initError == null && urlError == null &&
                (pendingCanvas == null || pendingCanvas?.parent == null)) {
                kotlinx.coroutines.delay(250)
                waited += 250
            }
            if (videoUrl != null && initError == null && urlError == null) {
                if (pendingCanvas == null || pendingCanvas?.parent == null) {
                    initError = "视频画布未创建（Canvas 未就绪），请点重试"
                } else {
                    tryInitPlayer()
                }
            }
        }
    }

    // 初始化看门狗：init 线程若卡死（mpv_initialize 挂起）或静默死亡，20s 后给真实错误，不静默卡死
    LaunchedEffect(initializing) {
        if (!initializing) return@LaunchedEffect
        kotlinx.coroutines.delay(20000)
        if (initializing) {
            initializing = false
            mpvInitDone = false
            initError = "播放器初始化超时（20s），请点重试"
        }
    }

    // FILE_LOADED 看门狗：play() 已调用但 15s 内未收到 FILE_LOADED（地址无响应/网络挂起），
    // 自动切下一个备用地址；全部失败才报真实错误，不静默黑屏。
    LaunchedEffect(playAttempt) {
        if (playAttempt == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(15000)
        if (!fileLoaded && initError == null && urlError == null) {
            val advErr = tryAdvanceUrl("等待视频加载超时（15s），地址无响应")
            if (advErr != null) initError = advErr
        }
    }

    // 定期上报播放进度（1:1 Android：每10秒上报一次）
    LaunchedEffect(episodeId) {
        while (true) {
            try {
                kotlinx.coroutines.delay(10_000)
                try {
                    if (inited && initError.isNullOrEmpty()) {
                        val ticks = (timePos * 10_000_000).toLong()
                        val isPaused = paused
                        try {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                val err = com.muse.gomepc.emby.YambyClient.reportProgress(episodeId, ticks, isPaused, currentSourceRef.get())
                                if (err != null) {
                                    com.muse.gomepc.player.DebugLog.d("UI", "定期上报进度失败: $err")
                                } else {
                                    com.muse.gomepc.player.DebugLog.d("UI", "定期上报进度成功: ticks=$ticks")
                                }
                            }
                            // 同步更新本地剧集缓存（详情页只刷新进度用，不依赖退出时上报）
                            try {
                                com.muse.gomepc.ui.Repo.updateEpisodeProgress(itemId, episodeId, ticks)
                            } catch (_: Exception) { }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            com.muse.gomepc.player.DebugLog.d("UI", "定期上报进度异常: ${e.message}")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) { }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) { }
        }
    }

    // 退出播放器时隐藏工具栏（单例复用，不销毁）
    DisposableEffect(Unit) {
        onDispose {
            // 退出播放器必须关掉所有播放器面板（弹幕设置/选集/菜单弹窗）
            try { PlayerGlassCard.dismiss() } catch (_: Throwable) { }
            try { EpisodePanel.dismissCurrent() } catch (_: Throwable) { }
            try { FrostedPopup.dismissCurrent() } catch (_: Throwable) { }
            try {
                ToolbarWindowManager.hide()
                com.muse.gomepc.player.DebugLog.d("UI", "工具栏已隐藏")
            } catch (_: Throwable) { }
        }
    }

    // 稳定回调：remember 固定实例，防止父重构导致 Canvas 重建

    // 浮动工具栏 root（切集时复用刷新回调）
    var toolbarRoot by remember { mutableStateOf<javax.swing.JFrame?>(null) }
    /** 刷新浮动工具栏（首建/切集时调用；单例窗口只更新回调与 player 引用） */
    fun refreshToolbar() {
        val root = toolbarRoot ?: return
        ToolbarWindowManager.show(
        owner = root,
        player = player,
        itemName = itemName,
        getTopTitle = {
            episodeList.find { it.id == episodeId }?.name?.takeIf { it.isNotBlank() } ?: itemName
        },
        onBack = {
            // 返回前先把当前进度写进本地缓存（详情页直接读，不等退出上报）
            try {
                val ticks = (timePosRef.get() * 10_000_000).toLong()
                if (ticks > 0) {
                    com.muse.gomepc.ui.Repo.updateEpisodeProgress(itemId, episodeId, ticks)
                }
            } catch (_: Exception) { }
            // 立即隐藏弹幕窗口，不等 DisposableEffect
            try {
                danmakuWindowRef?.isVisible = false
            } catch (_: Throwable) { }
            onBack()
        },
        onFullscreen = { onFullscreen() },
        isVisibleState = { toolbarVisibleFlag.get() },
        getPaused = { paused },
        getTimePos = { if (dragging) dragPos.toDouble() else timePos },
        getDuration = { duration },
        onSeek = { player.seek(it); engineOnSeek(); countdownResetKey++ },
        getNetSpeed = { netSpeedText },
        onToggleDanmaku = { toggleDanmaku() },
        isDanmakuEnabled = { danmakuUiOn },
        onDanmakuSearch = { kw ->
            val url = prefs.enabledDanmakuUrls().firstOrNull()
            if (url != null) {
                engine.loadFromApi(url, kw)
                if (!engine.isDanmakuOn()) {
                    prefs.danmakuDisabled = false
                    engine.setEnabled(true)
                    danmakuUiOn = true
                }
                syncDanmakuVisibility()
            }
        },
        onDanmakuImport = { text ->
            val n = engine.importFromText(text)
            if (n > 0 && !engine.isDanmakuOn()) {
                prefs.danmakuDisabled = false
                engine.setEnabled(true)
                danmakuUiOn = true
            }
            if (n > 0) syncDanmakuVisibility()
            n
        },
        onDanmakuStyleChanged = { refreshDanmakuStyle() },
        onPrev = if (onSwitchEpisode != null) {
            {
                val curIdx = episodeList.indexOfFirst { it.id == episodeId }
                val prev = if (curIdx > 0) episodeList.getOrNull(curIdx - 1) else null
                // episodeIndex 统一 1-based：传 UiEpisode.index，不是 0-based 位置
                if (prev != null) onSwitchEpisode(prev.id, prev.index, prev.playTicks / 10_000_000.0)
            }
        } else null,
        onNext = if (onSwitchEpisode != null) {
            {
                val curIdx = episodeList.indexOfFirst { it.id == episodeId }
                val next = if (curIdx >= 0) episodeList.getOrNull(curIdx + 1) else null
                if (next != null) onSwitchEpisode(next.id, next.index, next.playTicks / 10_000_000.0)
            }
        } else null,
        onPlaylist = if (onSwitchEpisode != null && episodeList.isNotEmpty()) {
            {
                javax.swing.SwingUtilities.invokeLater {
                    val infos = episodeList.map {
                        EpisodePanel.EpisodeInfo(
                            id = it.id, index = it.index, name = it.name,
                            width = it.width, height = it.height,
                            durationTicks = it.runTicks, sizeBytes = it.sizeBytes,
                            playTicks = it.playTicks
                        )
                    }
                    val curPos = infos.indexOfFirst { it.id == episodeId }.takeIf { it >= 0 } ?: 0
                    EpisodePanel(root, infos, curPos) { ep, idx ->
                        // EpisodePanel 回调的 idx 是 0-based 位置，传回的 episodeIndex 用 ep.index（1-based）
                        onSwitchEpisode(ep.id, ep.index, ep.playTicks / 10_000_000.0)
                    }.show()
                }
            }
        } else null,
        onVersion = { anchor -> showVersionDialog(anchor) },
        onAudioTrackPicked = { t -> onManualAudioPicked(t) },
        onSubtitleTrackPicked = { t -> onManualSubtitlePicked(t) },
        getVolume = { volume },
        onVolumeChange = { volume = it }
        )
    }
    // 切集：仅刷新浮动工具栏（新 player/新上下集回调）。
    // 播放状态（videoUrl/mpvInitDone/initError/timePos 等）已由 remember(episodeId)
    // 在重组时原子重置，不再用一个并发的 LaunchedEffect 重置——旧写法里重置与取地址
    // 两个 LaunchedEffect(episodeId) 并发，取地址先完成再被重置清掉 videoUrl 时切集永不播放。
    LaunchedEffect(episodeList) { if (episodeList.isNotEmpty()) refreshToolbar() }
    LaunchedEffect(episodeId) {
        controlsVisible = true
        toolbarVisibleFlag.set(true)
        lastInteraction.set(System.currentTimeMillis())
        refreshToolbar()
    }

    val onCanvasReadyStable = remember(player, episodeId) {
        { canvas: java.awt.Canvas ->
            try {
                val root = javax.swing.SwingUtilities.getRoot(owner) as? javax.swing.JFrame
                    ?: owner as? javax.swing.JFrame
                if (root != null) {
                    canvasRootRef.set(root)
                    // 切集：旧 AWT 覆盖层与旧 GPU 渲染层先停，避免与新集同时 step 同一引擎
                    disposeAwtOverlay()
                    try { gpuRendererRef.getAndSet(null)?.detach() } catch (_: Throwable) { }
                    gpuActiveRef.set(false)
                    // 非 GPU 路径（非 Windows / 用户改了 vo）立即建 AWT 覆盖层；
                    // GPU 路径等 tryInitPlayer 结果：成功不建，失败回退时再建。
                    // 先黑屏转圈网速，之后再建弹幕工具栏
                    try {
                        // 单例：重复回调先关旧加载窗再建，旧窗引用被覆盖后
                        // 无人关闭会整屏黑盖住画面。已 fileLoaded 不再显示。
                        try { loadingTimerRef?.stop() } catch (_: Throwable) { }
                        try { loadingWindowRef?.isVisible = false; loadingWindowRef?.dispose() } catch (_: Throwable) { }
                        loadingWindowRef = null
                        if (!fileLoadedRef.get()) {
                        val lw = javax.swing.JWindow(root)
                        lw.focusableWindowState = false
                        lw.background = java.awt.Color.BLACK
                        val label = javax.swing.JLabel("加载中…", javax.swing.SwingConstants.CENTER)
                        label.foreground = java.awt.Color.WHITE
                        label.font = java.awt.Font("SansSerif", java.awt.Font.PLAIN, 20)
                        lw.contentPane.background = java.awt.Color.BLACK
                        var angle = 0.0
                        val spinner = object : javax.swing.JPanel() {
                            override fun paintComponent(g: java.awt.Graphics) {
                                super.paintComponent(g)
                                val g2 = g as java.awt.Graphics2D
                                g2.color = java.awt.Color.WHITE
                                g2.stroke = java.awt.BasicStroke(4f)
                                g2.drawArc(width / 2 - 16, height / 2 - 62, 32, 32, angle.toInt(), 270)
                            }
                        }
                        spinner.background = java.awt.Color.BLACK
                        spinner.layout = java.awt.BorderLayout()
                        spinner.add(label, java.awt.BorderLayout.CENTER)
                        lw.contentPane.add(spinner)
                        val loc = canvas.locationOnScreen
                        lw.setBounds(loc.x, loc.y, canvas.width, canvas.height)
                        lw.isVisible = true
                        loadingWindowRef = lw
                        loadingLabelRef = label
                        var dots = 0
                        val t = javax.swing.Timer(16) {
                            // 自查关闭：不只等 LaunchedEffect 边沿，fileLoaded
                            // 已 true 时加载窗自己关，不黑屏盖画面。
                            if (fileLoadedRef.get()) {
                                try { loadingTimerRef?.stop() } catch (_: Throwable) { }
                                try { lw.isVisible = false; lw.dispose() } catch (_: Throwable) { }
                                if (loadingWindowRef === lw) loadingWindowRef = null
                                return@Timer
                            }
                            angle = (angle - 5.76 + 360) % 360
                            spinner.repaint()
                            dots = ((System.currentTimeMillis() / 500) % 4).toInt()
                            val speed = netSpeedRef.get()
                            label.text = "加载中" + ".".repeat(dots) + if (speed.isBlank()) "" else "  $speed"
                            try {
                                val l2 = canvas.locationOnScreen
                                lw.setBounds(l2.x, l2.y, canvas.width, canvas.height)
                            } catch (_: Throwable) { }
                        }
                        t.start()
                        loadingTimerRef = t
                        }
                    } catch (_: Throwable) { }
                    javax.swing.Timer(400) {
                        if (!canvas.isShowing) return@Timer
                        if (!gpuEligible) createAwtOverlay(canvas)
                        toolbarRoot = root
                        refreshToolbar()
                    }.apply { isRepeats = false; start() }
                }
            } catch (_: Throwable) { }
            pendingCanvas = canvas
            // 注册给玻璃面板活模糊：面板按 Canvas 坐标从 mpv 取帧裁区域
            LiveGlass.register(player, canvas)
            tryInitPlayer()
        }
    }

    // 视频全屏，顶栏/底栏浮在上面（工具栏显隐不改变视频尺寸）
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // 视频区独立组件：不受 controlsVisible 重构影响，防止 HWND 顶层压死 UI。
        // 失败时移除 Canvas：Canvas 是 AWT heavyweight，永远压在 Compose 轻量级内容之上，
        // 错误层即使在它之后绘制也会被盖住，用户只看到黑屏。移除后错误层可见；
        // 点“重试”清掉错误后 VideoCanvasArea 重新进入组合，新建 Canvas 再 init。
        if (initError == null && urlError == null) {
            VideoCanvasArea(
                episodeId = episodeId,
                controlsVisibleState = controlsVisibleState,
                lastInteraction = lastInteraction,
                onCanvasReadyOnce = onCanvasReadyStable,
            )
        }

        // 悬浮按钮改 AWT JWindow（Compose 覆盖层被 heavyweight Canvas 压住，1.0.568
        // 实机剩余 1:11 片尾标记按钮不出现）；此处只组装按钮清单，窗口同步见 overlayBtnsRef。
        @Suppress("UNUSED_EXPRESSION") skipMarkVersion
        val showIntroMark = !isMovie && timePos < 180 && timePos >= 0
        val showOutroMark = !isMovie && duration > 0 && (duration - timePos) < 180 && (duration - timePos) >= 0
        val hintText = playerHint ?: autoNextHint
        overlayBtnsRef.set(buildList {
            // 返回钮（安卓 btnBack 顶栏左 marginStart16+padding8=24，52x32“返回”）
            add(OverlayBtn("返回", bottomEnd = false, bottomOffset = 0, style = OverlayStyle.MARK,
                topOffset = 8, followControls = true) {
                try {
                    val ticks = (timePosRef.get() * 10_000_000).toLong()
                    if (ticks > 0) Repo.updateEpisodeProgress(itemId, episodeId, ticks)
                } catch (_: Exception) { }
                try { danmakuWindowRef?.isVisible = false } catch (_: Throwable) { }
                onBack()
            })
            // 标记按钮进度条上方左右端（安卓 btnIntroMark start|top“片头”/
            // btnOutroMark end|top“片尾”52x32），背板毛玻璃
            if (showIntroMark) {
                val curIntroSet = prefs.getSkipIntroSec(seriesKey) > 0
                add(OverlayBtn("片头", bottomEnd = false, bottomOffset = 12, style = OverlayStyle.MARK,
                    followControls = true, alphaFrac = if (curIntroSet) 1f else 0.7f) {
                    val cur = prefs.getSkipIntroSec(seriesKey)
                    if (cur > 0) {
                        prefs.setSkipIntroSec(seriesKey, 0)
                        playerHint = "已取消片头跳过"
                    } else {
                        val sec = timePosRef.get().toInt().coerceAtLeast(0)
                        if (sec <= 0) playerHint = "当前时间太靠前，无法设为片头"
                        else {
                            prefs.setSkipIntroSec(seriesKey, sec)
                            introSkipped = false
                            playerHint = "已设片头跳过：${formatTime(sec.toDouble())}"
                        }
                    }
                    skipMarkVersion++
                })
            }
            if (showOutroMark) {
                val curOutroSet = prefs.getSkipOutroSec(seriesKey) > 0
                add(OverlayBtn("片尾", bottomEnd = true, bottomOffset = 12, style = OverlayStyle.MARK,
                    followControls = true, alphaFrac = if (curOutroSet) 1f else 0.7f) {
                    val cur = prefs.getSkipOutroSec(seriesKey)
                    if (cur > 0) {
                        prefs.setSkipOutroSec(seriesKey, 0)
                        playerHint = "已取消片尾跳过"
                    } else {
                        val remain = (duration - timePosRef.get()).toInt().coerceAtLeast(0)
                        if (remain <= 0 || duration <= 0) playerHint = "无法获取剩余时间"
                        else {
                            prefs.setSkipOutroSec(seriesKey, remain)
                            playerHint = "已设片尾跳过：剩余${formatTime(remain.toDouble())}"
                        }
                    }
                    skipMarkVersion++
                })
            }
            if (showSkipIntro) add(OverlayBtn("跳过片头", bottomEnd = true, bottomOffset = 120) {
                val target = skipIntroTarget
                if (target != null) {
                    player.seek(target)
                    engineOnSeek()
                    countdownResetKey++
                    showSkipIntro = false
                }
            })
            if (showNextEp) {
                val label = when {
                    outroIsExit && nextEpCountdown > 0 -> "退出播放器 ($nextEpCountdown)"
                    outroIsExit -> "退出播放器"
                    nextEpCountdown > 0 -> "跳到下一集 ($nextEpCountdown)"
                    else -> "跳到下一集"
                }
                add(OverlayBtn(label, bottomEnd = true, bottomOffset = 120) {
                    if (outroIsExit) {
                        exitPlayerAsLastEpisodeFinished()
                    } else {
                        outroDismissed[episodeId] = true
                        showNextEp = false
                        requestAutoAdvance("点击")
                    }
                })
            }
            if (hintText != null) add(OverlayBtn(hintText, bottomEnd = true, bottomOffset = 150, center = true, style = OverlayStyle.HINT))
        })

        // 旧 Compose 顶/底控制条已删（James 实机双层叠加）：控制栏只留 AwtToolbarPanel 一层

        // 失败常驻错误层：之前失败只在顶栏显示一行小红字，控制条自动隐藏后用户看不到且无重试入口
        if (initError != null || urlError != null) {
            Box(
                Modifier.fillMaxSize().background(Color(0xB3000000)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(32.dp)
                ) {
                    Text(
                        urlError ?: "播放器初始化失败：$initError",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(16.dp))
                    Row {
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF2F6FED))
                                .clickable { retryPlayback() }
                                .padding(horizontal = 24.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("重试", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(12.dp))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF555555))
                                .clickable(onClick = onBack)
                                .padding(horizontal = 24.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("返回", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        // mpv 日志浮层（诊断用）
        if (showLogs) {
            Box(
                Modifier.fillMaxSize().background(Color(0xCC000000)).clickable { showLogs = false }
            ) {
                Column(Modifier.fillMaxSize().padding(24.dp)) {
                    Text("mpv 日志（点击关闭）", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "URL: ${videoUrl?.take(120) ?: "null"}",
                        color = Color(0xFF88CCFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                    Text(
                        "fileLoaded: $fileLoaded, inited: $inited",
                        color = Color(0xFF88CCFF),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                    if (initError != null) {
                        Text(
                            "initError: $initError",
                            color = Color(0xFFFF8888),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    if (urlError != null) {
                        Text(
                            "urlError: $urlError",
                            color = Color(0xFFFF8888),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                    // URL 连通性测试
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier.padding(vertical = 4.dp),
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                    ) {
                        Text(
                            "测试URL连通",
                            color = Color.White,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .background(Color(0xFF555555), androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                                .clickable {
                                    urlTestResult = "测试中..."
                                    val testUrl = videoUrl
                                    kotlin.concurrent.thread {
                                        val result = try {
                                            if (testUrl == null) throw Exception("URL为空")
                                            val conn = java.net.URL(testUrl).openConnection() as java.net.HttpURLConnection
                                            conn.requestMethod = "HEAD"
                                            conn.connectTimeout = 8000
                                            conn.readTimeout = 8000
                                            val code = conn.responseCode
                                            val len = conn.getHeaderField("Content-Length") ?: "未知"
                                            "HTTP $code, 长度: $len"
                                        } catch (e: Exception) {
                                            "失败: ${e.message}"
                                        }
                                        javax.swing.SwingUtilities.invokeLater {
                                            urlTestResult = result
                                        }
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                        Text(
                            "测公网视频",
                            color = Color.White,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .background(Color(0xFF555555), androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                                .clickable {
                                    // 用公网示例视频测试 mpv 本体
                                    val testUrl = "https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_1MB.mp4"
                                    val err = player.play(testUrl)
                                    urlTestResult = if (err != null) "公网测试 play 失败: $err" else "已发送公网视频，看 fileLoaded 变不变"
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                        if (urlTestResult != null) {
                            Text(
                                urlTestResult!!,
                                color = Color(0xFF88CCFF),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize()) {
                        items(mpvLogs.size) { i ->
                            Text(
                                mpvLogs[i],
                                color = Color(0xFFCCCCCC),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
