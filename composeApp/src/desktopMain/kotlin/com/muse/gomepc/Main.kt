package com.muse.gomepc

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.muse.gomepc.emby.Prefs
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import com.muse.gomepc.ui.CustomTitleBar
import com.muse.gomepc.ui.DetailScreen
import com.muse.gomepc.ui.FavoritesScreen
import com.muse.gomepc.ui.GomeTheme
import com.muse.gomepc.ui.HomeScreen
import com.muse.gomepc.ui.LibraryScreen
import com.muse.gomepc.ui.LoginScreen
import com.muse.gomepc.ui.PlayerScreen
import com.muse.gomepc.ui.Repo
import com.muse.gomepc.ui.HomeDataCache
import com.muse.gomepc.ui.ResumeListScreen
import com.muse.gomepc.ui.Screen
import com.muse.gomepc.ui.SearchScreen
import com.muse.gomepc.ui.FrostedOverlayCard
import com.muse.gomepc.ui.LocalCardBackdrop
import com.muse.gomepc.ui.RegionBackdrop
import com.muse.gomepc.ui.LocalTitleBackdrop
import com.muse.gomepc.ui.TitleBackdrop
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.muse.gomepc.ui.GlassDialogHostLayer
import com.muse.gomepc.ui.GlassDialogHostState
import com.muse.gomepc.ui.LocalGlassDialogHost
import com.muse.gomepc.ui.LibSortContent
import com.muse.gomepc.ui.ServerPopupContent
import com.muse.gomepc.ui.SettingsScreen
import com.muse.gomepc.ui.TitleBarConfig
import com.muse.gomepc.ui.TitleLeftIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.muse.gomepc.ui.UiMediaItem

/** 继续观看的条目是单集，详情页要用剧的 ID */
private fun detailIdFor(item: UiMediaItem): String {
    val result = if (item.type == "Episode" && item.seriesId.isNotEmpty()) item.seriesId else item.id
    com.muse.gomepc.player.DebugLog.d("NAV", "detailIdFor: name=${item.name} type=${item.type} id=${item.id} seriesId=${item.seriesId} -> $result")
    return result
}

// 从列表进详情页：如果单集的 seriesId 为空，先同步取一次再导航，避免拿单集ID进详情页导致选集出不来
private fun openDetail(item: UiMediaItem, source: String = "unknown", setScreen: (Screen) -> Unit) {
    com.muse.gomepc.player.DebugLog.d("NAV", "openDetail source=$source name=${item.name} type=${item.type} id=${item.id}")
    if (item.type == "Episode" && item.seriesId.isEmpty()) {
        kotlinx.coroutines.MainScope().launch {
            val sid = try {
                val d = com.muse.gomepc.emby.YambyClient.getItem(item.id)
                if (d.seriesId.isNotEmpty()) d.seriesId else item.id
            } catch (_: Exception) { item.id }
            com.muse.gomepc.player.DebugLog.d("NAV", "openDetail补seriesId: ${item.name} -> $sid")
            setScreen(Screen.Detail(sid))
        }
    } else {
        setScreen(Screen.Detail(detailIdFor(item)))
    }
}

/** Windows下去掉标题栏但不重建HWND（避免MPV崩） */
private var savedWindowStyle: Long = 0L
// 样式是否已保存：重复进入全屏时不再重复保存，否则永久丢失原始样式
private var windowStyleSaved: Boolean = false
private var savedWindowBounds: java.awt.Rectangle? = null
// 进入全屏前的 placement（最大化/悬浮），退出时恢复，而不是强制 Floating
private var savedPlacement: WindowPlacement? = null

