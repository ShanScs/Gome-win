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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 磨砂玻璃弹窗卡片（主窗口内 overlay 版）。
 *
 * Compose Desktop 的 Dialog 是独立窗口，做不了靠左、顶栏下方、透出底下海报；
 * 设置卡/服务器卡改成主窗口 Box 叠加层：真 backdrop 模糊磨砂玻璃——
 * Compose 1.6.11 无 GraphicsLayer 捕获 API，复用 TrueBlurDock 的双渲染路线：
 * Main 经 [LocalBackdrop] 把主内容 lambda + 窗口尺寸下发，卡片表面在卡内
 * 再渲染一遍主内容、按卡片位置偏移对齐、Modifier.blur(24dp) 模糊后
 * 裁剪到卡片圆角内，再压半透明 tint。
 * 二级弹窗（Dialog 独立窗口）拿不到主窗口 backdrop，共用同一表面但只有 tint，
 * 无真模糊（窗口外内容不可捕获）。
 */

/** 当前是否在磨砂玻璃卡片内（设置行/卡片等据此切换玻璃配色，全屏页不受影响） */
val LocalGlassCard = staticCompositionLocalOf { false }

/** backdrop 双渲染规格：主内容 lambda + 窗口尺寸（Main 下发）；null=无 backdrop（Dialog 窗口） */
class BackdropSpec(
    val width: Dp,
    val height: Dp,
    val content: @Composable () -> Unit
)

val LocalBackdrop = staticCompositionLocalOf<BackdropSpec?> { null }

/** 磨砂玻璃表面：阴影 + 圆角裁剪 + 半透明底 + 顶部高光 + 描边，吞掉点击防穿透到遮罩 */
@Composable
fun FrostedCardSurface(
    modifier: Modifier = Modifier,
    corner: Dp = 20.dp,
    // 只有主窗口 overlay 卡片（设置/服务器/排序）开真模糊；Dialog 独立窗口内的表面保持 tint，
    // 避免继承 LocalBackdrop 后在 Dialog 窗口里错位渲染整屏副本
    useBackdrop: Boolean = false,
    content: @Composable BoxScope.() -> Unit
) {
    val shape = RoundedCornerShape(corner)
    val backdrop = if (useBackdrop) LocalBackdrop.current else null
    var cardPos by remember { mutableStateOf(Offset.Zero) }
    CompositionLocalProvider(LocalGlassCard provides true) {
        Box(
            modifier = modifier
                .onGloballyPositioned { cardPos = it.positionInRoot() }
                .shadow(24.dp, shape)
                .clip(shape)
                .border(1.dp, GomeTheme.GlassStroke, shape)
                // 只吞没被子控件消费的点击（防穿透到遮罩关卡），不跟子控件抢点击：
                // 父级 clickable 会和卡内分类/按钮的 clickable 竞争，导致卡内点不动
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            event.changes.forEach { if (!it.isConsumed) it.consume() }
                        }
                    }
                }
        ) {
            if (backdrop != null) {
                // 真磨砂底：主内容再渲染一遍（双渲染，同 TrueBlurDock），requiredSize 撑到窗口尺寸
                // （普通 size 会被卡片约束钳制），按卡片位置反向偏移与背后真实内容像素对齐，
                // blur 24dp 后被外层 clip(shape) 裁到卡片圆角内
                Box(Modifier.matchParentSize()) {
                    Box(
                        Modifier
                            .requiredSize(backdrop.width, backdrop.height)
                            .offset { IntOffset(-cardPos.x.roundToInt(), -cardPos.y.roundToInt()) }
                            .blur(24.dp)
                            // Initial pass 先于子控件消费全部指针：模糊副本不接收点击/滚轮，
                            // 否则点卡内空白会穿到副本的海报 clickable 上
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                            .changes.forEach { it.consume() }
                                    }
                                }
                            }
                    ) {
                        backdrop.content()
                    }
                }
                // 模糊层上压 tint（透，保文字可读）
                Box(Modifier.matchParentSize().background(GomeTheme.GlassTint))
            } else {
                // Dialog 独立窗口无 backdrop：半透明 tint 底
                Box(Modifier.matchParentSize().background(GomeTheme.DialogBg))
            }
            // 顶部高光渐变（玻璃质感）
            Box(
                Modifier.matchParentSize().background(
                    Brush.verticalGradient(
                        0.0f to GomeTheme.GlassHighlight,
                        0.35f to Color.Transparent,
                        1.0f to Color.Transparent
                    )
                )
            )
            content()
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
    content: @Composable () -> Unit
) {
    // 透明点击层：顶栏下方整片，点空白关闭；不压暗背景（压暗会在顶栏下方形成横贯接缝线），磨砂只在卡片本身
    if (visible) {
        Box(
            Modifier.fillMaxSize()
                .padding(top = topBarHeight)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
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
                .padding(start = 16.dp, top = topBarHeight + 8.dp, bottom = 16.dp, end = 16.dp)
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
