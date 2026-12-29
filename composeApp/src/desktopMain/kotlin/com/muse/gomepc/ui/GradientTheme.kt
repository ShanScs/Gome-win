package com.muse.gomepc.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.layout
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

    fun lumOf(bg: Color): Float =
        0.299f * bg.red * 255f + 0.587f * bg.green * 255f + 0.114f * bg.blue * 255f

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
 * 分区已拆回独立 item（巨型单 item 让全部行常驻组合/绘制，滚动约 7fps），
 * 累计偏移 = 首个可见 item 之前各 item 高度之和 - 其 offset。
 * item 高度在滚动经过时记录到进程级缓存（按页面区分），返回页面时
 * listState 还在、高度表也在，alpha 不跳变；未记录过的 item 用估算值，
 * 滚过后自动校正。
 */
private val gradientItemSizeCache = mutableMapOf<String, MutableMap<Int, Int>>()

@Composable
fun rememberGradientScrollAlpha(
    listState: LazyListState,
    firstItemHeight: Dp = 640.dp,
    sizeCacheKey: String = "default"
): State<Float> {
    val density = LocalDensity.current
    val firstItemHeightPx = with(density) { firstItemHeight.toPx() }
    val travelPx = with(density) { 1200.dp.toPx() }
    val estimatePx = with(density) { 300.dp.toPx() }
    val sizes = gradientItemSizeCache.getOrPut(sizeCacheKey) { mutableMapOf() }
    // alpha 由滚动增量累计，不再用「估算高度表求和」算绝对偏移：
    // 估算值与真实 item 高度差几十 dp，item 尺寸被记录/校正的瞬间
    // 绝对偏移跳变，底色跟着跳一档，滚动中肉眼就是一闪（James 体感）。
    // 增量法：同一 item 在相邻两帧的 offset 差就是真实滚动距离，连续无跳。
    val alphaState = remember(listState, sizeCacheKey) { mutableStateOf(1f) }
    LaunchedEffect(listState, sizeCacheKey) {
        var scrollPx = -1f // -1=未初始化，首帧用绝对偏移估算（返回页面时不在顶部）
        var prevFirstIndex = -1
        var prevFirstOffset = 0
        var prevVisible = emptyMap<Int, Int>()
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.map { Triple(it.index, it.offset, it.size) }
        }.collect { visible ->
            if (visible.isEmpty()) return@collect
            visible.forEach { (index, _, size) -> sizes[index] = size }
            val first = visible.first()
            if (scrollPx < 0f) {
                var sum = 0f
                for (i in 0 until first.first) {
                    sum += sizes[i]?.toFloat() ?: if (i == 0) firstItemHeightPx else estimatePx
                }
                scrollPx = (sum - first.second).coerceAtLeast(0f)
            } else {
                val delta = when {
                    // 上一帧首项还在可见区：它的 offset 差就是滚动增量
                    visible.any { it.first == prevFirstIndex } ->
                        (prevFirstOffset - visible.first { it.first == prevFirstIndex }.second).toFloat()
                    // 本帧首项上一帧可见：同理
                    prevVisible.containsKey(first.first) ->
                        (prevVisible.getValue(first.first) - first.second).toFloat()
                    else -> null // 跳转/大幅滚动：回退绝对估算
                }
                if (delta != null) {
                    scrollPx = (scrollPx + delta).coerceAtLeast(0f)
                } else {
                    var sum = 0f
                    for (i in 0 until first.first) {
                        sum += sizes[i]?.toFloat() ?: if (i == 0) firstItemHeightPx else estimatePx
                    }
                    scrollPx = (sum - first.second).coerceAtLeast(0f)
                }
            }
            // 回到顶部强制归零，消除累计漂移
            if (first.first == 0 && first.second >= 0) scrollPx = 0f
            prevFirstIndex = first.first
            prevFirstOffset = first.second
            prevVisible = visible.associate { it.first to it.second }
            val next = (1f - scrollPx / travelPx).coerceIn(0f, 1f)
            if (kotlin.math.abs(next - alphaState.value) > 0.08f) {
                com.muse.gomepc.player.DebugLog.d("GradientDiag",
                    "alpha跳变 ${alphaState.value}->$next scrollPx=${scrollPx.toInt()} first=${first.first}/${first.second}")
            }
            alphaState.value = next
        }
    }
    return alphaState
}

/**
 * 渐变字色（硬切 + 迟滞）：有效底色亮度跨 128 翻白/深，但落在
 * 118..138 迟滞带内保持上一档，滚动在阈值附近来回时不闪。
 * alpha 量化到 1/64，只在档位真变时才下发新字色，不重组内容。
 */
@Composable
fun rememberGradientTextColors(
    darkColor: Color?,
    scrollAlpha: State<Float>
): State<GradientTextColors> {
    val state = remember(darkColor) {
        mutableStateOf(
            if (darkColor == null) GradientTextColors(Color(0xFF1A1A1A), Color(0xFF555555))
            else PosterDark.textColorsFor(PosterDark.blend(darkColor, scrollAlpha.value))
        )
    }
    LaunchedEffect(darkColor, scrollAlpha) {
        if (darkColor == null) {
            state.value = GradientTextColors(Color(0xFF1A1A1A), Color(0xFF555555))
            return@LaunchedEffect
        }
        snapshotFlow { kotlin.math.round(scrollAlpha.value * 64f) / 64f }.collect { a ->
            val bg = PosterDark.blend(darkColor, a)
            val lum = PosterDark.lumOf(bg)
            val prevPrimary = state.value.primary
            val primary = when {
                lum < 118f -> Color.White
                lum > 138f -> Color(0xFF1A1A1A)
                else -> prevPrimary
            }
            val next = GradientTextColors(primary, lerp(primary, bg, 0.38f))
            // 次级字随底色连续变会每步重组；只在主字翻档或次级字变化明显时下发
            val prev = state.value
            if (next.primary != prev.primary) {
                com.muse.gomepc.player.DebugLog.d("GradientDiag",
                    "字色翻转 lum=${lum.toInt()} alpha=$a")
            }
            if (next.primary != prev.primary ||
                kotlin.math.abs(next.secondary.red - prev.secondary.red) > 0.04f ||
                kotlin.math.abs(next.secondary.green - prev.secondary.green) > 0.04f ||
                kotlin.math.abs(next.secondary.blue - prev.secondary.blue) > 0.04f
            ) {
                state.value = next
            }
        }
    }
    return state
}