private fun setWindowBorderless(hwnd: Long, borderless: Boolean) {
    try {
        val user32 = User32.INSTANCE
        val hWnd = WinDef.HWND(Pointer(hwnd))
        val GWL_STYLE = -16
        val WS_CAPTION = 0x00C00000L
        val WS_THICKFRAME = 0x00040000L
        if (borderless) {
            // 只在未保存时保存原始样式；全程用 Long，不经 toInt() 截断 64 位样式高位
            if (!windowStyleSaved) {
                savedWindowStyle = user32.GetWindowLongPtr(hWnd, GWL_STYLE).toLong()
                windowStyleSaved = true
            }
            com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "保存原始style: 0x${savedWindowStyle.toString(16)}, hwnd=$hwnd")
            val newStyle = savedWindowStyle and WS_CAPTION.inv() and WS_THICKFRAME.inv()
            user32.SetWindowLongPtr(hWnd, GWL_STYLE, BaseTSD.LONG_PTR(newStyle).toPointer())
            com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "设置无边框style: 0x${newStyle.toString(16)}")
        } else {
            // 恢复原始样式，并清除已保存标记，下次进入全屏重新保存
            if (windowStyleSaved) {
                user32.SetWindowLongPtr(hWnd, GWL_STYLE, BaseTSD.LONG_PTR(savedWindowStyle).toPointer())
                com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "恢复原始style: 0x${savedWindowStyle.toString(16)}")
                windowStyleSaved = false
            }
        }
        // 刷新窗口
        user32.SetWindowPos(
            hWnd, null, 0, 0, 0, 0,
            WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or WinUser.SWP_NOZORDER or WinUser.SWP_FRAMECHANGED
        )
    } catch (e: Throwable) {
        com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "setWindowBorderless失败: ${e.message}")
        e.printStackTrace()
    }
}

private fun getHwnd(window: java.awt.Window): Long {
    return try {
        // JNA 的 Native.getWindowPointer 取 HWND（不用反射，JDK 17 模块限制反射 peer 字段）
        val p = Native.getWindowPointer(window)
        Pointer.nativeValue(p)
    } catch (e: Throwable) {
        com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "取HWND失败: ${e.message}")
        0L
    }
}

fun main() = application {
    val state = rememberWindowState(
        width = 1200.dp,
        height = 900.dp,
        position = WindowPosition(Alignment.Center)
    )
    var isFullscreen by remember { mutableStateOf(false) }
    Window(
        onCloseRequest = ::exitApplication,
        state = state,
        title = "Gome PC",
        undecorated = true
    ) {
        // Win11 原生圆角（DWM），不透明窗口防白屏
        androidx.compose.runtime.LaunchedEffect(Unit) {
            try {
                val awtWindow = window
                val hwnd = com.sun.jna.Native.getWindowPointer(awtWindow)
                com.muse.gomepc.ui.WinRoundedCorners.apply(com.sun.jna.Pointer.nativeValue(hwnd))
                com.muse.gomepc.ui.WinRoundedCorners.requestHighResolutionTimer()
            } catch (_: Exception) {}
        }
        // 不透明无边框：防白屏
        Box(
            Modifier.fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black)
        ) {
            MaterialTheme {
                GomeApp(
                    onMinimize = {
                        (window as? java.awt.Frame)?.extendedState = java.awt.Frame.ICONIFIED
                    },
                    onToggleMaximize = {
                        val maximized = state.placement != WindowPlacement.Maximized
                        state.placement = if (maximized) WindowPlacement.Maximized else WindowPlacement.Floating
                        // 最大化同样关系统圆角和边框：否则最大化主界面四边有约 1px 白线、四个角露桌面；恢复悬浮时恢复
                        val hwnd = getHwnd(window)
                        if (hwnd != 0L) {
                            if (maximized) com.muse.gomepc.ui.WinRoundedCorners.setFullscreen(hwnd)
                            else com.muse.gomepc.ui.WinRoundedCorners.restoreFullscreen(hwnd)
                        }
                    },
                    isMaximized = state.placement == WindowPlacement.Maximized,
                    onClose = ::exitApplication,
                    onFullscreen = {
                    val awtWindow = window
                    isFullscreen = !isFullscreen
                    val hwnd = getHwnd(awtWindow)
                    com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "切换全屏: isFullscreen=$isFullscreen, hwnd=$hwnd")
                    if (isFullscreen) {
                        // 保存当前窗口位置与 placement（退出全屏时恢复原 placement，不强制 Floating）
                        savedWindowBounds = awtWindow.bounds
                        savedPlacement = state.placement
                        com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "保存窗口bounds: $savedWindowBounds placement=$savedPlacement")
                        // 去标题栏（不重建HWND）
                        if (hwnd != 0L) setWindowBorderless(hwnd, true)
                        // 关系统圆角和边框：否则全屏四边有约 1px 白线、四个角露桌面
                        if (hwnd != 0L) com.muse.gomepc.ui.WinRoundedCorners.setFullscreen(hwnd)
                        // 用显示器完整bounds覆盖全屏（不是最大化到工作区，避免任务栏出现）
                        try {
                            val gd = awtWindow.graphicsConfiguration.device
                            val bounds = gd.defaultConfiguration.bounds
                            com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "显示器bounds: $bounds")
                            awtWindow.bounds = bounds
                        } catch (e: Throwable) {
                            com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "设置全屏bounds失败: ${e.message}")
                            state.placement = WindowPlacement.Maximized
                        }
                    } else {
                        // 恢复标题栏
                        if (hwnd != 0L) setWindowBorderless(hwnd, false)
                        // 退出全屏回最大化时保持关圆角/边框（最大化主界面同样不要白线和圆角）；回悬浮才恢复系统圆角和默认边框
                        if (hwnd != 0L) {
                            if (savedPlacement == WindowPlacement.Maximized) com.muse.gomepc.ui.WinRoundedCorners.setFullscreen(hwnd)
                            else com.muse.gomepc.ui.WinRoundedCorners.restoreFullscreen(hwnd)
                        }
                        // 恢复窗口位置与进入全屏前的 placement（最大化进全屏，退出后仍是最大化）
                        try {
                            savedWindowBounds?.let {
                                awtWindow.bounds = it
                                com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "恢复窗口bounds: $it")
                            }
                            state.placement = savedPlacement ?: WindowPlacement.Floating
                            savedPlacement = null
                        } catch (e: Throwable) {
                            com.muse.gomepc.player.DebugLog.d("FULLSCREEN", "恢复窗口失败: ${e.message}")
                        }
                    }
                    // 工具栏位置由 ToolbarWindowManager 的 200ms 定时器自动同步，无需手动调用
                },
                owner = window
            )
        }
    }
}
}

