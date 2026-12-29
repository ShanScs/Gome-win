package com.muse.gomepc.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.mutableIntStateOf

/**
 * 磨砂玻璃弹窗卡片（主窗口内 overlay 版）。
 *
 * Compose Desktop 的 Dialog 是独立窗口，做不了靠左、顶栏下方、透出底下海报；
 * 设置卡/服务器卡改成主窗口 Box 叠加层：真 backdrop 模糊磨砂玻璃——
 * Main 用 drawWithContent 把真实背景绘制降采样捕获进 ImageBitmap（节流更新），
 * 经 [LocalBackdrop] 下发；卡片表面把位图按卡片位置偏移对齐、
 * Modifier.blur(24dp) 模糊后裁剪到卡片圆角内，再压半透明 tint。
 * 捕获的是真实画面（轮播/滚动实时跟随），不是再渲染一遍副本。
 * 二级弹窗（Dialog 独立窗口）拿不到主窗口 backdrop，共用同一表面但只有 tint，
 * 无真模糊（窗口外内容不可捕获）。
 */

/** 当前是否在磨砂玻璃卡片内（设置行/卡片等据此切换玻璃配色，全屏页不受影响） */
val LocalGlassCard = staticCompositionLocalOf { false }

/** 弹窗卡片区域 backdrop：Main 只把卡片覆盖区（左 460dp×卡高）录进
 *  GraphicsLayer，卡片表面绘制该层加 BlurEffect(24) 对齐模糊。
 *  旧版 Haze 源挂整屏背景：2400x1800 全屏离屏纹理约 17MB + 每卡一遍
 *  模糊，弹窗开时与顶条重录叠加是资源峰值（安卓只糊卡片那块）。
 *  origin 为录制区左上角在窗口中的像素坐标。 */
class RegionBackdrop(val layer: GraphicsLayer) {
    var version by mutableIntStateOf(0)
    var lastRecordMs: Long = 0L
    var originX: Float = 0f
    var originY: Float = 0f
}
val LocalCardBackdrop = staticCompositionLocalOf<RegionBackdrop?> { null }

