package com.muse.gomepc.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Image as SkiaImage

/**
 * 安卓 PosterDark 的桌面移植：首页与详情共用同一套取色、底板混合和字色硬切。
 * PC 页面灰沿用现有 GomeTheme.Bg，不借这批改动改页面底色。
 */
object PosterDark {
    val PAGE_GRAY: Color = Color(0xFFEFF0F2)
    private const val NORMAL_GRAY = 128

    /**
     * 整图每 3px 采样，跳过近黑/近白，按 13 个色相族（12 色相 + 灰）取面积最大族，
     * 平均色逐通道向灰 128 对半混。没有有效像素时返回中灰；读图失败返回 null，
     * 让调用方只做短 TTL 负缓存，不把瞬时失败永久判无色。
     */
    fun darkOf(bmp: ImageBitmap): Int? {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return null
        val counts = LongArray(13)
        val sumR = LongArray(13)
        val sumG = LongArray(13)
        val sumB = LongArray(13)
        val row = IntArray(w)
        var y = 0
        while (y < h) {
            try {
                bmp.readPixels(row, 0, y, w, 1, 0, w)
            } catch (_: Exception) {
                return null
            }
            var x = 0
            while (x < w) {
                val p = row[x]
                val a = (p ushr 24) and 0xFF
                if (a >= 128) {
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    val blackish = r < 32 && g < 32 && b < 32
                    val whitish = r > 224 && g > 224 && b > 224
                    if (!blackish && !whitish) {
                        val mx = maxOf(r, g, b)
                        val mn = minOf(r, g, b)
                        val fam = if (mx - mn < 32) 12 else hueSector(r, g, b, mx, mn)
                        counts[fam]++
                        sumR[fam] += r
                        sumG[fam] += g
                        sumB[fam] += b
                    }
                }
                x += 3
            }
            y += 3
        }
        var best = -1
        var bestN = 0L
        for (i in 0..12) {
            if (counts[i] > bestN) {
                bestN = counts[i]
                best = i
            }
        }
        if (best < 0 || bestN <= 0) {
            return (0xFF shl 24) or (NORMAL_GRAY shl 16) or (NORMAL_GRAY shl 8) or NORMAL_GRAY
        }
        val r = ((sumR[best] / bestN + NORMAL_GRAY) / 2).toInt()
        val g = ((sumG[best] / bestN + NORMAL_GRAY) / 2).toInt()
        val b = ((sumB[best] / bestN + NORMAL_GRAY) / 2).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun hueSector(r: Int, g: Int, b: Int, mx: Int, mn: Int): Int {
        val d = (mx - mn).toFloat()
        if (d <= 0f) return 12
        val hue = when (mx) {
            r -> 60f * ((g - b) / d)
            g -> 60f * ((b - r) / d + 2f)
            else -> 60f * ((r - g) / d + 4f)
        }
        val normalized = if (hue < 0f) hue + 360f else hue
        return ((normalized / 30f).toInt()) % 12
    }

    /** 底板纯色层以 alpha 盖在页面灰上时的有效色。 */
    fun blend(dark: Color, alpha: Float): Color {
        val a = alpha.coerceIn(0f, 1f)
        return Color(
            red = a * dark.red + (1f - a) * PAGE_GRAY.red,
            green = a * dark.green + (1f - a) * PAGE_GRAY.green,
            blue = a * dark.blue + (1f - a) * PAGE_GRAY.blue,
            alpha = 1f
        )
    }

    /** 安卓硬切：有效底色亮度 <128 用白字，否则 #1A1A1A，不留中间灰。 */
    fun textColorFor(bg: Color): Color {
        val lum = 0.299f * bg.red * 255f + 0.587f * bg.green * 255f + 0.114f * bg.blue * 255f
        return if (lum < 128f) Color.White else Color(0xFF1A1A1A)
    }

    /** 次级字：主字色朝当前有效底色掺 38%（安卓详情次级字做法）。 */
    fun textColorsFor(bg: Color): GradientTextColors {
        val primary = textColorFor(bg)
        return GradientTextColors(primary, lerp(primary, bg, 0.38f))
    }
}

data class GradientTextColors(val primary: Color, val secondary: Color)

/** 页面局部渐变字色；非主页/详情默认浅底深字，浮层不继承底下页面的字色。 */
val LocalGradientTextColors = compositionLocalOf {
    GradientTextColors(Color(0xFF1A1A1A), Color(0xFF555555))
}

/**
 * 由 LazyColumn 真实滚动偏移算底板 alpha：滚满 1200dp 全透（安卓同式）。
 * 结构固定为第一项 hero（640dp）+ 第二项内容块；返回主页时 listState 还在，
 * layoutInfo 直接给出真实位置，不再靠离开页面即销毁的高度表。
 */
@Composable
fun rememberGradientScrollAlpha(
    listState: LazyListState,
    firstItemHeight: Dp = 640.dp
): State<Float> {
    val density = LocalDensity.current
    val firstItemHeightPx = with(density) { firstItemHeight.toPx() }
    val travelPx = with(density) { 1200.dp.toPx() }
    return remember(listState, firstItemHeightPx, travelPx) {
        derivedStateOf {
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
            val scrolledPx = when {
                first == null -> 0f
                first.index == 0 -> -first.offset.toFloat()
                first.index == 1 -> firstItemHeightPx - first.offset.toFloat()
                else -> travelPx
            }.coerceAtLeast(0f)
            (1f - scrolledPx / travelPx).coerceIn(0f, 1f)
        }
    }
}

/** 负上边距：内容照常测量和绘制，但向列表报告的高度少 overlap，下一段位置不变。 */
fun Modifier.negativeTopMargin(overlap: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val overlapPx = overlap.roundToPx()
    layout(placeable.width, (placeable.height - overlapPx).coerceAtLeast(0)) {
        placeable.place(0, 0)
    }
}

private fun waveProfile(t: Float): Float {
    if (t <= 0f) return 0f
    if (t >= 1f) return 1f
    if (t < 0.4f) return t
    val u = (t - 0.4f) / 0.6f
    return 0.4f + 0.6f * (1f - (1f - u) * (1f - u))
}

/**
 * WaveFade 透明度模板：波长为宽/2.5，振幅 15dp，上下两端波幅收零；
 * 前 40% 线性、后 60% 减速。wave=false 时是原版直线淡化模板。
 */
private fun waveFadeMask(widthPx: Int, heightPx: Int, ampPx: Float, wave: Boolean): ImageBitmap? {
    if (widthPx <= 0 || heightPx <= 0) return null
    if (widthPx.toLong() * heightPx > 16L * 1024 * 1024) return null
    val waveLen = (widthPx / 2.5f).coerceAtLeast(1f)
    val waveX = FloatArray(widthPx) { x ->
        if (wave) (ampPx * sin(2.0 * PI * x / waveLen)).toFloat() else 0f
    }
    val bytes = ByteArray(widthPx * heightPx * 4)
    var pos = 0
    for (y in 0 until heightPx) {
        val t = y.toFloat() / heightPx
        val envelope = if (wave) sin(PI * t).toFloat() else 0f
        for (x in 0 until widthPx) {
            val shifted = (t - waveX[x] * envelope / heightPx).coerceIn(0f, 1f)
            val a = if (wave) waveProfile(shifted) else shifted
            bytes[pos++] = 0
            bytes[pos++] = 0
            bytes[pos++] = 0
            bytes[pos++] = (a * 255f).roundToInt().coerceIn(0, 255).toByte()
        }
    }
    val info = ImageInfo(widthPx, heightPx, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    return SkiaImage.makeRaster(info, bytes, widthPx * 4).toComposeImageBitmap()
}

/**
 * 内容块背景（安卓详情优化挂法）：调用方用 negativeTopMargin 把内容块拉到大图底部，
 * 本背景顶部 fadeHeight 是 WaveFade 窗口，窗口以下同色纯色一直延续到内容底部，
 * 淡化与内容底色是同一层，不靠两层颜色同步防分割线。
 * color 用 State 在绘制阶段读取，滚动改色不重组内容。
 */
@Composable
fun WaveFadeContentBox(
    color: State<Color>,
    fadeHeight: Dp,
    wave: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.roundToPx() }
        val fadePx = with(density) { fadeHeight.roundToPx() }
        val ampPx = with(density) { 15.dp.toPx() }
        val mask = remember(widthPx, fadePx, ampPx, wave) {
            if (fadePx > 0) waveFadeMask(widthPx, fadePx, ampPx, wave) else null
        }
        Box(
            Modifier
                .fillMaxWidth()
                .drawBehind {
                    val c = color.value
                    if (size.height > fadePx) {
                        drawRect(
                            color = c,
                            topLeft = Offset(0f, fadePx.toFloat()),
                            size = Size(size.width, size.height - fadePx)
                        )
                    }
                    if (mask != null && fadePx > 0) {
                        drawImage(
                            image = mask,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.roundToInt(), fadePx),
                            colorFilter = ColorFilter.tint(c)
                        )
                    } else if (fadePx > 0) {
                        drawRect(c, size = Size(size.width, fadePx.toFloat()))
                    }
                }
        ) {
            content()
        }
    }
}

/**
 * 大图底部波浪遮罩：把大图底部 fadeHeight 按 WaveFade 模板渐隐，
 * 露出其下内容块的同色背景。最终像素与安卓“底色淡化层盖图”一致，
 * 但标题/按钮在遮罩外绘制，不会被淡化层盖住。
 */
@Composable
fun Modifier.waveBottomMask(fadeHeight: Dp, wave: Boolean): Modifier {
    val density = LocalDensity.current
    val fadePx = with(density) { fadeHeight.roundToPx() }
    val ampPx = with(density) { 15.dp.toPx() }
    var widthPx by remember { mutableStateOf(0) }
    val mask = remember(widthPx, fadePx, ampPx, wave) {
        if (widthPx > 0 && fadePx > 0) waveFadeMask(widthPx, fadePx, ampPx, wave) else null
    }
    return this
        .onSizeChanged { widthPx = it.width }
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val m = mask
            if (m != null && fadePx > 0 && size.height > 0f) {
                drawImage(
                    image = m,
                    dstOffset = IntOffset(0, (size.height - fadePx).roundToInt()),
                    dstSize = IntSize(size.width.roundToInt(), fadePx),
                    blendMode = BlendMode.DstOut
                )
            }
        }
}