/** 分区纯色背景：颜色在绘制阶段读 State，滚动改色只重绘本分区背景，不重组内容。 */
fun Modifier.gradientSolidBg(color: State<Color>): Modifier = drawBehind {
    drawRect(color.value)
}

/** 负上边距：内容整体上移 overlap 压到大图底部，报告高度同步少 overlap，
 *  后续位置不变。只缩报告高度不上移会留出 overlap 高的空档（1.0.547 回归）。 */
fun Modifier.negativeTopMargin(overlap: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val overlapPx = overlap.roundToPx()
    layout(placeable.width, (placeable.height - overlapPx).coerceAtLeast(0)) {
        placeable.place(0, -overlapPx)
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
 * WaveFade 透明度模板：固定 720x220 一张，波长为宽/2.5，振幅 15/220，
 * 上下两端波幅收零；前 40% 线性、后 60% 减速。wave=false 时是直线淡化。
 * 模板与窗口尺寸、密度无关，绘制时缩放贴合；全进程只建两张（波浪/直线），
 * 换色只换 tint。旧实现按窗口全宽x220dp 逐像素建图、每页一份，
 * 改窗口尺寸每帧重建+重传纹理，是 GPU 提交停滞的诱因之一。
 */
private val waveFadeMaskCache = mutableMapOf<Boolean, ImageBitmap?>()

private fun waveFadeMask(wave: Boolean): ImageBitmap? =
    waveFadeMaskCache.getOrPut(wave) {
        val widthPx = 720
        val heightPx = 220
        val ampPx = 15f
        val waveLen = widthPx / 2.5f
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
        SkiaImage.makeRaster(info, bytes, widthPx * 4).toComposeImageBitmap()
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
    val density = LocalDensity.current
    val fadePx = with(density) { fadeHeight.roundToPx() }
    val mask = remember(wave) { if (fadePx > 0) waveFadeMask(wave) else null }
    Box(
        modifier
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

/**
 * 大图底部波浪淡化：把有效底色按 WaveFade 模板叠在大图底部 fadeHeight 上。
 * 像素结果与旧 DstOut 渐隐露底一致（图*(1-a)+底色*a），但不用离屏层：
 * 旧实现每页一个全宽x大图高 Offscreen 渲染目标，轮播三页常驻、
 * 每帧整图离屏重绘，是 GPU flush 停滞的主诱因。标题/按钮在遮罩外绘制。
 * color 用 State 在绘制阶段读取，滚动/换色不重组。
 */
@Composable
fun Modifier.waveBottomOverlay(
    color: State<Color>,
    fadeHeight: Dp,
    wave: Boolean,
    // 淡化窗口底边对齐到距顶 bottomAt 处（头图报告高 640dp、实际图高宽x9/16
    // 可溢出时用）：窗口在 640 处淡满接内容块纯色，溢出部分由调用方裁掉，
    // 不再压住内容块顶部的选集/卡片。null = 贴实际底边（旧行为）。
    bottomAt: Dp? = null
): Modifier {
    val density = LocalDensity.current
    val fadePx = with(density) { fadeHeight.roundToPx() }
    val bottomAtPx = bottomAt?.let { with(density) { it.roundToPx() } }
    val mask = remember(wave) { if (fadePx > 0) waveFadeMask(wave) else null }
    return this.drawWithContent {
        drawContent()
        val m = mask
        if (m != null && fadePx > 0 && size.height > 0f) {
            val bottomPx = minOf(size.height.roundToInt(), bottomAtPx ?: size.height.roundToInt())
            drawImage(
                image = m,
                dstOffset = IntOffset(0, (bottomPx - fadePx).coerceAtLeast(0)),
                dstSize = IntSize(size.width.roundToInt(), fadePx),
                colorFilter = ColorFilter.tint(color.value)
            )
        }
    }
}

/**
 * 竖版海报左右淡化：对应横板底部 WaveFade 向下淡化，竖版改左右两边
 * 向有效底色（PosterDark 渐变底）淡隐。fadeWidth 内底色 alpha 1→0，
 * 绘制阶段读 color State，滚动/换色不重组。无离屏层。
 */
@Composable
fun Modifier.sideFadeOverlay(
    color: State<Color>,
    fadeWidth: Dp = 96.dp
): Modifier {
    val density = LocalDensity.current
    val fadePx = with(density) { fadeWidth.toPx() }
    return this.drawWithContent {
        drawContent()
        if (fadePx > 0f && size.width > 0f) {
            val c = color.value
            val w = minOf(fadePx, size.width / 2f)
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(c, c.copy(alpha = 0f)),
                    startX = 0f, endX = w
                ),
                size = Size(w, size.height)
            )
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(c.copy(alpha = 0f), c),
                    startX = size.width - w, endX = size.width
                ),
                topLeft = Offset(size.width - w, 0f),
                size = Size(w, size.height)
            )
        }
    }
}