/** 磨砂玻璃表面：阴影 + 圆角裁剪 + 半透明底 + 顶部高光 + 描边，吞掉点击防穿透到遮罩 */
@Composable
fun FrostedCardSurface(
    modifier: Modifier = Modifier,
    corner: Dp = 20.dp,
    // 只有主窗口 overlay 卡片（设置/服务器/排序）开真模糊；Dialog 独立窗口内的表面保持 tint，
    // 避免继承 LocalBackdrop 后在 Dialog 窗口里错位渲染整屏副本
    useBackdrop: Boolean = false,
    dimmed: Boolean = false,
    // 关闭动画期间不可点：滑出中的卡片按钮不能再触发，点按也不穿到下层
    interactive: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(corner)
    val backdrop = if (useBackdrop) LocalCardBackdrop.current else null
    var cardPos by remember { mutableStateOf(Offset.Zero) }
    // 统一 M 玻璃（对齐安卓 DialogHelper.frostedBg/applyDockFrosted）：
    // 真模糊 radius 24 + #55FFFFFF 底 + 顶部高光 #99FFFFFF→#00FFFFFF + #AAFFFFFF 描边。
    // tint 不走 Haze colorEffect（会把模糊层整体染色），改模糊层上叠 #55 白，
    // 与安卓 LayerDrawable 三层同构。
    CompositionLocalProvider(LocalGlassCard provides true) {
        Box(
            modifier = modifier
                // 父卡变暗/关闭动画期间键盘也不能 Tab 进去触发按钮
                .focusProperties { canFocus = interactive && !dimmed }
                .onGloballyPositioned { cardPos = it.positionInRoot() }
                .shadow(24.dp, shape)
                .clip(shape)
                .border(1.dp, GomeTheme.GlassStroke, shape)
                // 只吞按下/松开（防穿透到遮罩关卡），不跟子控件抢点击：
                // Main 阶段子控件先于父级，卡内按钮先消费；表面随后吞剩余，
                // 赶在遮罩（同为 Main、层级更浅）之前。旧 Final 阶段在所有
                // Main 之后，点卡片空白/未消费处会先穿透遮罩把卡关掉。
                // 移动/滚轮不吞：卡内列表滚动、拖动排序、文本选择照常，
                // 表面全吞会跟子控件的拖动手势抢事件。
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            event.changes.forEach {
                                // pressed 与 previousPressed 不同即按下/松开
                                // （Compose 无 changedToUpOrDown 扩展，540 CI 已证）
                                if (!it.isConsumed && it.pressed != it.previousPressed) it.consume()
                            }
                        }
                    }
                }
        ) {
            if (backdrop == null) {
                // Dialog 独立窗口无区域 backdrop：半透明 tint 底
                Box(Modifier.matchParentSize().background(GomeTheme.DialogBg))
            } else {
                // 区域 backdrop 真模糊（radius 24 对齐安卓）+ #55FFFFFF 压层
                Box(
                    Modifier.matchParentSize()
                        .graphicsLayer {
                            renderEffect = BlurEffect(24f, 24f, TileMode.Clamp)
                            clip = true
                            this.shape = shape
                        }
                        .drawWithContent {
                            backdrop.version
                            withTransform({
                                translate(backdrop.originX - cardPos.x, backdrop.originY - cardPos.y)
                            }) { drawLayer(backdrop.layer) }
                        }
                )
                Box(Modifier.matchParentSize().background(MGlass.Tint))
            }
            // 顶部高光渐变（M 玻璃中层 #99FFFFFF→#00FFFFFF）
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(
                        0.0f to MGlass.HighlightTop,
                        0.4f to MGlass.HighlightBottom,
                        1.0f to MGlass.HighlightBottom
                    )
                )
            )
            content()
            // 叠卡时父卡后退变暗（只暗卡片本身，不压暗整个背景）；
            // 变暗层同时吞点击，父卡按钮在二级卡打开时不可点（防穿透误触）。
            // 关闭动画期间同理只吞不暗，滑出中的按钮不可再触发。
            if (dimmed || !interactive) {
                Box(
                    Modifier.matchParentSize()
                        .then(if (dimmed) Modifier.background(Color(0x33000000)) else Modifier)
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                )
            }
        }
    }
}

/**
 * 靠左、顶栏下方弹出的磨砂玻璃小卡片（overlay）。
 * - 滑入/淡入、滑出/淡出动画
 * - 点卡片外空白（遮罩）关闭；Esc 关闭
 * - 遮罩从顶栏下方开始（top = [topBarHeight]），顶栏不被遮、不被压住，始终可点
 *
 * @param visible 是否打开（关闭动画期间内容由调用方保持，见 Main 的 lastCard）
 * @param maxCardHeight 卡片高度上限（窗口高减顶栏与边距），内容超出自行滚动
 */