/** 主界面：内容区全屏 + 透明悬浮顶栏 + 浮层卡（PC 形态，James 定不要 dock） */

@androidx.compose.runtime.Composable
fun GomeApp(
    onFullscreen: () -> Unit = {},
    owner: java.awt.Window? = null,
    isMaximized: Boolean = false,
    onMinimize: () -> Unit = {},
    onToggleMaximize: () -> Unit = {},
    onClose: () -> Unit = {}
) {
    // 登录态：Prefs 有 token 则直接进；演示模式开关（截图测试可用 -Dui.demo=true）
    var loggedIn by remember { mutableStateOf(Prefs.isLoggedIn() && Prefs.autoLogin) }
    var demoMode by remember {
        mutableStateOf(System.getProperty("ui.demo", "false") == "true")
    }
    Repo.demoMode = demoMode

    if (!loggedIn && !demoMode) {
        LoginScreen(
            onLoggedIn = { loggedIn = true },
            onDemoMode = { demoMode = true }
        )
        return
    }

    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    // 磨砂玻璃弹窗卡片：设置 / 服务器 / 媒体库排序（靠左、顶栏下方 overlay，互换不叠加）
    var overlayCard by remember { mutableStateOf<String?>(null) }
    // 关闭动画期间保留上一张卡内容，避免卡片先塌陷再滑出
    var lastOverlayCard by remember { mutableStateOf("settings") }
    // 弹窗卡片区域 backdrop：只录卡片覆盖区，不整屏捕获（见 RegionBackdrop）
    val cardLayer = rememberGraphicsLayer()
    val cardBackdrop = remember(cardLayer) { RegionBackdrop(cardLayer) }
    // 顶栏胶囊 backdrop：只录顶部条带，不整屏捕获（见 TitleBackdrop）
    val titleLayer = rememberGraphicsLayer()
    val titleBackdrop = remember(titleLayer) { TitleBackdrop(titleLayer) }
    // 二级弹窗叠卡宿主（真磨砂、靠左、顶栏下方，叠在设置/服务器卡上逐级返回）
    val glassDialogHost = remember { GlassDialogHostState() }
    // Haze 源只在弹窗开时捕获（恢复 1.0.553 之前策略）：整屏离屏捕获常挂
    // 是 GPU 提交停滞诱因——1.0.553 改常挂后首页 idle/滚动后渲染线程卡在
    // Skia Direct3D flushAndSubmit 原生层 3.1s（1.0.559 实机日志 23:35:17，
    // 主线程空闲、图片零加载）。顶栏胶囊平时保留 M 玻璃 tint/高光/描边，
    // 弹窗开时与浮层卡一起真模糊，关闭后保留 400ms 等滑出动画完再摘源。
    // 顶栏胶囊常驻模糊走 TitleBackdrop 顶条捕获，不靠 Haze 源。
    // 进播放器前先抑制源再切页：捕获层与 SwingPanel heavyweight Canvas
    // 同帧创建/销毁叠加时 Compose 渲染会停在主页帧（1.0.554 实机花屏）。
    var hazeLinger by remember { mutableStateOf(false) }
    var hazeSuppressedForPlayer by remember { mutableStateOf(false) }
    val anyPopupOpen = overlayCard != null || glassDialogHost.hasOpen
    androidx.compose.runtime.LaunchedEffect(anyPopupOpen) {
        if (anyPopupOpen) hazeLinger = true
        else { kotlinx.coroutines.delay(400); hazeLinger = false }
    }
    val hazeActive = (anyPopupOpen || hazeLinger) && !hazeSuppressedForPlayer && screen !is Screen.Player
    fun openCard(card: String) {
        glassDialogHost.clearAll()
        overlayCard = if (overlayCard == card) null else card
        if (overlayCard != null) lastOverlayCard = card
    }
    // 初始界面（截图测试用）：-Dui.screen=detail|player
    val initial = remember {
        when (System.getProperty("ui.screen", "home")) {
            "player" -> Screen.Player("demo-item", "很想很想你", "demo-ep1", 1, 0.0)
            "detail" -> Screen.Detail("demo-item")
            else -> Screen.Home as Screen
        }
    }
    // UI 心跳诊断：两条心跳分开盯——
    // 1) uiBeat：协程 delay 心跳，主线程/组合调度被堵时停；
    // 2) frameBeat：withFrameNanos 帧回调，渲染/GPU 提交停滞时停。
    // 旧版非首页只靠 delay 打 uiBeat，渲染卡死时 delay 照常跳，
    // 看门狗测不到（1.0.551 首页画面冻结、内部已切详情组合却无堆栈）。
    val uiBeat = remember { java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis()) }
    val frameBeat = remember { java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis()) }
    // 帧预期：只有动画中（弹窗/滚动/轮播翻页/播放页）才预期帧；
    // 空闲不强制帧（旧版每 250ms 请求一帧，idle 永不空闲、连带顶条重录）。
    val expectFrames = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val carouselAnimating = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val screenState = androidx.compose.runtime.rememberUpdatedState(screen)
    val ownerState = androidx.compose.runtime.rememberUpdatedState(owner)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        Thread {
            com.muse.gomepc.player.DebugLog.d("Freeze", "看门狗启动")
            var dumpedEpisode = 0L
            while (true) {
                Thread.sleep(500)
                val now = System.currentTimeMillis()
                val uiStall = now - uiBeat.get()
                // 窗口最小化/隐藏时帧回调天然停，不误报；恢复显示后重新计时
                val windowHidden = ownerState.value?.let { !it.isShowing } == true
                if (windowHidden) frameBeat.set(now)
                // 空闲无帧是正常（安卓不动就不画），只在动画预期时计帧停滞
                if (!expectFrames.get()) frameBeat.set(now)
                val frameStall = now - frameBeat.get()
                val stall = maxOf(uiStall, frameStall)
                if (stall <= 3000) {
                    dumpedEpisode = 0L
                } else if (dumpedEpisode == 0L) {
                    dumpedEpisode = now
                    val reason = when {
                        uiStall > 3000 && frameStall > 3000 -> "主线程与渲染帧同时停滞"
                        frameStall > 3000 -> "渲染帧停滞（主线程心跳正常）"
                        else -> "主线程停滞"
                    }
                    val sb = StringBuilder(
                        "卡死超 ${stall}ms：$reason uiStall=${uiStall}ms frameStall=${frameStall}ms " +
                            "页面=${screenState.value.javaClass.simpleName} " +
                            "${com.muse.gomepc.ui.EmbyImageLoader.diagCounts()}，线程堆栈：\n"
                    )
                    for ((t, frames) in Thread.getAllStackTraces()) {
                        sb.append("[").append(t.name).append("] ").append(t.state).append("\n")
                        frames.take(25).forEach { sb.append("  at ").append(it).append("\n") }
                    }
                    // 同步落盘：不经日志队列，进程随后被杀也不丢堆栈
                    com.muse.gomepc.player.DebugLog.dSync("Freeze", sb.toString())
                }
            }
        }.apply { isDaemon = true; name = "ui-watchdog" }.start()
    }
    // 帧心跳：真实帧更新 frameBeat（背景 drawWithContent 每帧打点），
    // 不再每 250ms 强制请求帧。动画状态每 250ms 汇总到 expectFrames，
    // 看门狗只在动画预期时判帧停滞，空闲零帧不误报也不空转 GPU。
    val anyPopupState = androidx.compose.runtime.rememberUpdatedState(anyPopupOpen)
    val screenForAnim = androidx.compose.runtime.rememberUpdatedState(screen)
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            expectFrames.set(
                anyPopupState.value || carouselAnimating.get() ||
                    screenForAnim.value is Screen.Player
            )
            kotlinx.coroutines.delay(250)
        }
    }
    // 图片诊断汇总：每 5 秒记一行（无图片活动不刷屏），不再靠它打心跳
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(5000)
            uiBeat.set(System.currentTimeMillis())
            com.muse.gomepc.ui.EmbyImageLoader.diagSummaryAndReset()?.let {
                com.muse.gomepc.player.DebugLog.d("PerfDiag", "页面=${screenState.value.javaClass.simpleName} $it")
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        var last = System.currentTimeMillis()
        while (true) {
            kotlinx.coroutines.delay(1000)
            uiBeat.set(System.currentTimeMillis())
            val now = System.currentTimeMillis()
            val gap = now - last
            if (gap > 2000) {
                com.muse.gomepc.player.DebugLog.d(
                    "Freeze",
                    "主线程停顿约 ${gap - 1000}ms ${com.muse.gomepc.ui.EmbyImageLoader.diagCounts()}"
                )
            }
            last = now
        }
    }
    var first by remember { mutableStateOf(true) }
    // 组合期间不写状态：首次导航放 LaunchedEffect（组合期间写状态会触发额外重组/警告）
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (first) {
            first = false
            screen = initial
        }
    }

    // 播放器页：全屏独占（无边栏），叠加统一透明标题栏
    if (screen is Screen.Player) {
        val p = screen as Screen.Player
        // owner 为空时不抛异常，显示错误占位（组合期间抛异常会炸掉整个界面）
        if (owner == null) {
            Box(
                Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Text(
                    "播放器需要窗口宿主，无法初始化",
                    color = androidx.compose.ui.graphics.Color.White
                )
            }
            return
        }
        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black)) {
            PlayerScreen(
                itemId = p.itemId,
                itemName = p.itemName,
                episodeId = p.episodeId,
                episodeIndex = p.episodeIndex,
                owner = owner,
                mediaSourceId = p.mediaSourceId,
                audioIndex = p.audioIndex,
                subtitleIndex = p.subtitleIndex,
                subtitleExternal = p.subtitleExternal,
                subtitleExternalIndex = p.subtitleExternalIndex,
                subtitleExternalCodec = p.subtitleExternalCodec,
                startPositionSec = p.startPositionSec,
                onBack = {
                    // 不用外层抓的 p（可能是旧组合的），实时读 screen 拿最新 Player
                    val cur = screen as? Screen.Player
                    val backId = cur?.itemId ?: p.itemId
                    val backName = cur?.itemName ?: p.itemName
                    com.muse.gomepc.player.DebugLog.d("NAV", "Player onBack: backId=$backId backName=$backName (p.itemId=${p.itemId})")
                    HomeDataCache.refreshResumeOnly()
                    screen = Screen.Detail(backId, cur?.episodeId ?: p.episodeId)
                },
                onFullscreen = onFullscreen,
                onSwitchEpisode = { eid, idx, resumeSec ->
                    // 实时读 screen，不用外层抓的 p（快速切集时 p 可能是旧组合的）
                    val cur = screen as? Screen.Player
                    // 切集清旧版本 id/音轨/字幕/外挂选择：版本按剧存名找源、音轨字幕走每剧记忆（播放器内）
                    screen = Screen.Player(
                        cur?.itemId ?: p.itemId,
                        cur?.itemName ?: p.itemName,
                        eid, idx, resumeSec
                    )
                }
            )
            // 播放器标题栏：App / 服务器 / 返回箭头
            CustomTitleBar(
                window = owner,
                config = TitleBarConfig(
                    left = listOf(
                        TitleLeftIcon.App { screen = Screen.Settings },
                        TitleLeftIcon.Server { screen = Screen.Home },
                        TitleLeftIcon.Back { screen = Screen.Detail(p.itemId, p.episodeId) }
                    )
                ),
                isMaximized = isMaximized,
                onMinimize = onMinimize,
                onToggleMaximize = onToggleMaximize,
                onClose = onClose,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
        return
    }

    // 主界面：内容区 + 透明悬浮顶栏 + 浮层卡
    val homeListState = androidx.compose.foundation.lazy.rememberLazyListState()
    // 媒体库排序请求：标题栏排序图标点击时递增，LibraryScreen 监听后弹排序框
    var libSortRequest by remember { mutableStateOf(0) }
    // 点播导航 Job：快速连点时取消旧导航，只保留最后一次（防多路并发导航）
    var playNavJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val backgroundContent: @Composable () -> Unit = {
        when (val s = screen) {
                is Screen.Home -> HomeScreen(
                    onItemClick = { openDetail(it, "home") { s -> screen = s } },
                    onResumeMore = { screen = Screen.ResumeList },
                    onServerIconClick = { openCard("settings") },
                    onLibraryClick = { lib -> screen = Screen.Library(lib.id, lib.name) },
                    listState = homeListState,
                    onCarouselAnimating = { carouselAnimating.set(it) }
                )
                is Screen.ResumeList -> ResumeListScreen(
                    onItemClick = { openDetail(it, "resume-list") { s -> screen = s } },
                    onBack = { screen = Screen.Home }
                )
                is Screen.Library -> LibraryScreen(
                    libId = s.libId,
                    libName = s.libName,
                    onItemClick = { openDetail(it, "library") { s -> screen = s } },
                    onBack = { screen = Screen.Home },
                    sortRequestKey = libSortRequest
                )
                is Screen.Search -> SearchScreen(onItemClick = { openDetail(it, "search") { s -> screen = s } })
                is Screen.Favorites -> FavoritesScreen(onItemClick = { openDetail(it, "favorites") { s -> screen = s } })
                is Screen.Settings -> SettingsScreen(
                    onServerSelected = { screen = Screen.Home; HomeDataCache.ensureLoaded() },
                    onLogout = {
                        loggedIn = false
                        demoMode = false
                        Repo.demoMode = false
                        screen = Screen.Home
                    },
                    onToggleDemo = { enable ->
                        demoMode = enable
                        Repo.demoMode = enable
                        screen = Screen.Home
                    }
                )
                is Screen.Detail -> DetailScreen(
                    itemId = s.itemId,
                    currentEpisodeId = s.currentEpisodeId,
                    onBack = { screen = Screen.Home },
                    onPlay = { item, ep, selection ->
                        // 点选集时取这部剧的可续播集（带进度），确保断点续播位置正确
                        // getItem 取不到 UserData，用 getResumableEpisodes（已验证有效）
                        // 用 detailIdFor(item) 计算当前剧ID，不用外层 s.itemId（可能过期）
                        val seriesId = detailIdFor(item)
                        com.muse.gomepc.player.DebugLog.d("NAV", "onPlay: item.name=${item.name} item.id=${item.id} seriesId=$seriesId ep=${ep.name}")
                        // 防抖：取消旧的点播导航，只保留最后一次点击
                        playNavJob?.cancel()
                        playNavJob = kotlinx.coroutines.MainScope().launch {
                            val posSec = try {
                                val resumable = com.muse.gomepc.emby.YambyClient.getResumableEpisodes(seriesId)
                                val r = resumable.firstOrNull { it.id == ep.id }
                                val t = r?.playTicks ?: 0L
                                com.muse.gomepc.player.DebugLog.d("UI", "点播取进度: ${ep.name} resumable playTicks=$t (ep.playTicks=${ep.playTicks})")
                                if (t > 0) t / 10_000_000.0 else ep.playTicks / 10_000_000.0
                            } catch (e: Exception) {
                                com.muse.gomepc.player.DebugLog.d("UI", "点播取进度失败: ${e.message}")
                                ep.playTicks / 10_000_000.0
                            }
                            com.muse.gomepc.player.DebugLog.d("UI", "点播进播放器: startPositionSec=$posSec")
                            // 先摘 Haze 源等一帧再切播放页，防离屏捕获层与
                            // SwingPanel 同帧叠加把 Compose 渲染停在主页帧
                            hazeSuppressedForPlayer = true
                            kotlinx.coroutines.delay(150)
                            screen = Screen.Player(
                                itemId = seriesId,
                                itemName = item.name,
                                episodeId = ep.id,
                                episodeIndex = ep.index,
                                startPositionSec = posSec,
                                mediaSourceId = selection.mediaSourceId,
                                audioIndex = selection.audioIndex,
                                subtitleIndex = selection.subtitleIndex,
                                subtitleExternal = selection.subtitleExternal,
                                subtitleExternalIndex = selection.subtitleExternalIndex,
                                subtitleExternalCodec = selection.subtitleExternalCodec
                            )
                        }
                    }
                )
                else -> {}
            }
    }
    // 统一透明标题栏配置（各页左侧 3 图标 + 可选中标题）
    val titleConfig: TitleBarConfig = when (val s = screen) {
        is Screen.Home -> TitleBarConfig(
            left = listOf(
                TitleLeftIcon.App { openCard("settings") },
                TitleLeftIcon.Server { openCard("server") },
                TitleLeftIcon.Favorites { overlayCard = null; screen = Screen.Favorites }
            )
        )
        is Screen.Detail -> TitleBarConfig(
            left = listOf(
                TitleLeftIcon.App { openCard("settings") },
                TitleLeftIcon.Server { if (overlayCard == "settings") openCard("server") else { overlayCard = null; screen = Screen.Home } },
                TitleLeftIcon.Back { overlayCard = null; screen = Screen.Home }
            )
        )
        is Screen.Library -> TitleBarConfig(
            left = listOf(
                TitleLeftIcon.App { openCard("settings") },
                TitleLeftIcon.Sort { libSortRequest++ },
                TitleLeftIcon.Back { overlayCard = null; screen = Screen.Home }
            ),
            centerTitle = s.libName
        )
        is Screen.Settings -> TitleBarConfig(
            left = listOf(
                TitleLeftIcon.App { openCard("settings") },
                TitleLeftIcon.Server { if (overlayCard == "settings") openCard("server") else { overlayCard = null; screen = Screen.Home } },
                TitleLeftIcon.Favorites { overlayCard = null; screen = Screen.Favorites }
            )
        )
        else -> TitleBarConfig(
            left = listOf(
                TitleLeftIcon.App { openCard("settings") },
                TitleLeftIcon.Server { if (overlayCard == "settings") openCard("server") else { overlayCard = null; screen = Screen.Home } },
                TitleLeftIcon.Back { overlayCard = null; screen = Screen.Home }
            )
        )
    }
    // 渐变字色由主页/详情页面局部下发；其它页与浮层默认浅底深字。
    // 导航切页时关掉残留叠卡（详情弹窗开着点返回等）
    androidx.compose.runtime.LaunchedEffect(screen) {
        glassDialogHost.clearAll()
        // 回主界面解除播放抑制（Haze 源仍只在弹窗开时捕获）
        if (screen !is Screen.Player) hazeSuppressedForPlayer = false
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
        androidx.compose.runtime.CompositionLocalProvider(
            // 源不活跃时不下发 state：胶囊/卡片不空跑 hazeBlur 渲染效应
            LocalCardBackdrop provides if (hazeActive) cardBackdrop else null,
            LocalTitleBackdrop provides if (screen !is Screen.Player && !hazeSuppressedForPlayer) titleBackdrop else null,
            LocalGlassDialogHost provides glassDialogHost
        ) {
        // 背景层：Haze 模糊源
        Box(
            Modifier.fillMaxSize()
                .then(
                    if (screen !is Screen.Player && !hazeSuppressedForPlayer) {
                        Modifier.drawWithContent {
                            // 真实帧打点（帧心跳）：有动画才有帧，空闲不强制
                            frameBeat.set(System.currentTimeMillis())
                            if (homeListState.isScrollInProgress) expectFrames.set(true)
                            // 只录顶部条带（80dp）1:1 供顶栏胶囊模糊（降采样 scale
                            // 变换会让右侧胶囊模糊滤镜偏移失效，见 TitleBackdrop），
                            // 捕获量约整屏 1/9，不整屏离屏（卡死红线）
                            val stripPx = TitleBackdrop.STRIP_DP.dp.toPx()
                            val scale = TitleBackdrop.SCALE
                            // 限频重录（约 30fps）：轮播/滚动动画每帧重录
                            // 整内容 + 双胶囊模糊是 GPU 提交停滞诱因
                            // （1.0.563 首页卡死 3416ms，flushAndSubmit）。
                            // 跳过帧胶囊用上一录制帧，模糊不关、跟随不丢。
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - titleBackdrop.lastRecordMs >= 66) {
                            titleBackdrop.lastRecordMs = nowMs
                            titleLayer.record(
                                IntSize(
                                    (size.width * scale).toInt().coerceAtLeast(1),
                                    (stripPx * scale).toInt().coerceAtLeast(1)
                                )
                            ) {
                                with(drawContext.transform) {
                                    scale(scale, scale, Offset.Zero)
                                    clipRect(0f, 0f, this@drawWithContent.size.width, stripPx)
                                }
                                this@drawWithContent.drawContent()
                            }
                            titleBackdrop.version++
                            }
                            // 弹窗开时只录卡片覆盖区（左 460dp、顶 48dp 起），
                            // 不整屏捕获；限频 66ms 与顶条同帧错峰不了就同批提交，
                            // 区域约整屏 1/3 宽。卡片表面按 origin 对齐模糊。
                            if (hazeActive) {
                                val now2 = System.currentTimeMillis()
                                if (now2 - cardBackdrop.lastRecordMs >= 66) {
                                    cardBackdrop.lastRecordMs = now2
                                    val originY = 48.dp.toPx()
                                    val regionW = minOf(size.width, 460.dp.toPx())
                                    val regionH = (size.height - originY - 24.dp.toPx()).coerceAtLeast(1f)
                                    cardBackdrop.originX = 0f
                                    cardBackdrop.originY = originY
                                    cardLayer.record(IntSize(regionW.toInt().coerceAtLeast(1), regionH.toInt().coerceAtLeast(1))) {
                                        with(drawContext.transform) {
                                            translate(0f, -originY)
                                            clipRect(0f, originY, regionW, originY + regionH)
                                        }
                                        this@drawWithContent.drawContent()
                                    }
                                    cardBackdrop.version++
                                }
                            }
                            drawContent()
                        }
                    } else Modifier
                )
                .background(GomeTheme.Bg)
        ) {
            backgroundContent()
        }
        // 磨砂玻璃弹窗卡片层：在内容之上、标题栏之下（顶栏不被遮、始终可点，设置/服务器可直接互换）
        // 真磨砂 backdrop：真实背景捕获帧 State 下发，卡片表面模糊对齐绘制
        FrostedOverlayCard(
            visible = overlayCard != null,
            onDismiss = { overlayCard = null },
            maxCardHeight = (maxHeight - 144.dp).coerceAtLeast(200.dp),
            cardWidth = if ((overlayCard ?: lastOverlayCard) == "server") 200.dp else 380.dp,
            dimmed = glassDialogHost.hasOpen
        ) {
            when (overlayCard ?: lastOverlayCard) {
                "server" -> ServerPopupContent(
                    onDismiss = { overlayCard = null },
                    onServerSelected = { overlayCard = null; screen = Screen.Home; HomeDataCache.ensureLoaded() },
                    onSortClick = { overlayCard = "libsort"; lastOverlayCard = "libsort" }
                )
                "libsort" -> LibSortContent(
                    onDismiss = { overlayCard = "server"; lastOverlayCard = "server" }
                )
                else -> SettingsScreen(
                    compact = true,
                    onClose = { overlayCard = null },
                    onServerSelected = { overlayCard = null; screen = Screen.Home; HomeDataCache.ensureLoaded() },
                    onLogout = {
                        overlayCard = null
                        loggedIn = false
                        demoMode = false
                        Repo.demoMode = false
                        screen = Screen.Home
                    },
                    onToggleDemo = { enable ->
                        overlayCard = null
                        demoMode = enable
                        Repo.demoMode = enable
                        screen = Screen.Home
                    }
                )
            }
        }
        // 二级弹窗叠卡层：设置/服务器卡之上、标题栏之下
        GlassDialogHostLayer(
            host = glassDialogHost,
            maxCardHeight = (maxHeight - 144.dp).coerceAtLeast(200.dp)
        )
        // 统一透明标题栏：悬浮在内容上（内容延伸到窗口边框），胶囊真毛玻璃需在 provider 内

        CustomTitleBar(
            window = owner,
            config = titleConfig,
            isMaximized = isMaximized,
            onMinimize = onMinimize,
            onToggleMaximize = onToggleMaximize,
            onClose = onClose,
            modifier = Modifier.align(Alignment.TopCenter)
        )
        }
    }
}