@Composable
fun FrostedOverlayCard(
    visible: Boolean,
    onDismiss: () -> Unit,
    maxCardHeight: Dp,
    modifier: Modifier = Modifier,
    cardWidth: Dp = 380.dp,
    topBarHeight: Dp = 64.dp,
    dimmed: Boolean = false,
    content: @Composable () -> Unit
) {
    // 透明点击层：顶栏下方整片，点空白关闭；不压暗背景（压暗会在顶栏下方形成横贯接缝线），磨砂只在卡片本身。
    // 关闭动画期间遮罩保留只吞点击：旧版 visible=false 遮罩立刻消失，
    // 滑出 220ms 内点背景会穿透触发首页卡片。
    var scrimPresent by remember { mutableStateOf(false) }
    val scrimInteraction = remember { MutableInteractionSource() }
    LaunchedEffect(visible) {
        if (visible) scrimPresent = true
        else { kotlinx.coroutines.delay(240); scrimPresent = false }
    }
    if (scrimPresent) {
        Box(
            Modifier.fillMaxSize()
                .padding(top = topBarHeight)
                .then(
                    if (visible) Modifier.clickable(
                        interactionSource = scrimInteraction,
                        indication = null,
                        onClick = onDismiss
                    ) else Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent(PointerEventPass.Main).changes.forEach { it.consume() }
                            }
                        }
                    }
                )
        )
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(visible) {
        if (visible) {
            try { focusRequester.requestFocus() } catch (_: Exception) { }
        }
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxSize(),
        enter = slideInHorizontally(animationSpec = tween(260)) { -it / 3 } + fadeIn(tween(200)),
        exit = slideOutHorizontally(animationSpec = tween(220)) { -it / 3 } + fadeOut(tween(180))
    ) {
        Box(
            Modifier.fillMaxSize()
                .padding(start = 16.dp, top = topBarHeight + 8.dp, bottom = 72.dp, end = 16.dp)
                .focusProperties { canFocus = visible }
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onDismiss()
                        true
                    } else false
                }
        ) {
            FrostedCardSurface(
                useBackdrop = true,
                dimmed = dimmed,
                interactive = visible,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .width(cardWidth)
                    .heightIn(max = maxCardHeight)
            ) {
                content()
            }
        }
    }
}

/**
 * 二级弹窗 overlay 叠卡宿主：弹窗在调用点只注册，内容由宿主层在主窗口内
 * 靠左、顶栏下方渲染为真磨砂叠卡（复用 FrostedCardSurface useBackdrop）。
 * 无宿主（播放器页等）时 GlassDialog 回退原 Dialog 窗口。
 */
class GlassDialogEntry internal constructor(val id: Long) {
    var onDismiss by mutableStateOf<() -> Unit>({})
    var content by mutableStateOf<@Composable () -> Unit>({})
    var width by mutableStateOf(380.dp)
    var closing by mutableStateOf(false)
}

class GlassDialogHostState {
    val entries = mutableStateListOf<GlassDialogEntry>()
    private var nextId = 1L
    internal fun newId(): Long = nextId++
    val hasOpen: Boolean get() = entries.any { !it.closing }
    fun clearAll() { entries.forEach { it.closing = true } }
}

val LocalGlassDialogHost = staticCompositionLocalOf<GlassDialogHostState?> { null }

/** 二级弹窗：有宿主走真磨砂叠卡，无宿主回退居中 Dialog 窗口（tint 表面） */
@Composable
fun GlassDialog(
    onDismiss: () -> Unit,
    width: Dp = 380.dp,
    content: @Composable () -> Unit
) {
    val host = LocalGlassDialogHost.current
    if (host == null) {
        androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
            FrostedCardSurface {
                Box(Modifier.width(width)) { content() }
            }
        }
        return
    }
    val entry = remember { GlassDialogEntry(host.newId()) }
    SideEffect {
        entry.onDismiss = onDismiss
        entry.content = content
        entry.width = width
    }
    DisposableEffect(entry) {
        host.entries.add(entry)
        onDispose {
            // 标记 closing 播滑出动画，宿主延时移除；内容 lambda 保留在 entry 里
            entry.closing = true
        }
    }
}

/** AlertDialog 语义映射到叠卡：标题 + 内容 + 按钮行（右对齐） */
@Composable
fun GlassAlertDialog(
    onDismissRequest: () -> Unit,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    confirmButton: (@Composable () -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null
) {
    GlassDialog(onDismiss = onDismissRequest) {
        CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides GomeTheme.DialogText
        ) {
        Column(Modifier.padding(20.dp)) {
            if (title != null) {
                Box(Modifier.padding(bottom = 12.dp)) { title() }
            }
            if (text != null) {
                Box(Modifier.fillMaxWidth()) { text() }
            }
            if (confirmButton != null || dismissButton != null) {
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    // dismiss 占剩余宽度但不挤出 confirm（添加服务器的 dismiss 是整行，
                    // 旧布局把「连接」按钮挤出卡片外看不见）
                    if (dismissButton != null) Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { dismissButton() }
                    else Spacer(Modifier.weight(1f))
                    if (confirmButton != null) confirmButton()
                }
            }
        }
        }
    }
}

/**
 * 叠卡宿主层：渲染在设置/服务器卡之上、标题栏之下。
 * 每层靠左、顶栏下方；只有最上层响应点空白/Esc，逐级返回；
 * 下层卡片变暗（父卡后退），背景不压暗、无接缝。
 */
@Composable
fun GlassDialogHostLayer(
    host: GlassDialogHostState,
    maxCardHeight: Dp,
    topBarHeight: Dp = 64.dp
) {
    val entries = host.entries.toList()
    if (entries.isEmpty()) return
    // 关闭中的最上层仍是最上层：旧版排除 closing 后父卡立刻变可点，
    // 子卡滑出期间点父卡按钮/空白会误触或连关两层
    val topId = entries.lastOrNull()?.id
    entries.forEachIndexed { index, entry ->
      // 每层以 entry.id 为 key：remember/动画/焦点状态跟层走，
      // 上层关闭移除后下层不继承上层的槽位状态
      key(entry.id) {
        val isTop = entry.id == topId
        val scrimInteraction = remember(entry.id) { MutableInteractionSource() }
        // 透明点击层（顶栏下方）：只有最上层可点空白关闭；
        // 关闭动画期间只吞点击，不穿透到父卡/背景，也不连关父层
        if (isTop) {
            Box(
                Modifier.fillMaxSize()
                    .padding(top = topBarHeight)
                    .then(
                        if (!entry.closing) Modifier.clickable(
                            interactionSource = scrimInteraction,
                            indication = null,
                            onClick = { entry.onDismiss() }
                        ) else Modifier.pointerInput(entry.id) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent(PointerEventPass.Main).changes.forEach { it.consume() }
                                }
                            }
                        }
                    )
            )
        }
        if (entry.closing) {
            LaunchedEffect(entry.id) {
                kotlinx.coroutines.delay(240)
                host.entries.remove(entry)
            }
        }
        val focusRequester = remember(entry.id) { FocusRequester() }
        LaunchedEffect(isTop, entry.closing) {
            if (isTop && !entry.closing) {
                try { focusRequester.requestFocus() } catch (_: Exception) { }
            }
        }
        AnimatedVisibility(
            visible = !entry.closing,
            modifier = Modifier.fillMaxSize(),
            enter = slideInHorizontally(animationSpec = tween(260)) { -it / 3 } + fadeIn(tween(200)),
            exit = slideOutHorizontally(animationSpec = tween(220)) { -it / 3 } + fadeOut(tween(180))
        ) {
            Box(
                Modifier.fillMaxSize()
                    .padding(start = 16.dp, top = topBarHeight + 8.dp, bottom = 72.dp, end = 16.dp)
                    .focusProperties { canFocus = isTop && !entry.closing }
                    .focusRequester(focusRequester)
                    .focusable()
                    .onPreviewKeyEvent { event ->
                        if (isTop && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            entry.onDismiss()
                            true
                        } else false
                    }
            ) {
                FrostedCardSurface(
                    useBackdrop = true,
                    dimmed = !isTop,
                    interactive = isTop && !entry.closing,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .width(entry.width)
                        .heightIn(max = maxCardHeight)
                ) {
                    // 宿主内再下发宿主：叠卡里打开的弹窗继续往上叠
                    CompositionLocalProvider(LocalGlassDialogHost provides host) {
                        entry.content()
                    }
                }
            }
        }
      }
    }
}
