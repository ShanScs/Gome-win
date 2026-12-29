package com.muse.gomepc.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.muse.gomepc.emby.Prefs
import com.muse.gomepc.emby.YambyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.rememberCoroutineScope
import com.muse.gomepc.emby.ServerEntry


import androidx.compose.foundation.border
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch

/** 详情页选的播放选项：版本/音轨/字幕，随 onPlay 一起传给播放器 */
data class PlaybackSelection(
    /** 选的版本 MediaSourceId，空=未指定（播放器按剧存版本名找源，再默认） */
    val mediaSourceId: String = "",
    /** 选的音轨 Emby 流 Index（播放器按 mpv ff-index 匹配），-1=未选择 */
    val audioIndex: Int = -1,
    /** 选的字幕 Emby 流 Index，-1=关闭字幕，-2=未选择 */
    val subtitleIndex: Int = -2,
    /** 选中的是外挂字幕（Emby IsExternal）：容器流里没有它，走下载管线 */
    val subtitleExternal: Boolean = false,
    /** 外挂字幕的 Emby 流 Index（下载路由用），-1=无 */
    val subtitleExternalIndex: Int = -1,
    /** 外挂字幕编码（srt/ass/vtt…），决定临时文件后缀 */
    val subtitleExternalCodec: String = ""
)

/** 详情版本弹窗数据：tid=选中集（电影为电影 id），names 含分辨率、sourceNames 为原始版本名 */
private data class DetailVersionDialog(
    val tid: String,
    val names: List<String>,
    val ids: List<String>,
    val sourceNames: List<String>
)

/** 详情音轨选项：index 为 Emby 流 Index，lang 为 Language 码（选时存语言偏好） */
private data class DetailAudioOption(val index: Int, val label: String, val lang: String)

/** 详情字幕选项：index 为 Emby 流 Index（-1=关闭），external 为 IsExternal */
private data class DetailSubOption(
    val index: Int,
    val label: String,
    val external: Boolean,
    val codec: String = ""
)

/** 首页媒体库排序版本号：Prefs.libOrder 不是 Compose 状态，排序保存后递增它触发重组 */
private var libOrderVersion by mutableStateOf(0)

/** 导航目标 */
sealed interface Screen {
    data object Home : Screen
    data object Search : Screen
    data object Favorites : Screen
    data object Settings : Screen
    data class Detail(
        val itemId: String,
        /** 当前正在播的那集（从播放器返回时传入，详情页用它标"当前集"，而不是用 playTicks 猜） */
        val currentEpisodeId: String? = null
    ) : Screen
    data class Player(
        val itemId: String,
        val itemName: String,
        val episodeId: String,
        val episodeIndex: Int,
        /** 断点续播位置（秒），0=从头播 */
        val startPositionSec: Double = 0.0,
        /** 详情页选的版本 MediaSourceId，空=未指定（按剧存版本名找源，再默认） */
        val mediaSourceId: String = "",
        /** 详情页选的音轨 Emby 流 Index，-1=未选择 */
        val audioIndex: Int = -1,
        /** 详情页选的字幕 Emby 流 Index，-1=关闭字幕，-2=未选择 */
        val subtitleIndex: Int = -2,
        /** 详情页选中的是外挂字幕（切集不带，Main 切集时用默认值） */
        val subtitleExternal: Boolean = false,
        val subtitleExternalIndex: Int = -1,
        val subtitleExternalCodec: String = ""
    ) : Screen
    data object ResumeList : Screen
    data class Library(val libId: String, val libName: String) : Screen
}

/**
 * App 主题色：只有原版（默认）与渐变两档。
 * 旧存档 "modern" 在初始化时迁移到原版：现代本就是原版布局加红色点缀且已半残，
 * 迁原版保留浅色布局习惯，不把用户突然扔进渐变底板。
 */
object GomeTheme {
    init {
        if (Prefs.theme == "modern") Prefs.theme = "original"
    }

    /** 当前是否为渐变主题（PosterDark 海报底板；切换后立即生效） */
    var gradient by mutableStateOf(Prefs.theme == "gradient")
        private set

    // 渐变字色不用全局状态：主页/详情按各自有效底板色通过
    // LocalGradientTextColors 页面局部下发（安卓硬切），其它页默认浅底深字。

    /** 应用主题并持久化："gradient"=渐变，其余（含旧 modern）=原版 */
    fun applyTheme(value: String) {
        val v = if (value == "gradient") "gradient" else "original"
        Prefs.theme = v
        gradient = v == "gradient"
    }

    val Bg: Color
        get() = Color(0xFFEFF0F2) // APP底色统一浅灰
    val CardBg: Color
        get() = Color.White
    val TextPrimary: Color
        @Composable get() = if (gradient) LocalGradientTextColors.current.primary else Color(0xFF1A1A1A)
    val TextSecondary: Color
        @Composable get() = if (gradient) LocalGradientTextColors.current.secondary else Color(0xFF555555)
    val Accent: Color
        get() = Color(0xFF2F6FED)
    val SidebarBg: Color
        get() = Color(0xFFECEDEF)

    /** 磨砂玻璃恒为浅色玻璃：两主题卡片统一浅底深字。 */
    val glassDark: Boolean
        get() = false

    /** 弹窗面板底：90% 白玻璃。二级弹窗与设置/服务器卡共用。 */
    val DialogBg: Color
        get() = Color(0xE6FFFFFF)
    /** 弹窗正文字：纯黑。 */
    val DialogText: Color
        get() = Color.Black
    /** 玻璃面次级字：#333338。#555 压在 #55 tint 半透明玻璃+海报上发虚（James 实机），
     *  加深到近正文但保留层级；设置导航未选中/说明/分组标题/版本号/行值共用。 */
    val DialogSubText: Color
        get() = Color(0xFF333338)
    /** 分隔线：#D8D8DE。 */
    val Divider: Color
        get() = Color(0xFFD8D8DE)
    /** 磨砂玻璃描边：MGlass.Stroke。 */
    val GlassStroke: Color
        get() = MGlass.Stroke
    /** 磨砂玻璃顶部高光：M 玻璃 #99FFFFFF。 */
    val GlassHighlight: Color
        get() = MGlass.HighlightTop
    /** 玻璃卡内强调色：原版蓝 #2F6FED。 */
    val GlassAccent: Color
        get() = Color(0xFF2F6FED)
    /** 真磨砂（背景已模糊）时压在模糊层上的 tint：M 玻璃 #55FFFFFF，与安卓一致 */
    val GlassTint: Color
        get() = MGlass.Tint
}

/** 红心 vector 图标（对齐 Android ic_heart_red，#F44336） */
@Composable
fun HeartIcon(
    modifier: Modifier = Modifier,
    color: Color = Color(0xFFF44336)
) {
    val path = remember {
        PathParser().parsePathString(
            "M12,21.35l-1.45,-1.32C5.4,15.36 2,12.28 2,8.5 2,5.42 4.42,3 7.5,3c1.74,0 3.41,0.81 4.5,2.09C13.09,3.81 14.76,3 16.5,3 19.58,3 22,5.42 22,8.5c0,3.78 -3.4,6.86 -8.55,11.54L12,21.35z"
        ).toPath()
    }
    Canvas(modifier = modifier) {
        val sc = size.minDimension / 24f
        val dx = (size.width - 24f * sc) / 2f
        val dy = (size.height - 24f * sc) / 2f
        withTransform({ translate(dx, dy); scale(sc, sc) }) {
            drawPath(path, color)
        }
    }
}

/** 加载中占位 */
@Composable
fun LoadingBox(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = GomeTheme.Accent)
    }
}

/** 错误提示（带重试） */
@Composable
fun ErrorBox(msg: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("加载失败", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1A1A1A))
            Spacer(Modifier.height(8.dp))
            Text(
                msg.take(200),
                fontSize = 13.sp,
                color = Color(0xFF555555),
                modifier = Modifier.padding(horizontal = 32.dp),
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.TextButton(onClick = onRetry) {
                Text("重试", color = GomeTheme.Accent, fontSize = 14.sp)
            }
        }
    }
}


/** 海报：真实模式用 EmbyImage，演示模式用渐变占位 */
@Composable
fun PosterImage(
    item: UiMediaItem,
    modifier: Modifier = Modifier,
    corner: androidx.compose.ui.unit.Dp = 14.dp
) {
    if (item.imageUrl != null) {
        EmbyImage(
            url = item.imageUrl,
            contentDescription = item.name,
            modifier = modifier.clip(RoundedCornerShape(corner)),
            fallback = { PosterGradient(item = item, corner = corner, modifier = Modifier.fillMaxSize()) }
        )
    } else {
        PosterGradient(item = item, corner = corner, modifier = modifier)
    }
}

@Composable
private fun PosterGradient(
    item: UiMediaItem,
    corner: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier
) {
    val (c1, c2) = posterColors(item.hue)
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(corner))
            .background(Brush.verticalGradient(listOf(c1, c2))),
        contentAlignment = Alignment.Center
    ) {
        Text(
            item.name.take(1),
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White.copy(alpha = 0.85f)
        )
        if (item.rating != null) {
            Text(
                item.rating,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0x99000000))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )
        }
    }
}

/** 继续观看卡片（对齐 Android item_resume.xml：200×112dp，圆角 14dp，徽章+进度条） */
@Composable
fun ResumeCard(
    item: UiMediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(4.dp)
    ) {
        Box(
            Modifier
                .width(200.dp)
                .height(112.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFFE0E0E0))
                .then(Modifier)
        ) {
            if (item.imageUrl != null) {
                EmbyImage(
                    url = item.imageUrl,
                    contentDescription = item.name,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                PosterGradient(item = item, corner = 14.dp, modifier = Modifier.fillMaxSize())
            }
            // 剩余时间徽章：左下角
            if (item.badge != null) {
                Text(
                    item.badge,
                    fontSize = 11.sp,
                    // 固定原版蓝字配浅蓝底
                    color = Color(0xFF2F6FED),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFDCE9FB))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
            // 播放进度条：底部 3dp，轨道 #40FFFFFF，进度 #FFFFFF（对齐 bg_progress）
            if (item.progress != null && item.progress > 0f) {
                Box(
                    Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x40FFFFFF))
                ) {
                    Box(
                        Modifier.fillMaxWidth(item.progress)
                            .fillMaxHeight()
                            .background(Color.White)
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.name,
            fontSize = 14.sp,
            color = GomeTheme.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(200.dp)
        )
        if (item.subtitle.isNotEmpty()) {
            Text(
                item.subtitle,
                fontSize = 12.sp,
                color = GomeTheme.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(200.dp)
            )
        }
    }
}

/** 首页宫格卡片（对齐 Android item_poster_h.xml：120×170dp，圆角 14dp） */
@Composable
fun ItemCard(
    item: UiMediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(4.dp)
    ) {
        Box(
            Modifier
                .width(120.dp)
                .height(170.dp)
                .clip(RoundedCornerShape(14.dp))
                .then(Modifier)
        ) {
            PosterImage(
                item,
                corner = 14.dp,
                modifier = Modifier.fillMaxSize()
            )
            // 集数徽章：右上角 28dp 圆形，13sp 粗体 #2F6FED
            if (item.episodeCount > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(28.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(Color(0xFFDCE9FB)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        item.episodeCount.toString(),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = GomeTheme.Accent
                    )
                }
            }
            // 收藏红心：左上角 28dp（对齐 Android ivFavHeart）
            if (item.isFavorite) {
                HeartIcon(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .size(28.dp)
                )
            }
            // 继续观看进度条
            if (item.progress != null && item.progress > 0f) {
                Box(
                    Modifier.align(Alignment.BottomStart)
                        .fillMaxWidth(item.progress)
                        .height(3.dp)
                        .background(GomeTheme.Accent)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.name,
            fontSize = 13.sp,
            color = GomeTheme.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(120.dp)
        )
        Text(
            item.year,
            fontSize = 11.sp,
            color = GomeTheme.TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.width(120.dp)
        )
    }
}

/** 首页：继续观看 + 各媒体库横排（参考 MainFragment 横屏版） */
@Composable
fun HomeScreen(
    onItemClick: (UiMediaItem) -> Unit,
    onResumeMore: () -> Unit = {},
    onServerIconClick: () -> Unit = {},
    onLibraryClick: (UiLibrary) -> Unit = {},
    listState: androidx.compose.foundation.lazy.LazyListState? = null,
    onCarouselAnimating: (Boolean) -> Unit = {}
) {
    // 主页数据只在第一次启动时后台加载一次，之后切回直接用缓存
    LaunchedEffect(Unit) { HomeDataCache.ensureLoaded() }
    val libs = HomeDataCache.libs
    val libItems = HomeDataCache.libItems
    val resume = HomeDataCache.resume
    val latest = HomeDataCache.latest
    val error = HomeDataCache.error
    // 渐变主题：主页背景跟当前轮播海报主色走（BannerCarousel 上报）。
    // 状态按服务器 + 轮播候选批次 key 化，切服/换批不沿用上一批的底板色。
    val bannerCandidateIds = remember(libs, latest, libItems) {
        (if (!latest.isNullOrEmpty()) latest!!
        else libs?.firstOrNull()?.let { libItems[it.id]?.take(40) } ?: emptyList())
            .distinctBy { it.id }.map { it.id }
    }
    val bannerStateKey = Prefs.currentServerKey() + "|" + bannerCandidateIds.joinToString(",")
    var bannerBg by remember(bannerStateKey) { mutableStateOf<Int?>(null) }
    var bannerBgDone by remember(bannerStateKey) { mutableStateOf(false) }
    var heroVisible by remember(bannerStateKey) { mutableStateOf(true) }

    when {
        error != null -> ErrorBox(error!!, onRetry = { HomeDataCache.retry() })
        libs == null -> LoadingBox()
        else -> {
            // 应用用户自定义的媒体库排序
            // libOrderVersion：Prefs.libOrder 不是 Compose 状态，排序保存后递增版本号触发重组
            val orderedLibs = remember(libs, libOrderVersion) {
                val order = Prefs.libOrder.split(",").filter { it.isNotBlank() }
                if (order.isEmpty()) libs!!.distinctBy { it.id }
                else {
                    val libMap = libs!!.associateBy { it.id }
                    val sorted = order.mapNotNull { libMap[it] }
                    val remaining = libs!!.filter { it.id !in order.toSet() }
                    (sorted + remaining).distinctBy { it.id }
                }
            }
            val bannerItems = bannerCandidateIds.mapNotNull { id ->
                (latest ?: emptyList()).firstOrNull { it.id == id }
                    ?: libs?.firstOrNull()?.let { lib -> libItems[lib.id]?.firstOrNull { it.id == id } }
            }
            LaunchedEffect(bannerStateKey, bannerItems.isEmpty()) {
                if (bannerItems.isEmpty()) {
                    bannerBg = null
                    bannerBgDone = true
                    heroVisible = false
                }
            }
            // 安卓底板模型：PosterDark 纯色层整屏盖在页面灰上，alpha 随真实滚动偏移
            // 在 1200dp 行程内变透；换页停稳瞬时换色，不做 tween。
            val homeListState = listState ?: rememberLazyListState()
            // 滚动误触防护：纵向滚动中/停滚 250ms 内的条目点击不导航。
            // 拖动滚动松手落在轮播/卡片上曾触发 clickable，内部切到详情
            // 组合而画面还停在首页（1.0.551 James 未进详情却有 NAV 日志）。
            var lastHomeScrollEndMs by remember { mutableStateOf(0L) }
            LaunchedEffect(homeListState) {
                var wasScrolling = false
                androidx.compose.runtime.snapshotFlow { homeListState.isScrollInProgress }.collect { scrolling ->
                    if (wasScrolling && !scrolling) lastHomeScrollEndMs = System.currentTimeMillis()
                    wasScrolling = scrolling
                }
            }
            fun guardedHomeItemClick(item: UiMediaItem, source: String) {
                val sinceScrollEnd = System.currentTimeMillis() - lastHomeScrollEndMs
                if (homeListState.isScrollInProgress || sinceScrollEnd < 250) {
                    com.muse.gomepc.player.DebugLog.d("NAV",
                        "忽略滚动误触 source=$source name=${item.name} scrolling=${homeListState.isScrollInProgress} sinceScrollEnd=${sinceScrollEnd}ms")
                    return
                }
                com.muse.gomepc.player.DebugLog.d("NAV", "homeClick source=$source name=${item.name} type=${item.type}")
                onItemClick(item)
            }
            val homeScrollAlpha = rememberGradientScrollAlpha(homeListState, sizeCacheKey = "home")
            val homeDarkColor = if (GomeTheme.gradient && bannerBgDone) bannerBg?.let { Color(it) } else null
            val homeEffectiveBgState = remember(homeDarkColor, homeScrollAlpha) {
                derivedStateOf {
                    homeDarkColor?.let { PosterDark.blend(it, homeScrollAlpha.value) } ?: GomeTheme.Bg
                }
            }
            val homeTextColors by rememberGradientTextColors(homeDarkColor, homeScrollAlpha)
            val homeFadeHeight = if (GomeTheme.gradient) 220.dp else 140.dp
            val homeContentOverlap = if (bannerItems.isNotEmpty() && heroVisible) homeFadeHeight else 0.dp
            // 预取限量：在屏量 18 张（继续观看可见+首行），不再预取 48 张把
            // 缓存主动填到贴上限（安卓绑定才加载、无预取）。轮播只预下一页大图。
            val prefetchUrls = remember(resume, orderedLibs, libItems) {
                val urls = mutableListOf<String>()
                resume?.forEach { it.imageUrl?.let(urls::add) }
                orderedLibs.forEach { lib -> libItems[lib.id]?.forEach { it.imageUrl?.let(urls::add) } }
                urls.distinct().take(18)
            }
            // 538 诊断：首页实际渲染规模（数据变化时记一行，滚动不记）
            LaunchedEffect(orderedLibs, libItems, resume, latest, prefetchUrls) {
                val rows = orderedLibs.count { !libItems[it.id].isNullOrEmpty() }
                com.muse.gomepc.player.DebugLog.d("HomeDiag",
                    "首页渲染 库=${orderedLibs.size} 有条目行=$rows 继续观看=${resume?.size ?: -1} " +
                    "最近添加=${latest?.size ?: -1} 各库条目=[${orderedLibs.joinToString(",") { "${it.name}:${libItems[it.id]?.size ?: -1}" }}] " +
                    "条目合计=${libItems.values.sumOf { it.size }} 预取图=${prefetchUrls.size}")
            }
            // 预取收敛：串行一张张预（不占满 4 路限流堵首屏），滚动中暂停、停滚续预
            LaunchedEffect(prefetchUrls) {
                for (u in prefetchUrls) {
                    while (homeListState.isScrollInProgress) kotlinx.coroutines.delay(200)
                    EmbyImageLoader.load(u)
                }
            }
            androidx.compose.runtime.CompositionLocalProvider(
                LocalGradientTextColors provides homeTextColors
            ) {
            Box(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
                if (homeDarkColor != null) {
                    Box(
                        Modifier.fillMaxSize().drawBehind {
                            drawRect(homeDarkColor.copy(alpha = homeScrollAlpha.value))
                        }
                    )
                }
            LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 110.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
            state = homeListState
        ) {
            // 顶部轮播（最新入库）：latest 为空时用第一个媒体库的数据兜底；
            // bannerItems 已在 LazyColumn 外按 id 去重并作为底板状态批次键。
            // 轮播图置顶全宽、直通顶边；顶栏已统一为透明悬浮标题栏（Main.GomeApp 叠加）
            if (bannerItems.isNotEmpty()) {
                item(key = "home-banner", contentType = "banner") {
                    Box(modifier = Modifier.fillMaxWidth().zIndex(1f)) {
                        BannerCarousel(
                            items = bannerItems,
                            onItemClick = { guardedHomeItemClick(it, "carousel") },
                            onBannerBgChange = { bannerBg = it; bannerBgDone = true },
                            onHeroVisibleChange = { heroVisible = it },
                            fadeColor = homeEffectiveBgState,
                            autoAdvancePaused = { homeListState.isScrollInProgress },
                            onAnimatingChange = onCarouselAnimating
                        )
                    }
                }
            }
            // 分区各自独立 item 恢复懒加载回收（巨型单 item 让全部行常驻
            // 组合/绘制，滚动约 7fps）；首分区带 WaveFade 负边距挂法重叠
            // 轮播底部，其余分区纯色背景同色延续，无交接分割线。
            // 分区顺序保持 PC 现状：继续观看→媒体库→各库。
            var homeFirstSection = true
            // 继续观看（放媒体库上面）
            if (!resume.isNullOrEmpty()) {
                val isFirst = homeFirstSection; homeFirstSection = false
                item(key = "home-resume", contentType = "resume-row") {
                    HomeSectionBox(isFirst, homeContentOverlap, homeEffectiveBgState) {
                        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 36.dp)) {
                            SectionHeader("继续观看", "更多", onAction = onResumeMore)
                            val resumeItems = resume!!
                            ArrowScrollRow(
                                itemCount = resumeItems.size,
                                itemKey = { idx -> "${resumeItems[idx].id}#$idx" }, cardType = "resume-card"
                            ) { idx ->
                                ResumeCard(resumeItems[idx], onClick = { guardedHomeItemClick(resumeItems[idx], "resume-card") })
                            }
                        }
                    }
                }
            }
            // 媒体库横排（对齐 Android：tvLibTitle + rvLibs）
            if (orderedLibs.isNotEmpty()) {
                val isFirst = homeFirstSection; homeFirstSection = false
                item(key = "home-libs", contentType = "libs-row") {
                    HomeSectionBox(isFirst, homeContentOverlap, homeEffectiveBgState) {
                        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp)) {
                            SectionHeader("媒体库", "")
                            ArrowScrollRow(
                                itemCount = orderedLibs.size,
                                contentPadding = PaddingValues(end = 12.dp),
                                itemKey = { idx -> "${orderedLibs[idx].id}#$idx" }, cardType = "library-card"
                            ) { idx ->
                                val lib = orderedLibs[idx]
                                LibraryCard(
                                    lib = lib,
                                    posters = (libItems[lib.id] ?: emptyList()).take(4),
                                    onClick = { onLibraryClick(lib) }
                                )
                            }
                        }
                    }
                }
            }
            orderedLibs.forEach { lib ->
                val items = libItems[lib.id] ?: emptyList()
                if (items.isNotEmpty()) {
                    val isFirst = homeFirstSection; homeFirstSection = false
                    item(key = "home-lib-${lib.id}", contentType = "lib-row") {
                        HomeSectionBox(isFirst, homeContentOverlap, homeEffectiveBgState) {
                            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp)) {
                                SectionHeader(lib.name, "更多", onAction = { onLibraryClick(lib) })
                                ArrowScrollRow(
                                    itemCount = items.size,
                                    itemKey = { idx -> "${items[idx].id}#$idx" }, cardType = "item-card"
                                ) { idx ->
                                    ItemCard(items[idx], onClick = { guardedHomeItemClick(items[idx], "library-card") })
                                }
                            }
                        }
                    }
                }
            }
        }
            }
            }
        }
    }
}

/**
 * 主页分区背景：首分区用 WaveFade 负边距挂法重叠轮播底部（淡化与底色同层），
 * 其余分区纯色背景同色延续。颜色都在绘制阶段读 State，滚动改色不重组内容。
 */
@Composable
private fun HomeSectionBox(
    isFirst: Boolean,
    overlap: androidx.compose.ui.unit.Dp,
    color: androidx.compose.runtime.State<Color>,
    content: @Composable () -> Unit
) {
    if (isFirst) {
        WaveFadeContentBox(
            color = color,
            fadeHeight = overlap,
            wave = GomeTheme.gradient,
            modifier = Modifier.negativeTopMargin(overlap)
        ) {
            Column(Modifier.padding(top = overlap)) { content() }
        }
    } else {
        Box(Modifier.fillMaxWidth().gradientSolidBg(color)) { content() }
    }
}

@Composable
private fun SectionHeader(title: String, action: String, onAction: (() -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth().height(36.dp).padding(bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.TextPrimary)
        Spacer(Modifier.weight(1f))
        if (action.isNotEmpty()) Text(
            action,
            fontSize = 14.sp,
            color = GomeTheme.Accent,
            modifier = Modifier.padding(horizontal = 8.dp)
                .clickable(enabled = onAction != null) { onAction?.invoke() }
        )
    }
}

/**
 * 带左右箭头的横向滚动行（PC端无法触摸滑动，用箭头翻页）。
 * @param content 每一项的内容，参数为 item 索引
 * @param initialCenterIndex 初始时居中显示的项索引（-1=不滚动）
 */
@Composable
fun ArrowScrollRow(
    itemCount: Int,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(12.dp),
    initialCenterIndex: Int = -1,
    centerIndex: Int = -1,
    // 稳定 key：数据刷新换项时旧卡离屏层不串到新卡；不传则按索引（详情选集行不变）
    itemKey: ((Int) -> Any)? = null,
    cardType: String = "card",
    itemContent: @Composable (Int) -> Unit
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // 初始滚动到指定项居中
    LaunchedEffect(initialCenterIndex, itemCount) {
        if (initialCenterIndex in 0 until itemCount) {
            // 居中：目标项放在可见区域中间
            listState.scrollToItem(
                index = (initialCenterIndex - 2).coerceAtLeast(0)
            )
        }
    }
    // 当 centerIndex 变化时滚动到居中（用于数据异步加载后）
    LaunchedEffect(centerIndex, itemCount) {
        if (centerIndex in 0 until itemCount && centerIndex != initialCenterIndex) {
            listState.scrollToItem(
                index = (centerIndex - 2).coerceAtLeast(0)
            )
        }
    }
    // 是否可向左/右滚动
    val canScrollLeft by remember { derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 } }
    val canScrollRight by remember { derivedStateOf { listState.canScrollForward } }
    Box(modifier = modifier) {
        LazyRow(
            state = listState,
            horizontalArrangement = horizontalArrangement,
            contentPadding = contentPadding,
            modifier = Modifier.fillMaxWidth()
        ) {
            items(itemCount, key = { idx -> itemKey?.invoke(idx) ?: idx }, contentType = { cardType }) { idx -> itemContent(idx) }
        }
        // 左箭头
        if (canScrollLeft) {
            Box(
                Modifier.align(Alignment.CenterStart)
                    .padding(start = 4.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFBFBFBF))
                    .clickable {
                        scope.launch {
                            val target = (listState.firstVisibleItemIndex - 3).coerceAtLeast(0)
                            listState.animateScrollToItem(target)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("‹", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1A1A1A))
            }
        }
        // 右箭头
        if (canScrollRight) {
            Box(
                Modifier.align(Alignment.CenterEnd)
                    .padding(end = 4.dp)
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFBFBFBF))
                    .clickable {
                        scope.launch {
                            val target = listState.firstVisibleItemIndex + 3
                            listState.animateScrollToItem(target)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("›", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1A1A1A))
            }
        }
    }
}

/**
 * 继续观看完整列表（对齐 Android activity_resume_list.xml）
 */
@Composable
fun ResumeListScreen(
    onItemClick: (UiMediaItem) -> Unit,
    onBack: () -> Unit
) {
    var items by remember { mutableStateOf<List<UiMediaItem>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(reloadKey) {
        try {
            error = null; items = null
            items = Repo.resumeItems()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "未知错误"
        }
    }

    Column(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
        // 顶栏（顶部留出统一透明标题栏高度）
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 76.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "←",
                fontSize = 24.sp,
                color = GomeTheme.TextPrimary,
                modifier = Modifier.size(40.dp)
                    .clickable(onClick = onBack),
                textAlign = TextAlign.Center
            )
            Text(
                "继续观看",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = GomeTheme.TextPrimary,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.size(40.dp))
        }
        when {
            error != null -> ErrorBox(error!!, onRetry = { reloadKey++ }, Modifier.weight(1f))
            items == null -> LoadingBox(Modifier.weight(1f))
            items!!.isEmpty() -> Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text("暂无观看记录", fontSize = 14.sp, color = GomeTheme.TextSecondary)
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Adaptive(220.dp),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(
                    start = 12.dp, end = 12.dp, top = 4.dp, bottom = 110.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(items!!) { item ->
                    // 网格版继续观看卡片（复用 ResumeCard，宽度自适应）
                    ResumeCard(item, onClick = { onItemClick(item) })
                }
            }
        }
    }
}

/**
 * 竖版海报头图（轮播无横图兜底 / 详情只有竖版共用，James 定）：
 * 同一张竖图放大模糊铺满背景压暗，清晰竖图高度与横板一致 640dp
 * 居中完整显示、左右硬边无淡化；底部再叠 WaveFade 接内容块，
 * 左下暗角保证标题白字可读。布局高度/顺序/圆角不动。
 * 模糊层用 fallbackUrl 小图（Primary 400）静态 BlurEffect，不整屏重录，
 * 避免加重首页卡死；清晰图仍用大图原图不降。
 */
@Composable
private fun VerticalPosterHero(
    url: String?,
    fallbackUrl: String?,
    fadeColor: androidx.compose.runtime.State<Color>,
    fadeHeight: Dp,
    wave: Boolean,
    bottomAt: Dp? = null,
    keepPrevious: Boolean = false
) {
    // 只裁图片/模糊/暗角层到 640（窄窗口取实际高），不裁外层：
    // 轮播实测高宽x9/16（默认窗 675）溢出显示是原版式，标题列底边在
    // 664 溢出区，裁整个 pager 会改海报显示高并切简介行（1.0.582 教训）。
    // 图层裁到 640 后模糊背景+暗角不再溢到内容块成黑条，640 以下露出
    // 内容块同色背景，标题列原位绘制在其上。
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val visualHeight = minOf(640.dp, maxHeight)
        Box(
            Modifier.fillMaxWidth()
                .height(visualHeight)
                .clipToBounds()
                .drawBehind { drawRect(fadeColor.value) }
                .waveBottomOverlay(
                    color = fadeColor,
                    fadeHeight = fadeHeight,
                    wave = wave,
                    bottomAt = bottomAt?.let { minOf(it, visualHeight) } ?: visualHeight
                )
        ) {
            // 背景：同一张竖图小图放大铺满 + 静态模糊压暗（效果图 blur 48）
            EmbyImage(
                url = fallbackUrl ?: url,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    renderEffect = BlurEffect(48f, 48f, TileMode.Clamp)
                    scaleX = 1.15f
                    scaleY = 1.15f
                },
                contentScale = ContentScale.Crop,
                fallbackUrl = url,
                keepPrevious = keepPrevious
            )
            Box(Modifier.fillMaxSize().background(Color(0x2E000000)))
            // 清晰竖图同高 640、宽按 2:3，居中硬边，左右淡化取消
            Box(
                Modifier.align(Alignment.TopCenter)
                    .height(visualHeight)
                    .aspectRatio(2f / 3f)
            ) {
                EmbyImage(
                    url = url,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    fallbackUrl = fallbackUrl,
                    keepPrevious = keepPrevious
                )
            }
            // 左下暗角（标题/按钮区），不压满整图
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to Color(0x8C000000),
                        0.45f to Color.Transparent
                    )
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0.55f to Color.Transparent,
                        1f to Color(0xB3000000)
                    )
                )
            )
        }
    }
}

/**
 * 顶部轮播大图（全宽横幅，对齐用户截图样式）。
 * 全宽 backdrop 大图，底部渐变叠加标题/评分/年份/类型/简介，圆点指示器，自动轮播。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun BannerCarousel(
    items: List<UiMediaItem>,
    onItemClick: (UiMediaItem) -> Unit,
    // 渐变主题：停稳页的 PosterDark 底板色上报给主页；hero 是否占位供内容块决定重叠
    onBannerBgChange: (Int?) -> Unit = {},
    onHeroVisibleChange: (Boolean) -> Unit = {},
    // 大图底部淡化叠的有效底色（与内容块背景同色，绘制阶段读取）
    fadeColor: androidx.compose.runtime.State<Color>,
    // 纵向滚动中暂停自动翻页，避免翻页动画与滚动叠加掉帧
    autoAdvancePaused: () -> Boolean = { false },
    onAnimatingChange: (Boolean) -> Unit = {}
) {
    if (items.isEmpty()) return
    // 轮播优先横图：Thumb/Backdrop 有横板海报/横板剧照才上横版；
    // 候选全部判定完一张横图都没有时，竖版 Primary 兜底上轮播（James 定，
    // 背景竖图模糊铺满、竖图同高 640 硬边），不整块消失。
    // 横竖要加载后看尺寸才知道：判定在后台做、结果缓存（EmbyImageLoader），
    // 判定通过的条目才进横版列表——未判定/判定不过的先不显示，
    // 不会先闪竖图/空白再消失；判定完的横图条目陆续补上
    var verdicts by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    // 横版列表 = 判定通过的前 12 条（候选池 40 条最新入库，最新优先）；
    // 判定缓存里已有的（换批/重进首页）同步命中不等待
    fun bannerChain(item: UiMediaItem) = listOfNotNull(item.thumbUrl, item.backdropUrl).distinct()
    val landscapeItems = items.filter {
        verdicts[it.id] == true || EmbyImageLoader.cachedBannerLandscape(bannerChain(it)) == true
    }.take(12)
    val checking = landscapeItems.size < 12 && items.any {
        it.id !in verdicts && EmbyImageLoader.cachedBannerLandscape(bannerChain(it)) == null
    }
    // 竖版兜底只在判定全部完成且零横图时启用；有横图保持现状只上横图
    val verticalMode = landscapeItems.isEmpty() && !checking
    val visibleItems = if (verticalMode)
        items.filter { !it.primaryLargeUrl.isNullOrBlank() || !it.imageUrl.isNullOrBlank() }.take(12)
    else landscapeItems
    // 后台判定：4 条并行判定（判定用 800 小图，见
    // EmbyImageLoader.checkBannerLandscape），按候选顺序收结果保持最新优先，
    // 凑满 12 条横图就停、后面的不再判定省流量。已知没 Thumb/Backdrop 的条目
    // 候选链为空、直接判不过不发请求（ImageTags，见 UiModels）。
    // 预加载/预取主色只做当前页+下一页（见下方 targetPage effect），
    // 不再 12 张大图全预加载全取色——那是启动期卡死的大头。
    // key 用条目 id 列表，数据刷新换批才重跑；已判定过的直接命中缓存不重复判定
    androidx.compose.runtime.LaunchedEffect(items.map { it.id }) {
        val diagT0 = System.nanoTime()
        val diagCached = items.map { EmbyImageLoader.cachedBannerLandscape(bannerChain(it)) }
        com.muse.gomepc.player.DebugLog.d("BannerDiag",
            "判定开始 候选=${items.size} 已缓存过=${diagCached.count { it == true }} " +
            "已缓存不过=${diagCached.count { it == false }} 未判定=${diagCached.count { it == null }} " +
            "无横图候选链=${items.count { bannerChain(it).isEmpty() }}")
        var diagChecked = 0; var diagFailed = 0
        kotlinx.coroutines.coroutineScope {
            var passed = 0
            var index = 0
            while (index < items.size && passed < 12) {
                val window = items.subList(index, minOf(index + 2, items.size))
                val deferreds = window.map { item ->
                    async { EmbyImageLoader.checkBannerLandscape(bannerChain(item)) }
                }
                for ((item, deferred) in window.zip(deferreds)) {
                    if (passed >= 12) {
                        deferred.cancel()
                        continue
                    }
                    val ok = deferred.await()
                    diagChecked++; if (!ok) diagFailed++
                    if (verdicts[item.id] != ok) verdicts = verdicts + (item.id to ok)
                    if (ok) passed++
                }
                index += window.size
            }
            com.muse.gomepc.player.DebugLog.d("BannerDiag",
                "判定完成 候选=${items.size} 本轮判定=$diagChecked 过=$passed 不过=$diagFailed " +
                "耗时=${(System.nanoTime() - diagT0) / 1_000_000}ms")
        }
    }
    // pager 状态在提前 return 之前声明，避免条件组合让 remember 槽位错位
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(pageCount = { visibleItems.size })
    // 安卓换色时机：滑动途中保持上一张底板色，停稳到新页才瞬时换色。原版不取色。
    androidx.compose.runtime.LaunchedEffect(pagerState, visibleItems, verticalMode, GomeTheme.gradient) {
        if (!GomeTheme.gradient) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { pagerState.settledPage }.collect { page ->
            val item = visibleItems.getOrNull(page) ?: return@collect
            // 竖版兜底取色用 Primary（landscapeOnly=false）；横版照旧只认横图
            val urls = if (verticalMode) listOfNotNull(item.primaryLargeUrl, item.imageUrl).distinct()
                else listOfNotNull(item.thumbUrl, item.backdropUrl).distinct()
            if (urls.isEmpty()) {
                onBannerBgChange(null)
            } else {
                val cached = EmbyImageLoader.cachedFirstBg(urls, landscapeOnly = !verticalMode)
                if (cached != null) onBannerBgChange(cached.takeIf { it != 0 })
                else onBannerBgChange(EmbyImageLoader.firstBg(urls, landscapeOnly = !verticalMode))
            }
        }
    }
    // 预取只预目标页下一页：大图两主题都预（翻页不闪），底板色只渐变预；
    // 不再全 12 页预缓存，避免 2560 大图挤爆图片缓存互相淘汰。
    androidx.compose.runtime.LaunchedEffect(pagerState.targetPage, visibleItems, verticalMode, GomeTheme.gradient) {
        if (visibleItems.size > 1) {
            val next = visibleItems[(pagerState.targetPage + 1) % visibleItems.size]
            val nextUrls = if (verticalMode) listOfNotNull(next.primaryLargeUrl, next.imageUrl).distinct()
                else listOfNotNull(next.thumbUrl, next.backdropUrl).distinct()
            if (GomeTheme.gradient) EmbyImageLoader.firstBg(nextUrls, landscapeOnly = !verticalMode)
            nextUrls.firstOrNull()?.let { EmbyImageLoader.load(it) }
        }
    }
    // hero 占位状态上报主页；候选全部判定不过时显式上报无色，不保留旧底板。
    androidx.compose.runtime.LaunchedEffect(visibleItems.isEmpty(), checking) {
        onHeroVisibleChange(visibleItems.isNotEmpty() || checking)
        if (visibleItems.isEmpty() && !checking) onBannerBgChange(null)
    }
    // 翻页动画状态上报 Main：帧心跳只在动画时预期帧，空闲不强制帧
    LaunchedEffect(pagerState) {
        androidx.compose.runtime.snapshotFlow { pagerState.isScrollInProgress }.collect { onAnimatingChange(it) }
    }
    // 用户拖动时暂停自动轮播（否则自动滚动与手动滑动打架）
    var autoPaused by remember { mutableStateOf(false) }
    LaunchedEffect(pagerState) {
        pagerState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is androidx.compose.foundation.interaction.DragInteraction.Start -> autoPaused = true
                is androidx.compose.foundation.interaction.DragInteraction.Stop,
                is androidx.compose.foundation.interaction.DragInteraction.Cancel -> autoPaused = false
            }
        }
    }
    // 自动轮播：每 5 秒切换；可见列表判定期间会陆续变长，用 updatedState 读最新页数
    val visibleCount by androidx.compose.runtime.rememberUpdatedState(visibleItems.size)
    androidx.compose.runtime.LaunchedEffect(pagerState) {
        while (true) {
            kotlinx.coroutines.delay(5000)
            if (!autoPaused && !autoAdvancePaused() && visibleCount > 1) {
                val next = (pagerState.currentPage + 1) % visibleCount
                pagerState.animateScrollToPage(next)
            }
        }
    }
    if (visibleItems.isEmpty()) {
        // 还在判定且一页都没通过：先占住轮播高度，判定出横图后原地出现、不顶动下面内容；
        // 全部判定完零横图走竖版兜底（visibleItems 非空到不了这里），
        // 连竖版图都没有才整块不显示
        if (checking) Box(modifier = Modifier.fillMaxWidth().height(640.dp))
        return
    }
    Box(modifier = Modifier.fillMaxWidth()) {
        androidx.compose.foundation.pager.HorizontalPager(
            state = pagerState,
            // 双缓冲：相邻页提前组合解码，翻页不现解不闪
            beyondViewportPageCount = 1,
            // 按条目 id 做 key，列表变化时页面不串位
            key = { visibleItems[it].id },
            modifier = Modifier
                .fillMaxWidth()
                // 实测高宽x9/16（默认窗 675）超过报告高 640 的溢出显示是原版式，
                // 标题列底边在 664 溢出区：pager 不裁，裁了改海报显示高并切简介行。
                // 紫条/黑条只靠每页裁页界+竖版图层裁 640 防（见下）。
                .layout { measurable, constraints ->
                    val posterH = constraints.maxWidth * 9 / 16
                    val placeable = measurable.measure(constraints.copy(minHeight = posterH, maxHeight = posterH))
                    layout(constraints.maxWidth, 640.dp.roundToPx()) { placeable.place(0, 0) }
                }
        ) { page ->
            val item = visibleItems[page]
            androidx.compose.foundation.layout.BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    // 每页裁到页界（宽x实测高，不改显示高）：竖版模糊背景
                    // graphicsLayer 放大 1.15 不裁会越过页界，beyondViewport
                    // 下一页背景透进当前页右侧（紫条）；标题列在页界内不切
                    .clipToBounds()
                    .clickable {
                        // 横向翻页拖动松手不误触进详情
                        if (!pagerState.isScrollInProgress) onItemClick(item)
                    }
            ) {
                // 信息位置不动：海报变高多少，信息就上移多少，保持在原来640高处
                val infoLift = (maxWidth * 9f / 16f - 640.dp).coerceAtLeast(0.dp)
                if (verticalMode) {
                    // 竖版兜底：竖图模糊铺满背景 + 竖图同高 640 居中硬边
                    VerticalPosterHero(
                        url = item.primaryLargeUrl ?: item.imageUrl,
                        fallbackUrl = item.imageUrl,
                        fadeColor = fadeColor,
                        fadeHeight = if (GomeTheme.gradient) 220.dp else 140.dp,
                        wave = GomeTheme.gradient,
                        // 淡化在报告高 640 处淡满接内容块同色，不贴实测底边
                        bottomAt = 640.dp,
                        keepPrevious = true
                    )
                } else {
                // 背景大图：横板海报(Thumb) → 横板剧照(Backdrop)；
                // 能进横版轮播的条目判定阶段已确认其中一张是横图且已进缓存
                val bannerUrls = listOfNotNull(item.thumbUrl, item.backdropUrl).distinct()
                // 大图底部按 WaveFade 模板渐隐，露出内容块同色背景；标题在遮罩外。
                Box(
                    Modifier.fillMaxSize().waveBottomOverlay(
                        color = fadeColor,
                        fadeHeight = if (GomeTheme.gradient) 220.dp else 140.dp,
                        wave = GomeTheme.gradient
                        // bottomAt 不传：淡化贴实测底边（默认窗 675）是原版式，
                        // 640 处淡满会让海报看着矮一截（1.0.582 教训）
                    )
                ) {
                    EmbyImage(
                        url = bannerUrls.getOrNull(0),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        fallbackUrl = bannerUrls.getOrNull(1),
                        fallbackUrls = bannerUrls.drop(2),
                        landscapeOnly = true,
                        keepPrevious = true
                    )
                }
                }
                // 剧名/评分/年份/类型/简介（左下角一列，左对齐）
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 20.dp, end = 20.dp, bottom = (infoLift - 24.dp).coerceAtLeast(8.dp))
                ) {
                    Text(
                        item.name,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1
                    )
                    val meta = listOfNotNull(
                        item.rating?.let { "★ $it" },
                        item.year.takeIf { it.isNotBlank() },
                        item.genres.firstOrNull()
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            fontSize = 13.sp,
                            // 压在海报上：渐变用白字，原版淡出到页面灰用深字
                            color = if (GomeTheme.gradient) Color.White else GomeTheme.TextPrimary,
                            maxLines = 1,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    if (item.overview.isNotBlank()) {
                        Text(
                            item.overview,
                            fontSize = 13.sp,
                            color = if (GomeTheme.gradient) Color(0xE6FFFFFF) else GomeTheme.TextSecondary,
                            maxLines = 2,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        }
        // 圆点指示器（白色淡出区上用灰色）
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .layout { measurable, constraints -> val placeable = measurable.measure(constraints); layout(placeable.width, placeable.height) { placeable.place(0, 48.dp.roundToPx()) } }.padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            visibleItems.forEachIndexed { index, _ ->
                Box(
                    modifier = Modifier
                        .size(if (index == pagerState.currentPage) 8.dp else 6.dp)
                        .clip(CircleShape)
                        .background(
                            if (GomeTheme.gradient) {
                                if (index == pagerState.currentPage) Color.White
                                else Color(0x66FFFFFF)
                            } else {
                                if (index == pagerState.currentPage) Color(0xFF666666)
                                else Color(0xFFCCCCCC)
                            }
                        )
                )
            }
        }
    }
}

/** 媒体库卡片（对齐用户截图样式：左侧彩色块+库名，右侧海报拼贴） */
@Composable
fun LibraryCard(
    lib: UiLibrary,
    posters: List<UiMediaItem>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 根据库名选择背景色（对齐截图：国产剧青、港台剧浅绿、日韩剧金、欧美剧橄榄绿、短剧亮绿等）
    val bgColor = when {
        lib.name.contains("国产") -> Color(0xFF2E9AA6)
        lib.name.contains("港台") -> Color(0xFF7BC8A4)
        lib.name.contains("日韩") -> Color(0xFFD4A017)
        lib.name.contains("欧美") -> Color(0xFF9AA653)
        lib.name.contains("短剧") -> Color(0xFF2ECC71)
        lib.name.contains("电影") -> Color(0xFF1A6B7A)
        lib.name.contains("综艺") -> Color(0xFFE67E22)
        lib.name.contains("动漫") -> Color(0xFF9B59B6)
        lib.name.contains("纪录") -> Color(0xFF5D6D7E)
        else -> {
            val hues = listOf(0xFF2E9AA6, 0xFF7BC8A4, 0xFFD4A017, 0xFF9AA653, 0xFF2ECC71, 0xFF1A6B7A)
            Color(hues[Math.abs(lib.name.hashCode()) % hues.size])
        }
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(4.dp)
    ) {
        Box(
            Modifier
                .width(190.dp)
                .height(105.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(bgColor)
        ) {
            // 左侧：库名
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 14.dp),
            ) {
                Text(
                    lib.name,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "TV",
                    fontSize = 10.sp,
                    color = Color(0xB3FFFFFF),
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            // 右侧：海报拼贴（3张错落叠放）
            Row(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy((-16).dp)
            ) {
                posters.take(3).forEachIndexed { index, poster ->
                    Box(
                        modifier = Modifier
                            .width(56.dp)
                            .height(80.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x40000000))
                            .graphicsLayer {
                                rotationZ = (index - 1) * 8f
                                translationY = (index - 1) * 4f
                            }
                    ) {
                        if (poster.imageUrl != null) {
                            EmbyImage(
                                url = poster.imageUrl,
                                contentDescription = poster.name,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryCollageCell(item: UiMediaItem?, modifier: Modifier = Modifier) {
    Box(modifier.background(Color(0xFFB0BEC5))) {
        if (item?.imageUrl != null) {
            EmbyImage(url = item.imageUrl, contentDescription = item.name, modifier = Modifier.fillMaxSize())
        }
    }
}

/** 媒体库详情页：点击媒体库卡片或"更多"进入（对齐安卓 LibraryFragment） */
/** 排序选项：显示名 → (SortBy, SortOrder, 箭头)，对齐 Android LibraryFragment */
private val librarySortOptions = listOf(
    "更新日期" to Triple("DateLastContentAdded", "Descending", "↓"),
    // "最新上线"与"创建日期"曾是同一 (DateCreated, Descending) 重复项，去重只留一个
    "最新上线" to Triple("DateCreated", "Descending", "↓"),
    "公众评分" to Triple("CommunityRating", "Descending", "↓"),
    "标题" to Triple("SortName", "Ascending", "↑"),
    "首映日期" to Triple("PremiereDate", "Descending", "↓"),
    "官方分级" to Triple("OfficialRating", "Ascending", "↑"),
    "出品年份" to Triple("ProductionYear", "Descending", "↓"),
    "影评人评分" to Triple("CriticRating", "Descending", "↓"),
    "播放日期" to Triple("DatePlayed", "Descending", "↓"),
)

@Composable
fun LibraryScreen(
    libId: String,
    libName: String,
    onItemClick: (UiMediaItem) -> Unit,
    onBack: () -> Unit,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState? = null,
    /** 标题栏排序图标点击时递增，触发排序弹窗（统一透明标题栏用） */
    sortRequestKey: Int = 0
) {
    var selectedSort by remember { mutableStateOf(4) }  // 默认：首映日期 ↓（对齐 Android；去重后索引 4）
    var showSortDialog by remember { mutableStateOf(false) }
    // 内存缓存命中直接秒开（同库同排序再进不转圈）；磁盘缓存在 effect 里 IO 线程读
    var libItems by remember(libId, selectedSort) {
        val triple = librarySortOptions[selectedSort].second
        mutableStateOf(
            LibraryPageCache.get(LibraryPageCache.serverKey(), libId, triple.first, triple.second)
        )
    }

    LaunchedEffect(libId, selectedSort) {
        val triple = librarySortOptions[selectedSort].second
        val serverKey = LibraryPageCache.serverKey()
        // 1) 先显示缓存：内存没有就读磁盘（全量 JSON 解析放 IO 线程，不卡界面）
        var shown = libItems
        if (shown == null) {
            shown = withContext(Dispatchers.IO) {
                HomeDiskCache.loadLibraryPage(serverKey, libId, triple.first, triple.second)
            }
            if (shown != null) {
                LibraryPageCache.put(serverKey, libId, triple.first, triple.second, shown)
                libItems = shown
            }
        }
        // 2) 后台增量核对：分页拉全量与缓存比对，没变化不刷新界面、不写缓存；
        //    有变化才更新并落缓存。无缓存首进就是正常加载+落缓存
        try {
            // 无缓存首进：第一页拉到就先上屏，后续页追加，不等全量；
            // 有缓存时不发半截列表（会把已显示的完整列表缩短），后台核对完再换
            val result = Repo.libraryItems(
                libId, triple.first, triple.second, libName = libName,
                onPartial = if (shown == null) ({ partial -> libItems = partial }) else null
            )
            val fresh = result.items
            // 切服务器/换排序后旧返回丢弃（effect 已取消的走 CancellationException）
            if (serverKey != LibraryPageCache.serverKey()) return@LaunchedEffect
            // 没拉全（中途失败）：不写半截缓存；有缓存保留缓存，无缓存保留已上屏的部分
            if (!result.complete) {
                if (shown.isNullOrEmpty() && libItems == null) libItems = fresh
                return@LaunchedEffect
            }
            // 拉回空但缓存有内容：大概率网络失败半路断了，保留缓存不清空
            if (fresh.isEmpty() && !shown.isNullOrEmpty()) return@LaunchedEffect
            if (!HomeDataCache.sameItems(shown, fresh)) {
                libItems = fresh
                LibraryPageCache.put(serverKey, libId, triple.first, triple.second, fresh)
                withContext(Dispatchers.IO) {
                    HomeDiskCache.saveLibraryPage(serverKey, libId, triple.first, triple.second, fresh)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // 有缓存就继续显示缓存；没缓存才显示空
            if (libItems == null) libItems = emptyList()
        }
    }
    // 统一透明标题栏的排序图标 → 打开排序弹窗
    LaunchedEffect(sortRequestKey) {
        if (sortRequestKey > 0) showSortDialog = true
    }

    // 顶栏已统一为透明悬浮标题栏（Main.GomeApp 叠加）：库名居中、排序/返回在标题栏
    Column(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
        if (libItems == null) {
            LoadingBox(Modifier.weight(1f))
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(150.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 76.dp, bottom = 110.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize(),
                state = gridState ?: androidx.compose.foundation.lazy.grid.rememberLazyGridState()
            ) {
                items(libItems!!.distinctBy { it.id }, key = { it.id }) { item ->
                    ItemCard(item, onClick = { onItemClick(item) })
                }
            }
        }
    }

    // 排序弹窗：3 列 chip 网格（对齐 Android dialog_sort_chips）
    if (showSortDialog) {
        GlassAlertDialog(
            onDismissRequest = { showSortDialog = false },
            title = { Text("排序", fontSize = 17.sp, fontWeight = FontWeight.Bold) },
            text = {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    itemsIndexed(librarySortOptions) { index, (name, triple) ->
                        val selected = index == selectedSort
                        Box(
                            modifier = Modifier.height(36.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) GomeTheme.Accent else Color(0x80FFFFFF))
                                .border(
                                    1.dp,
                                    if (selected) GomeTheme.Accent else MGlass.Stroke,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    selectedSort = index
                                    showSortDialog = false
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$name ${triple.third}",
                                fontSize = 13.sp,
                                color = if (selected) Color.White else Color(0xFF1A1A1A)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { showSortDialog = false }) {
                    Text("关闭")
                }
            }
        )
    }
}

/**
 * 切换服务器：先快照旧配置，登录成功后再写回新配置并记入列表；
 * 登录失败时恢复旧配置、不导航、不清空旧登录态。
 * 旧代码先写 Prefs 再登录，失败后旧服务器配置已丢且照常跳首页。
 * 返回 null=成功，否则为失败原因。
 */
private suspend fun trySwitchServer(server: ServerEntry): String? {
    val p = Prefs
    val oldProtocol = p.protocol
    val oldHost = p.host
    val oldPort = p.port
    val oldPath = p.path
    val oldUsername = p.username
    val oldServerName = p.serverName
    val oldToken = p.token
    val oldUserId = p.userId
    return try {
        p.protocol = server.protocol
        p.host = server.host
        p.port = server.port
        p.path = server.path
        p.username = server.username
        p.clearLogin()
        YambyClient.login(server.username, server.password)
        try {
            val sn = YambyClient.getServerName()
            p.serverName = if (sn.isNotEmpty()) sn else server.name
        } catch (_: Exception) {
            p.serverName = server.name
        }
        p.rememberCurrentServer(server.password)
        p.touchServerLastUsed(server.key())
        null
    } catch (e: Exception) {
        // 失败回滚旧配置
        p.protocol = oldProtocol
        p.host = oldHost
        p.port = oldPort
        p.path = oldPath
        p.username = oldUsername
        p.serverName = oldServerName
        p.token = oldToken
        p.userId = oldUserId
        e.message ?: "登录失败"
    }
}


/**
 * 弹窗卡内点击：松手触发，与卡内 TextButton/Switch 等标准控件一致，
 * 按下后滑开可取消。onClick 经 rememberUpdatedState 取最新，
 * pointerInput 以 Unit 为 key：重组换 lambda 不重启手势，
 * 按下中途重组不会把这次松手吞掉（旧 pointerInput(onClick) 会）。
 * 只有嵌在可拖动行里的编辑/添加/头像入口保留按下即触发，
 * 抢在父行 tap 与长按拖动判定之前，见各入口处。
 */
@Composable
private fun Modifier.tapClick(onClick: () -> Unit): Modifier {
    val curClick by androidx.compose.runtime.rememberUpdatedState(onClick)
    return this.pointerInput(Unit) {
        // awaitFirstDown/waitForUpOrCancellation/currentEvent 是
        // AwaitPointerEventScope 的成员/扩展，必须套 awaitPointerEventScope，
        // 直接写在 pointerInput（PointerInputScope）里编译不过（540 CI 已证）。
        // 只认主键：detectTapGestures 右键/中键松手也会触发，
        // 右键点服务器卡会误切换、右键点取消会误关卡。
        // PointerEvent 只有 buttons 状态、没有 button 属性（540 复查核实）。
        awaitPointerEventScope {
            while (true) {
                awaitFirstDown(requireUnconsumed = false)
                val buttons = currentEvent.buttons
                val primary = buttons.isPrimaryPressed &&
                    !buttons.isSecondaryPressed && !buttons.isTertiaryPressed
                val up = waitForUpOrCancellation()
                if (primary && up != null) {
                    // 消费松手：嵌套行/父行 tap 不连带触发（子控件已消费时 up 为 null）
                    up.consume()
                    curClick()
                }
            }
        }
    }
}

/** 按下即触发版（编辑/添加/头像入口）：同样只认主键，回调取最新不 stale */
@Composable
private fun Modifier.pressClick(onClick: () -> Unit): Modifier {
    val curClick by androidx.compose.runtime.rememberUpdatedState(onClick)
    return this.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val down = awaitFirstDown(requireUnconsumed = false)
                val buttons = currentEvent.buttons
                if (buttons.isPrimaryPressed &&
                    !buttons.isSecondaryPressed && !buttons.isTertiaryPressed
                ) {
                    // 消费按下+松手：父行 tap 的 waitForUpOrCancellation 拿到 null，
                    // 点编辑›/头像不连带切换服务器（旧 detectTapGestures 同样消费）
                    down.consume()
                    curClick()
                    waitForUpOrCancellation()?.consume()
                } else {
                    waitForUpOrCancellation()
                }
            }
        }
    }
}

/** 服务器长按上下拖动排序状态：拖动中实时换位，松手由调用方保存顺序 */
private class ServerReorderState {
    var draggingKey by mutableStateOf<String?>(null)
    var offsetY by mutableStateOf(0f)
    var itemHeightPx by mutableStateOf(0)
    var draggingIndex by mutableStateOf(-1)
    var lastDragEndMs by mutableStateOf(0L)
}

@Composable
private fun Modifier.serverReorderDrag(
    state: ServerReorderState,
    key: String,
    index: Int,
    itemCount: Int,
    columns: Int = 1,
    spacingPx: Float = 0f,
    enabled: Boolean = true,
    onMove: (from: Int, to: Int) -> Unit,
    onDragEnd: () -> Unit
): Modifier {
    val curIndex by androidx.compose.runtime.rememberUpdatedState(index)
    val curCount by androidx.compose.runtime.rememberUpdatedState(itemCount)
    val curMove by androidx.compose.runtime.rememberUpdatedState(onMove)
    val curEnd by androidx.compose.runtime.rememberUpdatedState(onDragEnd)
    val density = LocalDensity.current.density
    val dragging = state.draggingKey == key
    return this
        .onSizeChanged { if (state.draggingKey == null || dragging) state.itemHeightPx = it.height }
        .zIndex(if (dragging) 1f else 0f)
        .graphicsLayer {
            translationY = if (dragging) state.offsetY else 0f
            if (dragging) { scaleX = 1.02f; scaleY = 1.02f; shadowElevation = 8f }
        }
        .then(
            if (!enabled) Modifier else Modifier.pointerInput(key) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { state.draggingKey = key; state.offsetY = 0f; state.draggingIndex = curIndex; state.itemHeightPx = size.height },
                    onDragEnd = { state.draggingKey = null; state.offsetY = 0f; state.lastDragEndMs = System.currentTimeMillis(); curEnd() },
                    onDragCancel = { state.draggingKey = null; state.offsetY = 0f; state.lastDragEndMs = System.currentTimeMillis(); curEnd() },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        state.offsetY += dragAmount.y
                        val step = state.itemHeightPx + spacingPx * density
                        if (step > 0f) {
                            while (state.offsetY > step / 2 && state.draggingIndex + columns < curCount) {
                                curMove(state.draggingIndex, state.draggingIndex + columns)
                                state.draggingIndex += columns
                                state.offsetY -= step
                            }
                            while (state.offsetY < -step / 2 && state.draggingIndex - columns >= 0) {
                                curMove(state.draggingIndex, state.draggingIndex - columns)
                                state.draggingIndex -= columns
                                state.offsetY += step
                            }
                        }
                    }
                )
            }
        )
}

/**
 * 资源库页：服务器卡片网格 + 短剧入口 + 添加。
 * 对齐 Android activity_resource.xml：28sp标题+锁/更多按钮+搜索框+双列卡片+右下角FAB。
 * 注：已搬到设置页"服务器"tab，此函数保留供设置页嵌入使用。
 */
@Composable
private fun ServerCardsGrid(
    modifier: Modifier = Modifier,
    onServerSelected: () -> Unit,
    showTitle: Boolean = true,
    topPadding: Dp = 76.dp,
    compact: Boolean = false
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var switching by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var servers by remember { mutableStateOf(Prefs.getServers()) }
    var switchError by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    // 应用锁弹窗状态
    var showSetPin by remember { mutableStateOf(false) }
    var showVerifyPin by remember { mutableStateOf(false) }
    var showLockManage by remember { mutableStateOf(false) }
    // 更多菜单（删除服务器）弹窗状态
    var showDeleteServer by remember { mutableStateOf(false) }
    var serverToDelete by remember { mutableStateOf<ServerEntry?>(null) }
    // 编辑服务器状态
    var serverToEdit by remember { mutableStateOf<ServerEntry?>(null) }
    val reorderState = remember { ServerReorderState() }

    fun refresh() { servers = Prefs.getServers() }

    val filtered = if (searchQuery.isBlank()) servers
        else servers.filter {
            it.name.contains(searchQuery, ignoreCase = true) ||
            it.host.contains(searchQuery, ignoreCase = true)
        }

    Box(modifier) {
        Column(Modifier.fillMaxSize()) {
            // 顶栏：标题（右上角锁/更多图标已删，用户要求；顶部留出统一透明标题栏高度）
            // 嵌入设置页时不显示标题（左侧tab已有"服务器"）
            if (showTitle) {
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .padding(start = 20.dp, top = topPadding, end = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "资源库",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = GomeTheme.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                Spacer(Modifier.height(topPadding))
            }
            // 搜索框：48dp 高，bg_search_box 圆角 28dp（对齐安卓）
            Row(
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
                    .height(48.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(if (compact) (if (GomeTheme.glassDark) Color(0x26FFFFFF) else Color(0x14000000)) else Color(0xFFF2F4F8))
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 放大镜 20dp，ic_search（对齐安卓）
                SearchIcon(tint = Color(0xFF5F6368), iconSize = 20.dp)
                androidx.compose.material3.OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("搜索", fontSize = 15.sp, color = Color(0xFFA0A0A0)) },
                    textStyle = androidx.compose.ui.text.TextStyle(
                        fontSize = 15.sp,
                        color = GomeTheme.TextPrimary
                    ),
                    singleLine = true,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent
                    )
                )
                if (searchQuery.isNotEmpty()) {
                    // 清除：32dp，ic_close（对齐安卓 btnClearSearch）
                    Box(
                        modifier = Modifier.size(32.dp)
                            .clickable { searchQuery = "" },
                        contentAlignment = Alignment.Center
                    ) {
                        CloseIcon(tint = GomeTheme.TextSecondary, iconSize = 20.dp)
                    }
                }
            }
            // 切换服务器失败提示（失败不跳首页，旧配置已回滚）
            if (switchError != null) {
                Text(
                    switchError!!,
                    fontSize = 13.sp,
                    color = Color(0xFFE53935),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            // 卡片网格
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "点击右下角 ＋ 添加服务器",
                        fontSize = 14.sp,
                        color = Color(0xFFA0A0A0)
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(if (compact) 1 else 4),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(
                        start = 8.dp, end = 8.dp, bottom = if (compact) 88.dp else 96.dp
                    )
                ) {
                    // 服务器卡片
                    itemsIndexed(filtered, key = { _, server -> server.key() }) { index, server ->
                        val stat = Prefs.getServerStats()[server.key()] ?: Prefs.ServerStat()
                        val isCurrent = Prefs.serverName == server.name
                        ServerCard(
                            modifier = Modifier.serverReorderDrag(
                                state = reorderState,
                                key = server.key(),
                                index = index,
                                itemCount = filtered.size,
                                columns = if (compact) 1 else 4,
                                enabled = searchQuery.isBlank(),
                                onMove = { from, to ->
                                    servers = servers.toMutableList().apply { add(to, removeAt(from)) }
                                },
                                onDragEnd = { Prefs.reorderServers(servers); refresh() }
                            ),
                            server = server,
                            movies = stat.movies,
                            series = stat.series,
                            lastUsed = stat.lastUsed,
                            isCurrent = isCurrent,
                            onClick = {
                                if (System.currentTimeMillis() - reorderState.lastDragEndMs < 350) return@ServerCard
                                if (switching) return@ServerCard
                                // 同一服务器：直接返回首页
                                val isSame = server.host == Prefs.host &&
                                    server.port == Prefs.port &&
                                    server.path == Prefs.path &&
                                    server.username == Prefs.username
                                if (isSame && Prefs.isLoggedIn()) {
                                    onServerSelected()
                                    return@ServerCard
                                }
                                switching = true
                                scope.launch {
                                    val errMsg = trySwitchServer(server)
                                    switching = false
                                    if (errMsg == null) {
                                        onServerSelected()
                                    } else {
                                        switchError = "切换失败：$errMsg"
                                    }
                                }
                            },
                            onAvatarClick = {
                                serverToEdit = server
                            }
                        )
                    }
                }
            }
        }
        // 右下角悬浮添加按钮：60dp 圆，bottom|end，20dp/112dp 边距
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = if (compact) 16.dp else 112.dp)
                .size(60.dp)
                .clip(androidx.compose.foundation.shape.CircleShape)
                // 渐变深色态 Accent 为白色，白底白字看不见（同 408 重试按钮），改原版蓝底
                .background(GomeTheme.Accent)
                // 按下即触发，同设置页添加按钮，首点不被吞
                .pressClick { showAddDialog = true },
            contentAlignment = Alignment.Center
        ) {
            Text("+", fontSize = 32.sp, color = Color.White)
        }
    }

    if (showAddDialog) {
        AddServerDialog(
            onDismiss = { showAddDialog = false },
            onAdded = { refresh(); showAddDialog = false }
        )
    }

    // 编辑服务器对话框（预填数据）
    val editTarget = serverToEdit
    if (editTarget != null) {
        AddServerDialog(
            existing = editTarget,
            onDismiss = { serverToEdit = null },
            onAdded = { refresh(); serverToEdit = null }
        )
    }

    // 设置 PIN 弹窗
    if (showSetPin) {
        SetPinDialog(
            onDismiss = { showSetPin = false },
            onSet = { pin ->
                Prefs.appLockPin = pin
                showSetPin = false
            }
        )
    }

    // 验证 PIN 弹窗
    if (showVerifyPin) {
        VerifyPinDialog(
            title = "输入 PIN 以管理应用锁",
            onDismiss = { showVerifyPin = false },
            onVerified = {
                showVerifyPin = false
                showLockManage = true
            }
        )
    }

    // 应用锁管理弹窗（验证通过后）
    if (showLockManage) {
        GlassAlertDialog(
            onDismissRequest = { showLockManage = false },
            title = { Text("应用锁已开启") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    Prefs.appLockPin = ""
                    showLockManage = false
                }) { Text("关闭应用锁") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showLockManage = false }) { Text("取消") }
            }
        )
    }

    // 删除服务器弹窗
    if (showDeleteServer) {
        DeleteServerDialog(
            servers = servers,
            onDismiss = { showDeleteServer = false },
            onDelete = { entry ->
                serverToDelete = entry
                showDeleteServer = false
            }
        )
    }

    // 二次确认删除
    val delTarget = serverToDelete
    if (delTarget != null) {
        GlassAlertDialog(
            onDismissRequest = { serverToDelete = null },
            title = { Text("删除服务器") },
            text = { Text("删除「${delTarget.name.ifEmpty { delTarget.host }}」？") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    Prefs.removeServer(delTarget.key())
                    refresh()
                    serverToDelete = null
                }) { Text("删除", color = Color(0xFFFF3B30)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { serverToDelete = null }) { Text("取消") }
            }
        )
    }
}

/**
 * 服务器卡片背景色：对齐安卓 CardTintHelper。
 * 按名称哈希取一个鲜艳色，再与白色混合成柔和浅色（82.5%白）。
 */
private fun serverTint(name: String): Color {
    val hash = name.hashCode()
    // 用哈希取色相（0-360），饱和度 0.7，明度 0.55，保证鲜艳
    val hue = ((hash % 360) + 360) % 360 / 360f
    val c = java.awt.Color.getHSBColor(hue, 0.7f, 0.65f)
    val r = c.red; val g = c.green; val b = c.blue
    // 与白色混合（82.5%白），对齐安卓的柔和浅色
    val m = 0.825f
    return Color(
        red = (r * (1 - m) + 255 * m).toInt().coerceIn(0, 255),
        green = (g * (1 - m) + 255 * m).toInt().coerceIn(0, 255),
        blue = (b * (1 - m) + 255 * m).toInt().coerceIn(0, 255)
    )
}

/** 媒体库排序弹窗：上下移动调整首页媒体库顺序（Dialog 版保留，overlay 卡片用 LibSortContent） */
@Composable
fun LibSortDialog(
    onDismiss: () -> Unit
) {
    MaoDiDialog(onDismiss = onDismiss) {
        LibSortContent(onDismiss = onDismiss)
    }
}

/** 媒体库排序卡片内容（磨砂玻璃 overlay / Dialog 共用） */
@Composable
fun LibSortContent(
    onDismiss: () -> Unit
) {
    var libs by remember { mutableStateOf(HomeDataCache.libs ?: emptyList()) }

    // 初始化时按当前排序显示
    LaunchedEffect(Unit) {
        val order = Prefs.libOrder.split(",").filter { it.isNotBlank() }
        if (order.isNotEmpty()) {
            val libMap = libs.associateBy { it.id }
            val sorted = order.mapNotNull { libMap[it] }
            val remaining = libs.filter { it.id !in order.toSet() }
            libs = sorted + remaining
        }
    }

    fun saveOrder() {
        Prefs.libOrder = libs.joinToString(",") { it.id }
        // 递增版本号，触发 HomeScreen 重组应用新排序
        libOrderVersion++
    }

    Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).padding(20.dp)) {
            Text(
                "媒体库排序",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = GomeTheme.DialogText,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
            )
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(libs, key = { _, lib -> lib.id }) { index, lib ->
                    Row(
                        Modifier.fillMaxWidth().height(48.dp)
                            .background(if (GomeTheme.glassDark) Color(0x26FFFFFF) else Color(0x14000000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            lib.name,
                            fontSize = 16.sp,
                            color = GomeTheme.DialogText,
                            modifier = Modifier.weight(1f),
                            maxLines = 1
                        )
                        // 上移
                        if (index > 0) {
                            Text(
                                "↑",
                                fontSize = 20.sp,
                                color = GomeTheme.Accent,
                                modifier = Modifier.tapClick {
                                    libs = libs.toMutableList().also {
                                        val tmp = it[index]
                                        it[index] = it[index - 1]
                                        it[index - 1] = tmp
                                    }
                                }.padding(8.dp)
                            )
                        }
                        // 下移
                        if (index < libs.size - 1) {
                            Text(
                                "↓",
                                fontSize = 20.sp,
                                color = GomeTheme.Accent,
                                modifier = Modifier.tapClick {
                                    libs = libs.toMutableList().also {
                                        val tmp = it[index]
                                        it[index] = it[index + 1]
                                        it[index + 1] = tmp
                                    }
                                }.padding(8.dp)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text(
                    "取消",
                    fontSize = 16.sp,
                    color = GomeTheme.DialogSubText,
                    modifier = Modifier.tapClick { onDismiss() }.padding(8.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "保存",
                    fontSize = 16.sp,
                    color = GomeTheme.Accent,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.tapClick {
                        saveOrder()
                        onDismiss()
                    }.padding(8.dp)
                )
            }
        }
}

/** 首页服务器图标弹窗：媒体库排序 + 切换服务器卡片 */
@Composable
fun ServerPopupDialog(
    onDismiss: () -> Unit,
    onServerSelected: () -> Unit,
    onSortClick: () -> Unit
) {
    MaoDiDialog(onDismiss = onDismiss) {
        ServerPopupContent(onDismiss, onServerSelected, onSortClick)
    }
}

/** 服务器卡片内容（磨砂玻璃 overlay / Dialog 共用）：媒体库排序 + 切换服务器 */
@Composable
fun ServerPopupContent(
    onDismiss: () -> Unit,
    onServerSelected: () -> Unit,
    onSortClick: () -> Unit
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var switching by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var servers by remember { mutableStateOf(Prefs.getServers()) }
    val reorderState = remember { ServerReorderState() }
    // 切换服务器失败提示
    var switchError by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth().heightIn(max = 856.dp).padding(12.dp)) {
            Text(
                "服务器",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = GomeTheme.DialogText,
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
            )
            // 媒体库排序行（玻璃小行 + 圆形箭头，效果图同款）
            Row(
                Modifier.fillMaxWidth().height(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (GomeTheme.glassDark) Color(0x26FFFFFF) else Color(0x14000000))
                    .tapClick { onSortClick() }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("媒体库排序", fontSize = 13.sp, color = GomeTheme.DialogText, modifier = Modifier.weight(1f))
                Box(
                    Modifier.size(26.dp).clip(CircleShape)
                        .background(if (GomeTheme.glassDark) Color(0x33FFFFFF) else Color(0x1A000000)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("›", fontSize = 16.sp, color = GomeTheme.DialogSubText)
                }
            }
            Spacer(Modifier.height(6.dp))
            // 切换服务器失败提示（失败不跳首页，旧配置已回滚）
            if (switchError != null) {
                Text(
                    switchError!!,
                    fontSize = 13.sp,
                    color = Color(0xFFE53935),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                )
            }
            // 服务器卡片列表
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                itemsIndexed(servers, key = { _, server -> server.key() }) { index, server ->
                    val isCurrent = Prefs.serverName == server.name
                    val stat = Prefs.getServerStats()[server.key()] ?: Prefs.ServerStat()
                    ServerCard(
                        modifier = Modifier.serverReorderDrag(
                            state = reorderState,
                            key = server.key(),
                            index = index,
                            itemCount = servers.size,
                            spacingPx = 4f,
                            onMove = { from, to ->
                                servers = servers.toMutableList().apply { add(to, removeAt(from)) }
                            },
                            onDragEnd = { Prefs.reorderServers(servers); servers = Prefs.getServers() }
                        ),
                        server = server,
                        movies = stat.movies,
                        series = stat.series,
                        lastUsed = stat.lastUsed,
                        isCurrent = isCurrent,
                        onClick = {
                            if (System.currentTimeMillis() - reorderState.lastDragEndMs < 350) return@ServerCard
                            if (switching) return@ServerCard
                            val isSame = server.host == Prefs.host &&
                                server.port == Prefs.port &&
                                server.path == Prefs.path &&
                                server.username == Prefs.username
                            if (isSame && Prefs.isLoggedIn()) {
                                onServerSelected()
                                onDismiss()
                                return@ServerCard
                            }
                            switching = true
                            scope.launch {
                                val errMsg = trySwitchServer(server)
                                switching = false
                                if (errMsg == null) {
                                    onServerSelected()
                                    onDismiss()
                                } else {
                                    switchError = "切换失败：$errMsg"
                                }
                            }
                        },
                        compact = true
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            // 底部全宽取消（效果图同款）
            Box(
                Modifier.width(88.dp).height(26.dp).align(Alignment.CenterHorizontally)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (GomeTheme.glassDark) Color(0x26FFFFFF) else Color(0x14000000))
                    .tapClick { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Text("取消", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
            }
        }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ServerCard(
    modifier: Modifier = Modifier,
    server: ServerEntry,
    movies: Int,
    series: Int,
    lastUsed: Long,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onAvatarClick: (() -> Unit)? = null,
    compact: Boolean = false
) {
    // 卡片背景：对齐安卓 CardTintHelper——图标色（柔和浅色）为中心向四周的径向渐变→白色
    // PC 图标为字母，按服务器名哈希取色，再与白色混合（82.5%白）
    val tint = remember(server.name) {
        serverTint(server.name.ifEmpty { server.host })
    }
    // 对齐 Android item_server_card.xml：24dp圆角，1dp阴影，7dp边距，10dp内边距
    // 宽高比 1.84:1（对齐安卓 ASPECT_W_H）
    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(if (compact) Modifier else Modifier.aspectRatio(1.84f))
            .padding(4.dp)
            .shadow(1.dp, RoundedCornerShape(24.dp))
            .clip(RoundedCornerShape(24.dp))
            .background(
                if (compact) {
                    if (isCurrent) Brush.verticalGradient(listOf(Color(0xFFEAF3FF), Color(0xFFDCEBFF)))
                    else Brush.verticalGradient(listOf(Color.White, Color.White))
                } else Brush.radialGradient(
                    colors = listOf(tint, Color.White),
                    center = androidx.compose.ui.geometry.Offset(0.85f, 0.15f),
                    radius = 1200f
                )
            )
            .then(
                when {
                    isCurrent && (compact || LocalGlassCard.current) -> Modifier.border(1.5.dp, Color(0xFF2F6FED), RoundedCornerShape(24.dp))
                    else -> Modifier
                }
            )
            .tapClick(onClick)
            .padding(horizontal = if (compact) 10.dp else 8.dp, vertical = if (compact) 8.dp else 8.dp)
    ) {
        // 第一行：服务器名 + 状态点 + 圆形图标
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                server.name.ifEmpty { server.host },
                fontSize = if (compact) 13.sp else 15.sp,
                fontWeight = FontWeight.Bold,
                // 服务器卡 tint 恒为浅色，卡内字固定深色，不跟渐变页字色走
                color = Color(0xFF1A1A1A),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            // 状态点 8dp（简化：当前为绿，否则灰）
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .size(8.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(
                        if (isCurrent) Color(0xFF34C759) else Color(0xFFCCCCCC)
                    )
            )
            // 服务器图标：按下即进编辑，不等松手、不被卡片长按拖动判定吞首点
            Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .then(if (compact) Modifier.width(44.dp).height(28.dp) else Modifier.size(24.dp))
                    .clip(if (compact) RoundedCornerShape(8.dp) else androidx.compose.foundation.shape.CircleShape)
                    .background(Color.White)
                    // 无编辑入口时（服务器弹窗）图标不装手势，点击落到卡片切换，
                    // 不留点图标没反应的死区
                    .then(
                        if (onAvatarClick == null) Modifier else Modifier.pressClick { onAvatarClick() }
                    ),
                contentAlignment = Alignment.Center
            ) {
                ServerIcon(
                    serverName = server.name.ifEmpty { server.host },
                    serverKey = server.key(),
                    modifier = if (compact) Modifier.width(40.dp).height(24.dp) else Modifier.size(24.dp),
                    fallback = {
                        Text(
                            server.name.take(1).uppercase().ifEmpty { "服" },
                            fontSize = if (compact) 12.sp else 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = GomeTheme.Accent
                        )
                    }
                )
            }
        }
        Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
        // 第二行：电影数 + 剧集数（对齐安卓：14dp ic_film/ic_tv + 12sp #8A7B6C）
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            FilmIcon(iconSize = if (compact) 15.dp else 14.dp)
            Text(
                if (movies >= 0) movies.toString() else "–",
                fontSize = if (compact) 11.sp else 12.sp,
                color = Color(0xFF8A7B6C),
                modifier = Modifier.padding(start = 4.dp)
            )
            TvIcon(iconSize = if (compact) 15.dp else 14.dp, modifier = Modifier.padding(start = 12.dp))
            Text(
                if (series >= 0) series.toString() else "–",
                fontSize = if (compact) 11.sp else 12.sp,
                color = Color(0xFF8A7B6C),
                modifier = Modifier.padding(start = 4.dp)
            )
        }
        // 第三行：地址 + 上次使用
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
        ) {
            Text(
                server.host,
                fontSize = if (compact) 10.sp else 11.sp,
                color = Color(0xFFA0A0A0),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (lastUsed > 0) {
                Text(
                    (if (isCurrent) "当前 · " else "") + timeAgo(lastUsed),
                    fontSize = if (compact) 10.sp else 11.sp,
                    color = Color(0xFFA0A0A0),
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
    }
}

/** 相对时间（如"3小时前"） */
private fun timeAgo(ts: Long): String {
    val diff = System.currentTimeMillis() - ts
    val min = diff / 60000
    return when {
        min < 1 -> "刚刚"
        min < 60 -> "${min}分钟前"
        min < 1440 -> "${min / 60}小时前"
        else -> "${min / 1440}天前"
    }
}

@Composable
private fun AddServerDialog(
    onDismiss: () -> Unit,
    onAdded: () -> Unit,
    existing: ServerEntry? = null
) {
    val isEdit = existing != null
    var serverName by remember { mutableStateOf(existing?.name ?: "") }
    var host by remember { mutableStateOf(existing?.host ?: "") }
    var port by remember { mutableStateOf(existing?.port ?: "443") }
    var path by remember { mutableStateOf(existing?.path ?: "") }
    var username by remember { mutableStateOf(existing?.username ?: "") }
    var password by remember { mutableStateOf(existing?.password ?: "") }
    var useHttps by remember { mutableStateOf((existing?.protocol ?: "https") == "https") }
    var protocolExpanded by remember { mutableStateOf(false) }
    // 编辑模式记录旧 key，用于 key 变化时删除旧条目
    val oldKey = existing?.key()

    // 备用线路暂存：子卡片点保存只暂存，主框点保存才真正写入（对齐安卓）
    var backupDraft by remember {
        mutableStateOf(
            if (existing != null) ServerEntry(
                name = existing.name, protocol = existing.protocol, host = existing.host,
                port = existing.port, path = existing.path, username = existing.username,
                password = existing.password,
                backupProtocol = existing.backupProtocol, backupHost = existing.backupHost,
                backupPort = existing.backupPort, backupPath = existing.backupPath,
                backupName = existing.backupName
            ) else null
        )
    }
    var showBackupCard by remember { mutableStateOf(false) }
    var showPasswordCard by remember { mutableStateOf(false) }
    // 表单校验错误（旧代码校验失败时静默无反馈，用户以为按钮坏了）
    var formError by remember { mutableStateOf<String?>(null) }
    // 删除二次确认
    var showDeleteConfirm by remember { mutableStateOf(false) }

    // 协议切换时自动跟随默认端口（对齐安卓），但只在当前端口是默认值/空白时跟随；
    // 用户手改过的端口（如 8096）不能被协议切换悄悄覆盖
    fun onProtocolChange(https: Boolean) {
        useHttps = https
        if (port.isBlank() || port == "80" || port == "443") {
            port = if (https) "443" else "80"
        }
    }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) "编辑服务器" else "添加服务器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // 更换图标（仅编辑模式，对齐安卓）
                if (isEdit && existing != null) {
                    val serverKey = existing.key()
                    var showIconPicker by remember { mutableStateOf(false) }
                    var iconVersion by remember { mutableStateOf(0) }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 4.dp)
                    ) {
                        // 当前图标预览
                        key(iconVersion) {
                            ServerIcon(
                                serverName = existing.name.ifEmpty { existing.host },
                                serverKey = serverKey,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .clickable { showIconPicker = true },
                                fallback = {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(androidx.compose.foundation.shape.CircleShape)
                                            .background(Color(0xFFF2F2F2)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            existing.name.take(1).uppercase().ifEmpty { "服" },
                                            fontSize = 18.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = GomeTheme.Accent
                                        )
                                    }
                                }
                            )
                        }
                        Text(
                            "更换图标",
                            fontSize = 14.sp,
                            color = GomeTheme.Accent,
                            modifier = Modifier
                                .clickable { showIconPicker = true }
                                .padding(12.dp, 8.dp, 12.dp, 8.dp)
                        )
                        Text(
                            "备用线路",
                            fontSize = 14.sp,
                            color = GomeTheme.Accent,
                            modifier = Modifier
                                .clickable { showBackupCard = true }
                                .padding(12.dp, 8.dp, 12.dp, 8.dp)
                        )
                        Text(
                            "更换密码",
                            fontSize = 14.sp,
                            color = GomeTheme.Accent,
                            modifier = Modifier
                                .clickable { showPasswordCard = true }
                                .padding(12.dp, 8.dp, 12.dp, 8.dp)
                        )
                    }
                    if (showIconPicker) {
                        IconPickerDialog(
                            serverKey = serverKey,
                            onDismiss = { showIconPicker = false },
                            onPicked = {
                                iconVersion++
                                showIconPicker = false
                            }
                        )
                    }
                    // 备用线路子卡片（对齐安卓 showBackupCard）
                    if (showBackupCard) {
                        BackupLineDialog(
                            initial = backupDraft,
                            onDismiss = { showBackupCard = false },
                            onSaved = { draft ->
                                backupDraft = draft
                                showBackupCard = false
                            }
                        )
                    }
                    // 更换密码子卡片（对齐安卓 showPasswordCard）：填入主框密码栏
                    if (showPasswordCard) {
                        ChangePasswordDialog(
                            onDismiss = { showPasswordCard = false },
                            onConfirmed = { newPass ->
                                password = newPass
                                showPasswordCard = false
                            }
                        )
                    }
                }
                // 服务器名称（可手动改名，对齐安卓 custom_name）
                ServerField("服务器名称", serverName) { serverName = it }
                // 服务器地址（对齐安卓）
                ServerField("服务器地址", host) { host = it }
                // 协议 + 端口同行（对齐安卓）
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 协议下拉
                    Box(modifier = Modifier.weight(1f)) {
                        androidx.compose.material3.OutlinedTextField(
                            value = if (useHttps) "HTTPS" else "HTTP",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("协议") },
                            singleLine = true,
                            trailingIcon = {
                                Text(
                                    "▼",
                                    modifier = Modifier.clickable { protocolExpanded = !protocolExpanded }.padding(8.dp)
                                )
                            },
                            colors = themedFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        // 透明覆盖层接管整框点击：只读输入框自身会吞点击，
                        // 挂在输入框 modifier 上的 clickable 点主体不开下拉
                        Box(Modifier.matchParentSize().clickable { protocolExpanded = !protocolExpanded })
                        androidx.compose.material3.DropdownMenu(
                            expanded = protocolExpanded,
                            onDismissRequest = { protocolExpanded = false }
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("HTTPS") },
                                onClick = { onProtocolChange(true); protocolExpanded = false }
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("HTTP") },
                                onClick = { onProtocolChange(false); protocolExpanded = false }
                            )
                        }
                    }
                    // 端口
                    Box(modifier = Modifier.weight(1f)) {
                        ServerField("端口", port) { port = it }
                    }
                }
                // 路径（对齐安卓）
                ServerField("路径(可选,无则留空)", path) { path = it }
                ServerField("用户名", username) { username = it }
                ServerField("密码", password, isPassword = true) { password = it }
                // 校验错误提示
                if (formError != null) {
                    Text(
                        formError!!,
                        fontSize = 13.sp,
                        color = Color(0xFFE53935),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.Button(
                onClick = {
                    // 校验：逐项给反馈，不再静默失败
                    val portNum = port.trim().toIntOrNull()
                    formError = when {
                        host.isBlank() -> "请填写服务器地址"
                        host.any { it.isWhitespace() } -> "服务器地址不能含空格"
                        username.isBlank() -> "请填写用户名"
                        portNum == null || portNum !in 1..65535 -> "端口必须是 1~65535 的数字"
                        else -> null
                    }
                    if (formError == null) {
                        val bd = backupDraft
                        val newEntry = ServerEntry(
                            name = serverName.ifBlank { existing?.name?.ifEmpty { host } ?: host },
                            protocol = if (useHttps) "https" else "http",
                            host = host, port = port, path = path,
                            username = username, password = password,
                            backupProtocol = bd?.backupProtocol ?: "",
                            backupHost = bd?.backupHost ?: "",
                            backupPort = bd?.backupPort ?: "",
                            backupPath = bd?.backupPath ?: "",
                            backupName = bd?.backupName ?: ""
                        )
                        val newKey = newEntry.key()
                        // 编辑模式且 key 变化：迁移统计和自定义名，再删旧条目（对齐安卓）
                        if (isEdit && oldKey != null && oldKey != newKey) {
                            Prefs.transferServerStat(oldKey, newKey)
                            Prefs.transferCustomServerName(oldKey, newKey)
                            Prefs.removeServer(oldKey)
                        }
                        Prefs.upsertServer(newEntry)
                        // 手改的名称：记为自定义名，服务器上报名不再覆盖它；留空则清除自定义
                        Prefs.setCustomServerName(newKey, serverName.trim())
                        onAdded()
                    }
                },
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF2F7CF6)
                ),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp)
            ) { Text(if (isEdit) "保存" else "连接", color = Color.White) }
        },
        dismissButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 删除按钮（仅编辑模式）：红色文字，点后二次确认（旧代码一点即删，无确认）
                if (isEdit) {
                    androidx.compose.material3.TextButton(
                        onClick = { showDeleteConfirm = true }
                    ) {
                        Text("删除", color = Color(0xFFFF3B30))
                    }
                } else {
                    androidx.compose.foundation.layout.Spacer(Modifier.width(1.dp))
                }
                Row {
                    androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
                    androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                    // 保存/连接按钮由 confirmButton 提供，这里占位
                }
            }
        }
    )

    // 删除二次确认
    if (showDeleteConfirm && existing != null) {
        GlassAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除服务器") },
            text = { Text("删除「${existing.name.ifEmpty { existing.host }}」？该操作不可撤销。") },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        Prefs.removeServer(existing.key())
                        showDeleteConfirm = false
                        onAdded()
                    }
                ) { Text("删除", color = Color(0xFFFF3B30)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }
}

/** 备用线路子卡片（对齐安卓 showBackupCard）。点保存只暂存，主框点保存才真正写入。 */
@Composable
private fun BackupLineDialog(
    initial: ServerEntry?,
    onDismiss: () -> Unit,
    onSaved: (ServerEntry) -> Unit
) {
    var bName by remember { mutableStateOf(initial?.backupName ?: "") }
    var bHost by remember { mutableStateOf(initial?.backupHost ?: "") }
    var bProtocol by remember {
        mutableStateOf(
            (initial?.backupProtocol ?: "").let { if (it == "http") "http" else "https" }
        )
    }
    var bPort by remember {
        mutableStateOf(
            (initial?.backupPort ?: "").ifEmpty { if (bProtocol == "https") "443" else "80" }
        )
    }
    var bPath by remember { mutableStateOf(initial?.backupPath ?: "") }
    var protoExpanded by remember { mutableStateOf(false) }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("备用线路") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ServerField("线路名称", bName) { bName = it }
                ServerField("备用服务器地址", bHost) { bHost = it }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        androidx.compose.material3.OutlinedTextField(
                            value = if (bProtocol == "https") "HTTPS" else "HTTP",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("协议") },
                            singleLine = true,
                            trailingIcon = {
                                Text(
                                    "▼",
                                    modifier = Modifier.clickable { protoExpanded = !protoExpanded }.padding(8.dp)
                                )
                            },
                            colors = themedFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Box(Modifier.matchParentSize().clickable { protoExpanded = !protoExpanded })
                        androidx.compose.material3.DropdownMenu(
                            expanded = protoExpanded,
                            onDismissRequest = { protoExpanded = false }
                        ) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("HTTPS") },
                                onClick = {
                                    bProtocol = "https"
                                    if (bPort.isEmpty() || bPort == "80") bPort = "443"
                                    protoExpanded = false
                                }
                            )
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text("HTTP") },
                                onClick = {
                                    bProtocol = "http"
                                    if (bPort.isEmpty() || bPort == "443") bPort = "80"
                                    protoExpanded = false
                                }
                            )
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        ServerField("端口", bPort) { bPort = it }
                    }
                }
                ServerField("备用路径(可选,无则留空)", bPath) { bPath = it }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                val bh = bHost.trim()
                val bp = bPort.trim().ifEmpty { if (bProtocol == "https") "443" else "80" }
                val base = initial ?: ServerEntry(
                    name = "", protocol = "https", host = "", port = "",
                    path = "", username = "", password = ""
                )
                onSaved(
                    base.copy(
                        backupProtocol = bProtocol,
                        backupHost = bh,
                        backupPort = if (bh.isEmpty()) "" else bp,
                        backupPath = bPath.trim(),
                        backupName = bName.trim()
                    )
                )
            }) { Text("保存") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 更换密码子卡片（对齐安卓 showPasswordCard）。确认后把新密码填入主框密码栏。 */
@Composable
private fun ChangePasswordDialog(
    onDismiss: () -> Unit,
    onConfirmed: (String) -> Unit
) {
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("更换密码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ServerField("新密码", p1, isPassword = true) { p1 = it }
                ServerField("确认新密码", p2, isPassword = true) { p2 = it }
                if (error != null) {
                    Text(error!!, color = Color(0xFFFF3B30), fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                if (p1.isEmpty()) {
                    error = "请输入新密码"
                    return@TextButton
                }
                if (p1 != p2) {
                    error = "两次输入不一致"
                    return@TextButton
                }
                onConfirmed(p1)
            }) { Text("确定") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 设置应用锁 PIN 弹窗（对齐安卓 showSetPinDialog） */
@Composable
private fun SetPinDialog(
    onDismiss: () -> Unit,
    onSet: (String) -> Unit
) {
    var pin1 by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("设置应用锁") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinField("设置 PIN（4-8 位数字）", pin1) { pin1 = it.filter { c -> c.isDigit() }.take(8) }
                PinField("再次输入确认", pin2) { pin2 = it.filter { c -> c.isDigit() }.take(8) }
                if (error != null) {
                    Text(error!!, color = Color(0xFFFF3B30), fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                if (pin1.length < 4 || pin1.length > 8) {
                    error = "PIN 需为 4-8 位数字"
                    return@TextButton
                }
                if (pin1 != pin2) {
                    error = "两次输入不一致"
                    return@TextButton
                }
                onSet(pin1)
            }) { Text("确定") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 验证 PIN 弹窗（对齐安卓 showVerifyPinDialog） */
@Composable
private fun VerifyPinDialog(
    title: String,
    onDismiss: () -> Unit,
    onVerified: () -> Unit
) {
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinField("4-8 位数字", pin) { pin = it.filter { c -> c.isDigit() }.take(8) }
                if (error != null) {
                    Text(error!!, color = Color(0xFFFF3B30), fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = {
                if (pin == Prefs.appLockPin) {
                    onVerified()
                } else {
                    error = "PIN 不正确"
                }
            }) { Text("确定") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 输入框颜色：Material 默认（与不传 colors 等价）。 */
@Composable
private fun themedFieldColors() = androidx.compose.material3.OutlinedTextFieldDefaults.colors()

/** PIN 输入框 */
@Composable
private fun PinField(label: String, value: String, onChange: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = { Text(label, color = Color(0xFFAAAAAA)) },
        singleLine = true,
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword
        ),
        colors = themedFieldColors(),
        modifier = Modifier.fillMaxWidth()
    )
}

/** 服务器选择弹窗（对齐安卓 SearchFragment.showServerSelector） */
@Composable
private fun ServerSelectorDialog(
    onDismiss: () -> Unit,
    onSelected: (name: String, key: String) -> Unit
) {
    val servers = Prefs.getServers()
    val currentKey = Prefs.searchServerKey

    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择服务器") },
        text = {
            Column {
                // 聚合搜索选项
                ServerOptionRow(
                    name = "聚合搜索",
                    isSelected = currentKey.isEmpty(),
                    onClick = { onSelected("聚合搜索", "") }
                )
                androidx.compose.material3.Divider(color = GomeTheme.Divider)
                // 各服务器
                servers.forEach { server ->
                    // key 用 ServerEntry.key()（与 Prefs.currentServerKey 同格式），旧的 protocol://host:port+path
                    // 永远对不上当前服务器，选中"当前服务器"也路由不到
                    val key = server.key()
                    val displayName = server.name.ifEmpty { server.host }
                    ServerOptionRow(
                        name = displayName,
                        isSelected = key == currentKey,
                        onClick = { onSelected(displayName, key) }
                    )
                    if (server != servers.last()) {
                        androidx.compose.material3.Divider(color = GomeTheme.Divider)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 服务器选项行（带选中对勾） */
@Composable
private fun ServerOptionRow(
    name: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            name,
            fontSize = 16.sp,
            color = GomeTheme.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        if (isSelected) {
            Text("✓", fontSize = 18.sp, color = GomeTheme.Accent)
        }
    }
}

/** 删除服务器选择弹窗（对齐安卓 showMoreMenu） */
@Composable
private fun DeleteServerDialog(
    servers: List<ServerEntry>,
    onDismiss: () -> Unit,
    onDelete: (ServerEntry) -> Unit
) {
    GlassAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("删除服务器") },
        text = {
            if (servers.isEmpty()) {
                Text("还没有保存的服务器", color = GomeTheme.DialogSubText)
            } else {
                Column {
                    servers.forEach { server ->
                        val displayName = server.name.ifEmpty { server.host }
                        Box(
                            modifier = Modifier.fillMaxWidth()
                                .clickable { onDelete(server) }
                                .padding(vertical = 12.dp)
                        ) {
                            Text(displayName, fontSize = 16.sp, color = GomeTheme.TextPrimary)
                        }
                        if (server != servers.last()) {
                            androidx.compose.material3.Divider(color = GomeTheme.Divider)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ServerField(label: String, value: String, isPassword: Boolean = false, onChange: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (isPassword) androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        colors = themedFieldColors(),
        modifier = Modifier.fillMaxWidth()
    )
}

/** 搜索（对齐 Android activity_search.xml：白底，药丸+圆角搜索框） */
@Composable
fun SearchScreen(onItemClick: (UiMediaItem) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<UiMediaItem>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchKey by remember { mutableStateOf(0) }
    // 搜索历史（持久化）
    var history by remember { mutableStateOf(Prefs.getSearchHistory()) }
    // 服务器选择弹窗状态
    var showServerSelector by remember { mutableStateOf(false) }
    var serverName by remember { mutableStateOf(Prefs.searchServerName) }

    LaunchedEffect(searchKey) {
        if (searchKey == 0) return@LaunchedEffect
        val q = query
        if (q.isBlank()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        try {
            results = Repo.search(q)
            // 保存到历史
            Prefs.addSearchHistory(q)
            history = Prefs.getSearchHistory()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            results = emptyList()
        }
        searching = false
    }

    Column(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
        // 服务器选择（聚合搜索）：药丸框（对齐 Android bg_pill：#F0F0F0，20dp 圆角）
        // 顶部留出统一透明标题栏高度
        Row(
            modifier = Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 76.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                serverName,
                fontSize = 15.sp,
                color = GomeTheme.TextPrimary,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFFF0F0F0))
                    .clickable { showServerSelector = true }
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }

        // 服务器选择弹窗
        if (showServerSelector) {
            ServerSelectorDialog(
                onDismiss = { showServerSelector = false },
                onSelected = { name, key ->
                    Prefs.searchServerName = name
                    Prefs.searchServerKey = key
                    serverName = name
                    showServerSelector = false
                    // 有搜索词时自动重新搜索
                    if (query.isNotBlank()) searchKey++
                }
            )
        }
        // 搜索框（对齐 Android bg_search_box：#F2F4F8，28dp 圆角，48dp 高）
        Row(
            Modifier.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color(0xFFF2F4F8))
                .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NavIcon(NavKind.SEARCH, tint = GomeTheme.TextPrimary.copy(alpha = 0.5f), iconSize = 24.dp)
            Spacer(Modifier.width(8.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Search
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onSearch = { searchKey++ }
                ),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontSize = 16.sp,
                    color = GomeTheme.TextPrimary
                ),
                modifier = Modifier.weight(1f).height(48.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text("搜索电影、剧集、演员", fontSize = 16.sp, color = Color(0xFFAAAAAA))
                        }
                        inner()
                    }
                }
            )
            // 清除按钮：40dp（对齐 Android btnClear），有文字时显示
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier.size(40.dp)
                        .clickable { query = "" },
                    contentAlignment = Alignment.Center
                ) {
                    CloseIcon(iconSize = 24.dp, tint = GomeTheme.TextSecondary)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            searching -> LoadingBox(Modifier.weight(1f))
            results == null -> {
                // 搜索历史
                if (history.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(top = 12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "搜索历史",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = GomeTheme.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            // 垃圾桶：32dp vector（对齐 Android ic_trash_gray）
                            Box(
                                modifier = Modifier.size(32.dp)
                                    .clickable {
                                        Prefs.clearSearchHistory()
                                        history = emptyList()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                TrashIcon(iconSize = 24.dp, tint = GomeTheme.TextSecondary)
                            }
                        }
                        // 历史标签流式布局
                        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                        androidx.compose.foundation.layout.FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            history.forEach { h ->
                                Text(
                                    h,
                                    fontSize = 13.sp,
                                    color = GomeTheme.TextPrimary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(Color(0xFFF2F4F8))
                                        .clickable {
                                            query = h
                                            searchKey++
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                } else {
                    // 空态（对齐 Android："输入关键词开始搜索" 15sp #AAAAAA 居中）
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text("输入关键词开始搜索", fontSize = 15.sp, color = Color(0xFFAAAAAA))
                    }
                }
            }
            else -> {
                // 结果数：13sp #8A8A8A（对齐 Android：marginStart 20dp）
                Text(
                    "找到 ${results!!.size} 个结果",
                    fontSize = 13.sp,
                    color = GomeTheme.TextSecondary,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 8.dp)
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(150.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 100.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(results!!.distinctBy { it.id }, key = { it.id }) { item ->
                        ItemCard(item, onClick = { onItemClick(item) })
                    }
                }
            }
        }
    }
}

/** 收藏页：左右两张等大卡片，左边收藏（5列），右边搜索（3列） */
@Composable
fun FavoritesScreen(onItemClick: (UiMediaItem) -> Unit) {
    var items by remember { mutableStateOf<List<UiMediaItem>?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(reloadKey) {
        items = null
        try {
            items = Repo.favorites()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            items = emptyList()
        }
    }

    Row(
        Modifier.fillMaxSize().background(GomeTheme.Bg)
            .padding(start = 16.dp, end = 16.dp, top = 76.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 左卡片：收藏（5列，更宽）
        Card(
            modifier = Modifier.weight(1.6f).fillMaxHeight(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
            colors = CardDefaults.cardColors(),
            border = null
        ) {
            Column(Modifier.fillMaxSize().padding(12.dp)) {
                val list = items
                when {
                    list == null -> LoadingBox(Modifier.weight(1f))
                    list.isEmpty() -> {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text("暂无收藏", fontSize = 15.sp, color = Color(0xFFAAAAAA))
                        }
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(5),
                            contentPadding = PaddingValues(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(list.distinctBy { it.id }, key = { it.id }) { item ->
                                ItemCard(item, onClick = { onItemClick(item) })
                            }
                        }
                    }
                }
            }
        }
        // 右卡片：搜索（3列）
        Card(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 4.dp),
            colors = CardDefaults.cardColors(),
            border = null
        ) {
            CompactSearchPanel(onItemClick = onItemClick)
        }
    }
}

/** 紧凑搜索面板（用于收藏页右卡片）：搜索框 + 3列结果 */
@Composable
fun CompactSearchPanel(onItemClick: (UiMediaItem) -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<UiMediaItem>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchKey by remember { mutableStateOf(0) }

    LaunchedEffect(searchKey) {
        if (searchKey == 0) return@LaunchedEffect
        val q = query
        if (q.isBlank()) {
            results = emptyList()
            searching = false
            return@LaunchedEffect
        }
        searching = true
        try {
            results = Repo.search(q)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            results = emptyList()
        }
        searching = false
    }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        // 搜索框
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(Color(0xFFF2F4F8))
                .padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            NavIcon(NavKind.SEARCH, tint = GomeTheme.TextPrimary.copy(alpha = 0.5f), iconSize = 20.dp)
            Spacer(Modifier.width(8.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Search
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                    onSearch = { searchKey++ }
                ),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontSize = 14.sp,
                    color = GomeTheme.TextPrimary
                ),
                modifier = Modifier.weight(1f).height(40.dp),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text("搜索", fontSize = 14.sp, color = Color(0xFFAAAAAA))
                        }
                        inner()
                    }
                }
            )
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier.size(32.dp)
                        .clickable { query = "" },
                    contentAlignment = Alignment.Center
                ) {
                    CloseIcon(iconSize = 20.dp, tint = GomeTheme.TextSecondary)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        when {
            searching -> LoadingBox(Modifier.weight(1f))
            results == null -> {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("输入关键词搜索", fontSize = 14.sp, color = Color(0xFFAAAAAA))
                }
            }
            results!!.isEmpty() -> {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("无结果", fontSize = 14.sp, color = Color(0xFFAAAAAA))
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(results!!.distinctBy { it.id }, key = { it.id }) { item ->
                        ItemCard(item, onClick = { onItemClick(item) })
                    }
                }
            }
        }
    }
}

/** 设置（1:1 Android 1.22.75：播放 / 界面 / 关于 三卡片） */
@Composable
fun SettingsScreen(
    onLogout: () -> Unit = {},
    onToggleDemo: (Boolean) -> Unit = {},
    onServerSelected: () -> Unit = {},
    /** compact=true：磨砂玻璃弹窗卡片内（380dp 宽，靠左顶栏下方），分类栏收窄、内容滚动 */
    compact: Boolean = false,
    onClose: () -> Unit = {}
) {
    // compact 设置浮层与全屏设置都用默认浅底深字，不继承底下主页/详情的渐变字色。
    val prefs = com.muse.gomepc.emby.Prefs
    // 弹窗状态
    var showDecodeDialog by remember { mutableStateOf(false) }
    var showCacheDialog by remember { mutableStateOf(false) }
    var showDanmakuDialog by remember { mutableStateOf(false) }
    var showThemeDialog by remember { mutableStateOf(false) }
    var showAnimationDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    // 刷新触发
    var refreshTick by remember { mutableStateOf(0) }

    fun decodeLabel(): String = when (prefs.decodeMode) {
        "mediacodec-copy" -> "HW+"
        "mediacodec" -> "HW"
        "no" -> "SW"
        else -> "Auto"
    }
    fun cacheLabel(): String = if (prefs.cacheEnabled) "${prefs.cacheSizeGb}G" else "关"
    fun danmakuLabel(): String {
        val srcs = prefs.danmakuSources
        return when {
            !prefs.danmakuEnabled -> "关"
            srcs.isEmpty() -> "未设置"
            else -> "${srcs.count { it.enabled }} / ${srcs.size} 源"
        }
    }
    fun themeLabel(): String = if (prefs.theme == "gradient") "渐变" else "原版"
    fun animLabel(): String = when (prefs.flybackMode) {
        0 -> "严格"
        2 -> "宽松"
        else -> "标准"
    }

    // 弹窗
    if (showDecodeDialog) {
        SettingSingleChoiceDialog(
            title = "解码",
            options = listOf("HW+（默认）", "HW", "SW", "Auto"),
            selected = when (prefs.decodeMode) {
                "mediacodec-copy" -> 0; "mediacodec" -> 1; "no" -> 2; else -> 3
            },
            onSelect = {
                prefs.decodeMode = when (it) {
                    0 -> "mediacodec-copy"; 1 -> "mediacodec"; 2 -> "no"; else -> "auto"
                }
                refreshTick++
                showDecodeDialog = false
            },
            onDismiss = { showDecodeDialog = false }
        )
    }
    if (showCacheDialog) {
        SettingCacheDialog(
            onDismiss = { showCacheDialog = false },
            onConfirm = { refreshTick++ ; showCacheDialog = false }
        )
    }
    if (showDanmakuDialog) {
        SettingDanmakuDialog(
            onDismiss = { showDanmakuDialog = false },
            onConfirm = { refreshTick++ ; showDanmakuDialog = false }
        )
    }
    if (showThemeDialog) {
        SettingSingleChoiceDialog(
            title = "主题",
            options = listOf("原版", "渐变"),
            selected = if (prefs.theme == "gradient") 1 else 0,
            onSelect = {
                GomeTheme.applyTheme(if (it == 1) "gradient" else "original")
                refreshTick++
                showThemeDialog = false
            },
            onDismiss = { showThemeDialog = false }
        )
    }
    if (showAnimationDialog) {
        SettingAnimationDialog(
            onDismiss = { showAnimationDialog = false },
            onConfirm = { refreshTick++ ; showAnimationDialog = false }
        )
    }
    if (showAboutDialog) {
        SettingAboutDialog(onDismiss = { showAboutDialog = false })
    }

    // 用 refreshTick 触发重组刷新显示值
    refreshTick.let { }
    var selectedTab by remember { mutableStateOf(0) }
    if (compact) {
        CompactSettingsCard(
            selectedTab = selectedTab,
            onTabSelect = { selectedTab = it },
            onClose = onClose,
            onServerSelected = onServerSelected,
            onLogout = onLogout,
            decodeLabel = decodeLabel(),
            cacheLabel = cacheLabel(),
            danmakuLabel = danmakuLabel(),
            themeLabel = themeLabel(),
            animLabel = animLabel(),
            onDecode = { showDecodeDialog = true },
            onCache = { showCacheDialog = true },
            onDanmaku = { showDanmakuDialog = true },
            onTheme = { showThemeDialog = true },
            onAnimation = { showAnimationDialog = true },
            onAbout = { showAboutDialog = true }
        )
        return
    }
    Row(
        if (compact) Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(16.dp)
        else Modifier.fillMaxSize().background(if (GomeTheme.gradient) GomeTheme.Bg else Color(0xFFF2F1F6))
            .padding(top = 76.dp, bottom = 24.dp, start = 16.dp, end = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 30.dp)
    ) {
        Column(
            if (compact) Modifier.width(92.dp) else Modifier.weight(1f).fillMaxHeight()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "设置",
                    fontSize = if (compact) 20.sp else 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (compact) GomeTheme.DialogText
                        else Color.Black,
                    modifier = Modifier.padding(bottom = 10.dp, start = if (compact) 4.dp else 10.dp)
                )
                if (compact) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        "✕",
                        fontSize = 16.sp,
                        color = GomeTheme.DialogSubText,
                        modifier = Modifier.clickable { onClose() }.padding(6.dp)
                    )
                }
            }
            Column(
                Modifier.fillMaxWidth()
                    .background(
                        if (compact) (if (GomeTheme.glassDark) Color(0x1FFFFFFF) else Color(0x59FFFFFF))
                        else Color.White,
                        RoundedCornerShape(16.dp)
                    )
                    .padding(if (compact) 6.dp else 12.dp)
            ) {
                listOf("服务器", "播放", "界面", "字幕", "网络", "关于").forEachIndexed { i, s ->
                    val sel = i == selectedTab
                    Box(
                        Modifier.fillMaxWidth().padding(vertical = 3.dp)
                            .background(
                                if (sel) (if (compact) (if (GomeTheme.glassDark) Color(0x33FFFFFF) else Color(0x1A2F6FED))
                                    else Color(0xFFF2F1F6)) else Color.Transparent,
                                RoundedCornerShape(14.dp)
                            )
                            .clickable { selectedTab = i }
                            .padding(horizontal = if (compact) 10.dp else 16.dp, vertical = if (compact) 10.dp else 14.dp)
                    ) {
                        Text(
                            s,
                            fontSize = if (compact) 16.sp else 19.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            color = if (compact) (if (sel) GomeTheme.DialogText else GomeTheme.DialogSubText)
                                else if (sel) (Color(0xFF172029)) else (Color(0xFF52606A))
                        )
                    }
                }
            }
        }
        if (selectedTab == 0) {
            // ===== 服务器：从资源库搬过来，嵌入设置页第一排 =====
            ServerCardsGrid(
                modifier = Modifier.weight(if (compact) 1f else 4f).fillMaxHeight(),
                onServerSelected = onServerSelected,
                showTitle = false,
                topPadding = 0.dp,
                compact = compact
            )
        } else {
        LazyColumn(
            Modifier.weight(if (compact) 1f else 4f).fillMaxHeight(),
            contentPadding = PaddingValues(bottom = if (compact) 8.dp else 24.dp)
        ) {
            when (selectedTab) {
                1 -> {
                    // ===== 播放卡片 =====
                    item { SettingGroupTitle("播放") }
        item {
            SettingCard {
                SettingRowVector(
                    label = "解码",
                    iconBg = Color(0xFF2F7CF6),
                    paths = SETTING_ICON_DECODE,
                    value = decodeLabel(),
                    showDivider = true,
                    onClick = { showDecodeDialog = true }
                )
                SettingRowVector(
                    label = "缓存",
                    iconBg = Color(0xFFFF9F0A),
                    paths = SETTING_ICON_CACHE,
                    value = cacheLabel(),
                    showDivider = true,
                    onClick = { showCacheDialog = true }
                )
                SettingRowVector(
                    label = "弹幕",
                    iconBg = Color(0xFF34C759),
                    paths = SETTING_ICON_DANMAKU,
                    value = danmakuLabel(),
                    showDivider = false,
                    onClick = { showDanmakuDialog = true }
                )
            }
        }
                }
                2 -> {
        // ===== 界面卡片 =====
        item { SettingGroupTitle("界面") }
        item {
            SettingCard {
                SettingRowVector(
                    label = "主题",
                    iconBg = Color(0xFF0A84FF),
                    paths = SETTING_ICON_ANIM,
                    value = themeLabel(),
                    showDivider = true,
                    onClick = { showThemeDialog = true }
                )
                SettingRowVector(
                    label = "动画",
                    iconBg = Color(0xFFAF52DE),
                    paths = SETTING_ICON_ANIM,
                    value = animLabel(),
                    showDivider = false,
                    onClick = { showAnimationDialog = true }
                )
            }
        }
                }
                3 -> {
                    item { SettingGroupTitle("字幕") }
                    item {
                        SettingCard {
                            Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                                Text("暂无字幕相关设置", fontSize = 15.sp, color = if (LocalGlassCard.current) GomeTheme.DialogSubText else Color(0xFF8E8E93))
                            }
                        }
                    }
                }
                4 -> {
                    item { SettingGroupTitle("网络") }
                    item {
                        SettingCard {
                            Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                                Text("暂无网络相关设置", fontSize = 15.sp, color = if (LocalGlassCard.current) GomeTheme.DialogSubText else Color(0xFF8E8E93))
                            }
                        }
                    }
                }
                5 -> {
        // ===== 关于卡片 =====
        item { SettingGroupTitle("关于") }
        item {
            SettingCard {
                SettingRowVector(
                    label = "关于",
                    iconBg = Color(0xFF8E8E93),
                    paths = null,
                    iconText = "i",
                    value = AppVersion.DISPLAY,
                    showDivider = false,
                    onClick = { showAboutDialog = true }
                )
            }
        }
                }
            }
        }
    }
    }
}

// ===== compact 磨砂玻璃设置卡（效果图排版）：标题行 + 左侧图标栏 + 右侧行式内容 =====

private data class GlassTabMeta(val label: String, val title: String, val desc: String)

private val GLASS_TABS = listOf(
    GlassTabMeta("服务器", "服务器", "点选即可切换，切换后直接登录，不用重新输入密码。"),
    GlassTabMeta("播放", "播放", "解码、缓存与弹幕"),
    GlassTabMeta("界面", "界面", "主题与动画"),
    GlassTabMeta("字幕", "字幕", "字幕相关设置"),
    GlassTabMeta("网络", "网络", "网络相关设置"),
    GlassTabMeta("关于", "关于", "版本信息")
)

/** 分类图标（Canvas 线条绘制，效果图同款：服务器/播放/界面/字幕/网络/关于） */
@Composable
private fun GlassTabIcon(index: Int, color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width; val h = size.height
        val stroke = Stroke(width = w * 0.09f)
        when (index) {
            0 -> { // 服务器：两层机箱 + 指示点
                drawRoundRect(color, Offset(w * 0.14f, h * 0.16f), androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.30f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
                drawRoundRect(color, Offset(w * 0.14f, h * 0.56f), androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.30f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
                drawCircle(color, w * 0.055f, Offset(w * 0.28f, h * 0.31f))
                drawCircle(color, w * 0.055f, Offset(w * 0.28f, h * 0.71f))
            }
            1 -> { // 播放：圆 + 三角
                drawCircle(color, w * 0.40f, Offset(w / 2, h / 2), style = stroke)
                val p = androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.42f, h * 0.34f); lineTo(w * 0.42f, h * 0.66f); lineTo(w * 0.68f, h * 0.50f); close()
                }
                drawPath(p, color)
            }
            2 -> { // 界面：窗口 + 顶栏
                drawRoundRect(color, Offset(w * 0.12f, h * 0.18f), androidx.compose.ui.geometry.Size(w * 0.76f, h * 0.64f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
                drawLine(color, Offset(w * 0.12f, h * 0.38f), Offset(w * 0.88f, h * 0.38f), strokeWidth = w * 0.09f)
            }
            3 -> { // 字幕：框 + 两行字幕线
                drawRoundRect(color, Offset(w * 0.10f, h * 0.24f), androidx.compose.ui.geometry.Size(w * 0.80f, h * 0.52f), androidx.compose.ui.geometry.CornerRadius(w * 0.08f), style = stroke)
                drawLine(color, Offset(w * 0.24f, h * 0.50f), Offset(w * 0.76f, h * 0.50f), strokeWidth = w * 0.09f)
                drawLine(color, Offset(w * 0.34f, h * 0.64f), Offset(w * 0.66f, h * 0.64f), strokeWidth = w * 0.09f)
            }
            4 -> { // 网络：wifi 弧 + 点
                drawArc(color, 215f, 110f, false, Offset(w * 0.08f, h * 0.10f), androidx.compose.ui.geometry.Size(w * 0.84f, h * 0.84f), style = stroke)
                drawArc(color, 215f, 110f, false, Offset(w * 0.24f, h * 0.26f), androidx.compose.ui.geometry.Size(w * 0.52f, h * 0.52f), style = stroke)
                drawCircle(color, w * 0.07f, Offset(w / 2, h * 0.74f))
            }
            else -> { // 关于：圆 + i
                drawCircle(color, w * 0.40f, Offset(w / 2, h / 2), style = stroke)
                drawCircle(color, w * 0.06f, Offset(w / 2, h * 0.34f))
                drawLine(color, Offset(w / 2, h * 0.46f), Offset(w / 2, h * 0.68f), strokeWidth = w * 0.10f)
            }
        }
    }
}

@Composable
private fun CompactSettingsCard(
    selectedTab: Int,
    onTabSelect: (Int) -> Unit,
    onClose: () -> Unit,
    onServerSelected: () -> Unit,
    onLogout: () -> Unit,
    decodeLabel: String,
    cacheLabel: String,
    danmakuLabel: String,
    themeLabel: String,
    animLabel: String,
    onDecode: () -> Unit,
    onCache: () -> Unit,
    onDanmaku: () -> Unit,
    onTheme: () -> Unit,
    onAnimation: () -> Unit,
    onAbout: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp)) {
        // 标题行：设置 + 版本小字 + 右上圆形关闭
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("设置", fontSize = 23.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
                Text(
                    "Gome PC · ${AppVersion.NAME}",
                    fontSize = 12.sp,
                    color = GomeTheme.DialogSubText,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Box(
                Modifier.size(34.dp)
                    .clip(CircleShape)
                    .background(if (GomeTheme.glassDark) Color(0x26FFFFFF) else Color(0x14000000))
                    .tapClick { onClose() },
                contentAlignment = Alignment.Center
            ) {
                Text("✕", fontSize = 15.sp, color = GomeTheme.DialogText)
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth()) {
            // 左侧窄图标栏：图标在上、文字在下，选中圆角高亮+强调色
            Column(
                Modifier.width(60.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                GLASS_TABS.forEachIndexed { i, tab ->
                    val sel = i == selectedTab
                    val tint = if (sel) GomeTheme.GlassAccent else GomeTheme.DialogSubText
                    Column(
                        Modifier.fillMaxWidth()
                            .padding(vertical = 2.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (sel) (if (GomeTheme.glassDark) Color(0x2EFFFFFF) else Color(0x1A2F6FED))
                                else Color.Transparent
                            )
                            .tapClick { onTabSelect(i) }
                            .padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        GlassTabIcon(i, tint)
                        Text(
                            tab.label,
                            fontSize = 12.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            color = tint,
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                }
                Text(
                    "GOME",
                    fontSize = 10.sp,
                    color = GomeTheme.DialogSubText,
                    modifier = Modifier.padding(top = 18.dp)
                )
            }
            Spacer(Modifier.width(6.dp))
            Box(Modifier.width(1.dp).height(380.dp).background(GomeTheme.Divider))
            Spacer(Modifier.width(14.dp))
            // 右侧内容：分类标题 + 说明 + 行式列表（高度按内容收，上限内滚动）
            Column(Modifier.weight(1f)) {
                val meta = GLASS_TABS[selectedTab]
                Text(meta.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
                Text(
                    meta.desc,
                    fontSize = 12.sp,
                    color = GomeTheme.DialogSubText,
                    modifier = Modifier.padding(top = 3.dp, bottom = 10.dp)
                )
                when (selectedTab) {
                    0 -> CompactServerTab(onServerSelected, onLogout)
                    1 -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                        item {
                            SettingCard {
                                SettingRowVector("解码", Color(0xFF2F7CF6), SETTING_ICON_DECODE, value = decodeLabel, showDivider = true, onClick = onDecode)
                                SettingRowVector("缓存", Color(0xFFFF9F0A), SETTING_ICON_CACHE, value = cacheLabel, showDivider = true, onClick = onCache)
                                SettingRowVector("弹幕", Color(0xFF34C759), SETTING_ICON_DANMAKU, value = danmakuLabel, showDivider = false, onClick = onDanmaku)
                            }
                        }
                    }
                    2 -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                        item {
                            SettingCard {
                                SettingRowVector("主题", Color(0xFF0A84FF), SETTING_ICON_ANIM, value = themeLabel, showDivider = true, onClick = onTheme)
                                SettingRowVector("动画", Color(0xFFAF52DE), SETTING_ICON_ANIM, value = animLabel, showDivider = false, onClick = onAnimation)
                            }
                        }
                    }
                    3 -> Text("暂无字幕相关设置", fontSize = 14.sp, color = GomeTheme.DialogSubText, modifier = Modifier.padding(vertical = 16.dp))
                    4 -> Text("暂无网络相关设置", fontSize = 14.sp, color = GomeTheme.DialogSubText, modifier = Modifier.padding(vertical = 16.dp))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                        item {
                            SettingCard {
                                SettingRowVector("关于", Color(0xFF8E8E93), null, iconText = "i", value = AppVersion.DISPLAY, showDivider = false, onClick = onAbout)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** compact 行：标题+说明，右侧开关或值› */
@Composable
private fun CompactSettingRow(
    title: String,
    desc: String,
    value: String? = null,
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    Row(
        Modifier.fillMaxWidth()
            // 开关行点整行切换（旧版只有开关本身可点，点标题没反应）；
            // 点开关时开关消费松手，整行 tap 取消，不会双重切换
            .then(
                when {
                    onClick != null -> Modifier.tapClick { onClick() }
                    checked != null && onCheckedChange != null ->
                        Modifier.tapClick { onCheckedChange(!checked) }
                    else -> Modifier
                }
            )
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
            Text(desc, fontSize = 12.sp, color = GomeTheme.DialogSubText, modifier = Modifier.padding(top = 2.dp))
        }
        if (checked != null) {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = androidx.compose.material3.SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = GomeTheme.GlassAccent,
                    uncheckedThumbColor = Color.White,
                    uncheckedTrackColor = if (GomeTheme.glassDark) Color(0x40FFFFFF) else Color(0x33000000)
                )
            )
        } else if (value != null) {
            Text(value, fontSize = 14.sp, color = GomeTheme.DialogSubText)
            Text(" ›", fontSize = 16.sp, color = GomeTheme.DialogSubText)
        }
    }
}

/** compact 服务器分类：行式服务器列表 + 添加按钮 + 登录分组 + 退出登录（效果图） */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun CompactServerTab(
    onServerSelected: () -> Unit,
    onLogout: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var switching by remember { mutableStateOf(false) }
    var servers by remember { mutableStateOf(Prefs.getServers()) }
    var switchError by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var serverToEdit by remember { mutableStateOf<ServerEntry?>(null) }
    val reorderState = remember { ServerReorderState() }
    var showSetPin by remember { mutableStateOf(false) }
    var showVerifyPin by remember { mutableStateOf(false) }
    var showLockManage by remember { mutableStateOf(false) }
    var showTimeoutDialog by remember { mutableStateOf(false) }
    var autoLogin by remember { mutableStateOf(Prefs.autoLogin) }
    var pinSet by remember { mutableStateOf(Prefs.appLockPin.isNotEmpty()) }
    var timeoutSec by remember { mutableStateOf(Prefs.connectTimeoutSec) }

    fun refresh() { servers = Prefs.getServers() }

    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 540.dp)) {
        if (switchError != null) {
            item {
                Text(
                    switchError!!,
                    fontSize = 13.sp,
                    color = Color(0xFFFF453A),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                )
            }
        }
        itemsIndexed(servers, key = { _, server -> server.key() }) { index, server ->
            val isCurrent = Prefs.serverName == server.name
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 2.dp)
                        .serverReorderDrag(
                            state = reorderState,
                            key = server.key(),
                            index = index,
                            itemCount = servers.size,
                            onMove = { from, to ->
                                servers = servers.toMutableList().apply { add(to, removeAt(from)) }
                            },
                            onDragEnd = { Prefs.reorderServers(servers); refresh() }
                        )
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (isCurrent) Color(0xFFEAF3FF) else Color.White)
                        // 单击切换、长按上下拖动排序（编辑点右侧›）；松手触发，拖动刚结束的误触挡掉
                        .tapClick {
                            if (System.currentTimeMillis() - reorderState.lastDragEndMs < 350) return@tapClick
                            if (switching) return@tapClick
                            val isSame = server.host == Prefs.host &&
                                server.port == Prefs.port &&
                                server.path == Prefs.path &&
                                server.username == Prefs.username
                            if (isSame && Prefs.isLoggedIn()) {
                                onServerSelected()
                                return@tapClick
                            }
                            switching = true
                            scope.launch {
                                val errMsg = trySwitchServer(server)
                                switching = false
                                if (errMsg == null) onServerSelected()
                                else switchError = "切换失败：$errMsg"
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.width(48.dp).height(32.dp).clip(RoundedCornerShape(8.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                        ServerIcon(serverName = server.name.ifEmpty { server.host }, serverKey = server.key(), modifier = Modifier.width(44.dp).height(28.dp), fallback = { Text(server.name.take(1).uppercase().ifEmpty { "服" }, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = GomeTheme.Accent) })
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            server.name.ifEmpty { server.host },
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isCurrent) GomeTheme.GlassAccent else GomeTheme.DialogText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isCurrent) {
                        Box(Modifier.clip(RoundedCornerShape(50)).background(Color(0xFFE6F7EC)).padding(horizontal = 8.dp, vertical = 3.dp)) {
                            Text("● 已连接", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1F9D55))
                        }
                    }
                    // 编辑入口（编辑弹窗内含删除/备用线路/改密码/换图标）。
                    // 按下即触发，点一下进编辑。
                    Box(
                        Modifier.size(32.dp).pressClick { serverToEdit = server },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("›", fontSize = 20.sp, color = GomeTheme.DialogSubText)
                    }
                }
                
            }
        }
        item {
            // 全宽添加服务器按钮（按下即触发，同编辑入口，首点不被吞）
            Box(
                Modifier.fillMaxWidth().padding(top = 10.dp).height(34.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .border(1.dp, Color(0xFFB9C6D8), RoundedCornerShape(12.dp))
                    .pressClick { showAddDialog = true },
                contentAlignment = Alignment.Center
            ) {
                Text("＋  添加服务器", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
            }
            Text(
                "登录",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = GomeTheme.DialogSubText,
                modifier = Modifier.padding(top = 20.dp, bottom = 2.dp)
            )
            CompactSettingRow(
                title = "启动时自动登录",
                desc = "打开 Gome 直接进入上次的服务器",
                checked = autoLogin,
                onCheckedChange = {
                    autoLogin = it
                    Prefs.autoLogin = it
                }
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            CompactSettingRow(
                title = "连接超时",
                desc = "服务器无响应时等待多久",
                value = "$timeoutSec 秒",
                onClick = { showTimeoutDialog = true }
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            CompactSettingRow(
                title = "应用锁",
                desc = "打开 Gome 时输入 PIN",
                value = if (pinSet) "已开启" else "未开启",
                onClick = { if (pinSet) showVerifyPin = true else showSetPin = true }
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Text(
                "退出登录",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFFF453A),
                modifier = Modifier.tapClick { onLogout() }.padding(vertical = 16.dp)
            )
        }
    }

    if (showAddDialog) {
        AddServerDialog(
            onDismiss = { showAddDialog = false },
            onAdded = { refresh(); showAddDialog = false }
        )
    }
    val editTarget = serverToEdit
    if (editTarget != null) {
        AddServerDialog(
            existing = editTarget,
            onDismiss = { serverToEdit = null },
            onAdded = { refresh(); serverToEdit = null }
        )
    }
    if (showTimeoutDialog) {
        val options = listOf(5, 10, 15, 30, 60)
        SettingSingleChoiceDialog(
            title = "连接超时",
            options = options.map { "$it 秒" },
            selected = options.indexOf(timeoutSec).coerceAtLeast(0),
            onSelect = {
                timeoutSec = options[it]
                Prefs.connectTimeoutSec = options[it]
                showTimeoutDialog = false
            },
            onDismiss = { showTimeoutDialog = false }
        )
    }
    if (showSetPin) {
        SetPinDialog(
            onDismiss = { showSetPin = false },
            onSet = { pin ->
                Prefs.appLockPin = pin
                pinSet = pin.isNotEmpty()
                showSetPin = false
            }
        )
    }
    if (showVerifyPin) {
        VerifyPinDialog(
            title = "输入 PIN 以管理应用锁",
            onDismiss = { showVerifyPin = false },
            onVerified = {
                showVerifyPin = false
                showLockManage = true
            }
        )
    }
    if (showLockManage) {
        GlassAlertDialog(
            onDismissRequest = { showLockManage = false },
            title = { Text("应用锁已开启") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    Prefs.appLockPin = ""
                    pinSet = false
                    showLockManage = false
                }) { Text("关闭应用锁") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showLockManage = false }) { Text("取消") }
            }
        )
    }
}

// ===== 设置页 vector 图标 pathData（1:1 Android drawable，白 glyph）=====
private val SETTING_ICON_DECODE = listOf(
    "M9,7h6c0.6,0 1,0.4 1,1v8c0,0.6 -0.4,1 -1,1H9c-0.6,0 -1,-0.4 -1,-1V8c0,-0.6 0.4,-1 1,-1zM10.5,10.5v3l2.5,-1.5z",
    "M6,9H4v6h2zM20,9h-2v6h2zM9,4v2h6V4zM9,18v2h6v-2z"
)
private val SETTING_ICON_CACHE = listOf(
    "M12,4c4.4,0 8,1.1 8,2.5S16.4,9 12,9S4,7.9 4,6.5S7.6,4 12,4zM4,8.5c0,1.4 3.6,2.5 8,2.5s8,-1.1 8,-2.5v6c0,1.4 -3.6,2.5 -8,2.5s-8,-1.1 -8,-2.5v-6z"
)
private val SETTING_ICON_DANMAKU = listOf(
    "M4,4h16c1.1,0 2,0.9 2,2v10c0,1.1 -0.9,2 -2,2H8l-4,4V6c0,-1.1 0.9,-2 2,-2z"
)
private val SETTING_ICON_ANIM = listOf(
    "M12,3c5.5,0 10,4.5 10,10c0,1.5 -1.2,2.7 -2.7,2.7h-2.1c-0.8,0 -1.5,0.7 -1.5,1.5c0,0.8 -0.7,1.5 -1.5,1.5H12c-5.5,0 -10,-4.5 -10,-10S6.5,3 12,3zM7.5,8.5c-0.8,0 -1.5,0.7 -1.5,1.5s0.7,1.5 1.5,1.5s1.5,-0.7 1.5,-1.5s-0.7,-1.5 -1.5,-1.5zM10,6c-0.8,0 -1.5,0.7 -1.5,1.5S9.2,9 10,9s1.5,-0.7 1.5,-1.5S10.8,6 10,6zM14,6c-0.8,0 -1.5,0.7 -1.5,1.5S13.2,9 14,9s1.5,-0.7 1.5,-1.5S14.8,6 14,6zM16.5,8.5c-0.8,0 -1.5,0.7 -1.5,1.5s0.7,1.5 1.5,1.5s1.5,-0.7 1.5,-1.5s-0.7,-1.5 -1.5,-1.5z"
)

/** 设置行：29dp 彩色圆角图标（白 vector glyph）+ 16sp 标签 + 右侧值 + › */
@Composable
private fun SettingRowVector(
    label: String,
    iconBg: Color,
    paths: List<String>?,
    iconText: String? = null,
    value: String? = null,
    showDivider: Boolean = true,
    onClick: (() -> Unit)? = null
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(68.dp)
                .then(
                    when {
                        onClick == null -> Modifier
                        LocalGlassCard.current -> Modifier.tapClick { onClick.invoke() }
                        else -> Modifier.clickable { onClick.invoke() }
                    }
                )
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(38.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                if (paths != null) {
                    SettingVectorIcon(paths = paths, tint = Color.White, modifier = Modifier.size(24.dp))
                } else {
                    Text(iconText ?: "", fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.width(16.dp))
            Text(
                label,
                fontSize = 20.sp,
                color = if (LocalGlassCard.current) GomeTheme.DialogText
                    else Color.Black,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (value != null) {
                Text(value, fontSize = 19.sp, color = if (LocalGlassCard.current) GomeTheme.DialogSubText else Color(0xFF8E8E93))
                Spacer(Modifier.width(6.dp))
            }
            Text("›", fontSize = 28.sp, color = if (LocalGlassCard.current) GomeTheme.DialogSubText else Color(0xFFC7C7CC))
        }
        if (showDivider) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = 70.dp)
                    .height(1.dp)
                    .background(if (LocalGlassCard.current) GomeTheme.Divider else Color(0xFFEFEFF4))
            )
        }
    }
}

/** 设置页多路径填充 vector 图标（白 glyph） */
@Composable
private fun SettingVectorIcon(paths: List<String>, tint: Color, modifier: Modifier = Modifier) {
    val parsed = remember(paths) { paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(modifier = modifier) {
        val sc = size.minDimension / 24f
        val dx = (size.width - 24f * sc) / 2f
        val dy = (size.height - 24f * sc) / 2f
        withTransform({ translate(dx, dy); scale(sc, sc) }) {
            for (p in parsed) drawPath(p, tint)
        }
    }
}

/** 毛底弹窗：同款磨砂玻璃表面（半透明 tint + 顶部高光 + 描边 + 阴影），Dialog 窗口居中 */
@Composable
private fun MaoDiDialog(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    GlassDialog(onDismiss = onDismiss) {
        Box(Modifier.padding(20.dp), contentAlignment = Alignment.Center) {
            content()
        }
    }
}

/** 单选弹窗：解码 / dock */
@Composable
private fun SettingSingleChoiceDialog(
    title: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    MaoDiDialog(onDismiss = onDismiss) {
        Column(Modifier.width(280.dp)) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
            options.forEachIndexed { i, opt ->
                Row(
                    Modifier.fillMaxWidth().height(48.dp)
                        .clickable { onSelect(i) }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    androidx.compose.material3.RadioButton(
                        selected = i == selected,
                        onClick = { onSelect(i) }
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(opt, fontSize = 16.sp, color = GomeTheme.DialogText)
                }
                if (i < options.size - 1) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text("取消", fontSize = 16.sp, color = GomeTheme.Accent,
                    modifier = Modifier.clickable { onDismiss() }.padding(8.dp))
            }
        }
    }
}

/** 缓存弹窗：开关 + 1G/2G/3G */
@Composable
private fun SettingCacheDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val prefs = com.muse.gomepc.emby.Prefs
    var enabled by remember { mutableStateOf(prefs.cacheEnabled) }
    var size by remember { mutableStateOf(prefs.cacheSizeGb) }
    MaoDiDialog(onDismiss = onDismiss) {
        Column(Modifier.width(300.dp)) {
            Text("缓存", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
            Row(
                Modifier.fillMaxWidth().height(48.dp).clickable { enabled = !enabled },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("启用缓存", fontSize = 16.sp, color = GomeTheme.DialogText, modifier = Modifier.weight(1f))
                androidx.compose.material3.Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Text("缓存大小", fontSize = 14.sp, color = GomeTheme.DialogSubText,
                modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf(1, 2, 3).forEach { s ->
                    Row(
                        Modifier.clickable { size = s }.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        androidx.compose.material3.RadioButton(selected = size == s, onClick = { size = s })
                        Text("${s}G", fontSize = 16.sp, color = GomeTheme.DialogText)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("切换后重新加载生效", fontSize = 12.sp, color = GomeTheme.DialogSubText,
                modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text("取消", fontSize = 16.sp, color = GomeTheme.DialogSubText,
                    modifier = Modifier.clickable { onDismiss() }.padding(8.dp))
                Spacer(Modifier.width(8.dp))
                Text("确定", fontSize = 16.sp, color = GomeTheme.Accent,
                    modifier = Modifier.clickable {
                        prefs.cacheEnabled = enabled
                        prefs.cacheSizeGb = size
                        onConfirm()
                    }.padding(8.dp))
            }
        }
    }
}

/**
 * 弹幕源管理弹窗（1:1 Android showDanmakuSourcesDialog）。
 * 顶部"启用弹幕"总开关；中间源列表（每条可开关/删除）；底部"＋ 添加弹幕源"。
 */
@Composable
private fun SettingDanmakuDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val prefs = com.muse.gomepc.emby.Prefs
    var enabled by remember { mutableStateOf(prefs.danmakuEnabled) }
    var sources by remember { mutableStateOf(prefs.danmakuSources) }
    var showAddDialog by remember { mutableStateOf(false) }
    var addText by remember { mutableStateOf("") }
    var addError by remember { mutableStateOf<String?>(null) }

    fun persistSources(list: List<com.muse.gomepc.emby.Prefs.DanmakuSource>) {
        sources = list
        prefs.danmakuSources = list
    }

    if (showAddDialog) {
        MaoDiDialog(onDismiss = { showAddDialog = false; addError = null }) {
            Column(Modifier.width(300.dp)) {
                Text("添加弹幕源", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp))
                Text("dandanplay 兼容的 API 地址（如自建 danmu_api）",
                    fontSize = 13.sp, color = GomeTheme.DialogSubText,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = addText,
                    onValueChange = { addText = it; addError = null },
                    label = { Text("https://你的弹幕API地址") },
                    singleLine = true,
                    colors = themedFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (addError != null) {
                    Text(addError!!, fontSize = 13.sp, color = Color(0xFFFF3B30),
                        modifier = Modifier.padding(top = 4.dp))
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Text("取消", fontSize = 16.sp, color = GomeTheme.DialogSubText,
                        modifier = Modifier.clickable {
                            showAddDialog = false; addError = null
                        }.padding(8.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("添加", fontSize = 16.sp, color = GomeTheme.Accent,
                        modifier = Modifier.clickable {
                            val ok = prefs.addDanmakuSource(addText)
                            if (ok) {
                                sources = prefs.danmakuSources
                                addText = ""
                                showAddDialog = false
                            } else {
                                addError = "地址为空或已存在"
                            }
                        }.padding(8.dp))
                }
            }
        }
    }

    MaoDiDialog(onDismiss = onDismiss) {
        Column(Modifier.width(340.dp)) {
            Text("弹幕源（dandanplay 兼容）", fontSize = 18.sp, fontWeight = FontWeight.Bold,
                color = GomeTheme.DialogText,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
            Row(
                Modifier.fillMaxWidth().height(48.dp).clickable {
                    enabled = !enabled
                    prefs.danmakuEnabled = enabled
                    if (enabled) prefs.danmakuDisabled = false
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("启用弹幕", fontSize = 16.sp, color = GomeTheme.DialogText, modifier = Modifier.weight(1f))
                androidx.compose.material3.Switch(
                    checked = enabled,
                    onCheckedChange = {
                        enabled = it
                        prefs.danmakuEnabled = it
                        if (it) prefs.danmakuDisabled = false
                    }
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            // 源列表
            androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = 280.dp)
            ) {
                items(sources.size) { i ->
                    val s = sources[i]
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        androidx.compose.material3.Checkbox(
                            checked = s.enabled,
                            onCheckedChange = { on ->
                                persistSources(sources.map {
                                    if (it.url == s.url) it.copy(enabled = on) else it
                                })
                            }
                        )
                        Text(
                            s.url,
                            fontSize = 14.sp,
                            color = GomeTheme.DialogText,
                            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                            maxLines = 2
                        )
                        Text("删除", fontSize = 14.sp, color = Color(0xFFFF3B30),
                            modifier = Modifier.clickable {
                                persistSources(sources.filter { it.url != s.url })
                            }.padding(8.dp))
                    }
                    if (i < sources.size - 1) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
                    }
                }
            }
            if (sources.isEmpty()) {
                Text("暂无弹幕源，点击下方添加",
                    fontSize = 14.sp, color = GomeTheme.DialogSubText,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp))
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Text("＋ 添加弹幕源", fontSize = 16.sp, color = GomeTheme.Accent,
                modifier = Modifier.fillMaxWidth().clickable { showAddDialog = true }
                    .padding(vertical = 14.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text("关闭", fontSize = 16.sp, color = GomeTheme.Accent,
                    modifier = Modifier.clickable { onConfirm() }.padding(8.dp))
            }
        }
    }
}

/** 动画弹窗：飞回动画（严格/标准/宽松）+ 缩放动画（1倍/2倍/3倍），横排 */
@Composable
private fun SettingAnimationDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val prefs = com.muse.gomepc.emby.Prefs
    var flyback by remember { mutableStateOf(prefs.flybackMode) }
    var zoom by remember { mutableStateOf(prefs.zoomSpeed) }
    MaoDiDialog(onDismiss = onDismiss) {
        Column(Modifier.width(320.dp)) {
            // 标题居中
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("动画", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText)
            }
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Spacer(Modifier.height(12.dp))
            Text("飞回动画", fontSize = 14.sp, color = GomeTheme.DialogSubText)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf(0 to "严格", 1 to "标准", 2 to "宽松").forEach { (v, label) ->
                    Row(
                        Modifier.weight(1f).height(48.dp)
                            .clickable { flyback = v },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        androidx.compose.material3.RadioButton(selected = flyback == v, onClick = { flyback = v })
                        Text(label, fontSize = 16.sp, color = GomeTheme.DialogText)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Spacer(Modifier.height(12.dp))
            Text("缩放动画", fontSize = 14.sp, color = GomeTheme.DialogSubText)
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf(1 to "1倍", 2 to "2倍", 3 to "3倍").forEach { (v, label) ->
                    Row(
                        Modifier.weight(1f).height(48.dp)
                            .clickable { zoom = v },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        androidx.compose.material3.RadioButton(selected = zoom == v, onClick = { zoom = v })
                        Text(label, fontSize = 16.sp, color = GomeTheme.DialogText)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Text("取消", fontSize = 16.sp, color = GomeTheme.DialogSubText,
                    modifier = Modifier.clickable { onDismiss() }.padding(8.dp))
                Spacer(Modifier.width(8.dp))
                Text("确定", fontSize = 16.sp, color = GomeTheme.Accent,
                    modifier = Modifier.clickable {
                        prefs.flybackMode = flyback
                        prefs.zoomSpeed = zoom
                        onConfirm()
                    }.padding(8.dp))
            }
        }
    }
}

/** 关于弹窗 */
@Composable
private fun SettingAboutDialog(onDismiss: () -> Unit) {
    MaoDiDialog(onDismiss = onDismiss) {
        Column(Modifier.width(280.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("关于", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText,
                modifier = Modifier.padding(bottom = 12.dp))
            Text(
                "Gome ${AppVersion.DISPLAY}\nYamby 风格 Emby 客户端（MPV 内核）",
                fontSize = 14.sp, color = GomeTheme.DialogSubText,
            )
            Spacer(Modifier.height(16.dp))
            Text("确定", fontSize = 16.sp, color = GomeTheme.Accent,
                modifier = Modifier.clickable { onDismiss() }.padding(8.dp))
        }
    }
}

@Composable
private fun SettingGroupTitle(text: String) {
    Text(
        text,
        fontSize = 17.sp,
        color = if (LocalGlassCard.current) GomeTheme.DialogSubText
            else Color(0xFF8E8E93),
        modifier = Modifier.padding(start = 16.dp, bottom = 8.dp, top = 10.dp)
    )
}

@Composable
private fun SettingCard(content: @Composable () -> Unit) {
    val glass = LocalGlassCard.current
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (glass) (if (GomeTheme.glassDark) Color(0x1FFFFFFF) else Color(0x59FFFFFF))
                else Color.White
            )
            .then(if (glass) Modifier.border(1.dp, Color(0x14FFFFFF), RoundedCornerShape(16.dp)) else Modifier),
        content = { content() }
    )
}

/** 设置行：29dp 彩色图标 + 16sp 文字 + 右侧控件/值 + › */
@Composable
private fun SettingRowIcon(
    label: String,
    iconBg: Color,
    iconText: String,
    checked: Boolean? = null,
    onChange: ((Boolean) -> Unit)? = null,
    showDivider: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
    value: String? = null,
    onClick: (() -> Unit)? = null
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(68.dp)
                .clickable(enabled = onChange != null || onClick != null) {
                    if (onClick != null) onClick()
                    else onChange?.invoke(!(checked ?: false))
                }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(38.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Text(iconText, fontSize = 18.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(16.dp))
            Text(
                label,
                fontSize = 20.sp,
                color = Color.Black,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            when {
                trailing != null -> trailing()
                checked != null -> {
                    androidx.compose.material3.Switch(
                        checked = checked,
                        onCheckedChange = { onChange?.invoke(it) }
                    )
                }
                value != null -> {
                    Text(value, fontSize = 15.sp, color = GomeTheme.TextSecondary)
                    Spacer(Modifier.width(4.dp))
                }
            }
            if (onClick != null || (onChange == null && trailing == null && value == null)) {
                Text("›", fontSize = 22.sp, color = if (LocalGlassCard.current) GomeTheme.DialogSubText else Color(0xFFC7C7CC))
            }
        }
        if (showDivider) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = 53.dp)
                    .height(1.dp)
                    .background(Color(0xFFEFEFF4))
            )
        }
    }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 14.sp, color = GomeTheme.TextPrimary)
        Spacer(Modifier.weight(1f))
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** 详情页描边 vector 图标（1:1 Android drawable pathData，白 tint） */
@Composable
private fun DetailStrokeIcon(paths: List<String>, tint: Color, modifier: Modifier = Modifier) {
    val parsed = remember(paths) { paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(modifier = modifier) {
        val sc = size.minDimension / 24f
        val dx = (size.width - 24f * sc) / 2f
        val dy = (size.height - 24f * sc) / 2f
        withTransform({ translate(dx, dy); scale(sc, sc) }) {
            for (p in parsed) drawPath(p, tint, style = Stroke(width = 1.8f))
        }
    }
}

/** 详情页填充 vector 图标 */
@Composable
private fun DetailFillIcon(pathData: String, tint: Color, modifier: Modifier = Modifier) {
    val path = remember(pathData) { PathParser().parsePathString(pathData).toPath() }
    Canvas(modifier = modifier) {
        val sc = size.minDimension / 24f
        val dx = (size.width - 24f * sc) / 2f
        val dy = (size.height - 24f * sc) / 2f
        withTransform({ translate(dx, dy); scale(sc, sc) }) {
            drawPath(path, tint)
        }
    }
}

/** 详情页填充 vector 图标（多 path 版，用于 5 功能按钮的 Material 填充图标） */
@Composable
private fun DetailFillIcons(paths: List<String>, tint: Color, modifier: Modifier = Modifier) {
    val parsed = remember(paths) { paths.map { PathParser().parsePathString(it).toPath() } }
    Canvas(modifier = modifier) {
        val sc = size.minDimension / 24f
        val dx = (size.width - 24f * sc) / 2f
        val dy = (size.height - 24f * sc) / 2f
        withTransform({ translate(dx, dy); scale(sc, sc) }) {
            for (p in parsed) drawPath(p, tint)
        }
    }
}

// 5 功能图标 pathData（白环+毛玻璃风格，2026-10-13 定稿）
// 已看/收藏：填充图标；版本/音频：描边图标；字幕：CC
private val DETAIL_ICON_CHECK = listOf("M12,2C6.48,2 2,6.48 2,12s4.48,10 10,10 10,-4.48 10,-10S17.52,2 12,2zM10,17l-5,-5 1.41,-1.41L10,14.17l7.59,-7.59L19,8l-9,9z")
private val DETAIL_ICON_HEART_PLUS = listOf(
    "M12,21.35l-1.45,-1.32C5.4,15.36 2,12.28 2,8.5 2,5.42 4.42,3 7.5,3c1.74,0 3.41,0.81 4.5,2.09C13.09,3.81 14.76,3 16.5,3 19.58,3 22,5.42 22,8.5c0,3.78 -3.4,6.86 -8.55,11.54L12,21.35z"
)
private val DETAIL_ICON_FILM = listOf(
    "M3.5,5.5h17v13h-17z",
    "M7.5,5.5v13M16.5,5.5v13M3.5,10h4M3.5,14h4M16.5,10h4M16.5,14h4"
)
private val DETAIL_ICON_HEADPHONES = listOf(
    "M4.5,15v-2.5a7.5,7.5 0 0,1 15,0V15",
    "M3.5,14h4v6.5h-4zM16.5,14h4v6.5h-4z"
)
private val DETAIL_ICON_COMMENTS = listOf("M4,4h16c1.1,0 2,0.9 2,2v10c0,1.1 -0.9,2 -2,2H8l-4,4V6c0,-1.1 0.9,-2 2,-2z")
// 字幕 CC 图标（描边圆角矩形 + CC 文字用 path 绘制）
private val DETAIL_ICON_SUBTITLE_CC = listOf(
    "M3.5,5.5h17v13h-17z",
    "M9.2,10.2c-0.5,-0.4 -1.2,-0.6 -1.9,-0.6c-1.7,0 -3,1.2 -3,2.9s1.3,2.9 3,2.9c0.7,0 1.4,-0.2 1.9,-0.6M15.2,10.2c-0.5,-0.4 -1.2,-0.6 -1.9,-0.6c-1.7,0 -3,1.2 -3,2.9s1.3,2.9 3,2.9c0.7,0 1.4,-0.2 1.9,-0.6"
)
private const val DETAIL_ICON_BACK = "M20,11H7.83l5.59,-5.59L12,4l-8,8 8,8 1.41,-1.41L7.83,13H20v-2z"
private const val DETAIL_ICON_SEARCH = "M15.5,14h-0.79l-0.28,-0.27c1.2,-1.4 1.82,-3.31 1.48,-5.34c-0.47,-2.78 -2.79,-5 -5.59,-5.34c-4.23,-0.52 -7.79,3.04 -7.27,7.27c0.34,2.8 2.56,5.12 5.34,5.59c2.03,0.34 3.94,-0.28 5.34,-1.48l0.27,0.28v0.79l4.25,4.25c0.41,0.41 1.08,0.41 1.49,0c0.41,-0.41 0.41,-1.08 0,-1.49L15.5,14zM9.5,14C7.01,14 5,11.99 5,9.5S7.01,5 9.5,5S14,7.01 14,9.5S11.99,14 9.5,14z"
private const val DETAIL_ICON_MORE = "M12,8c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,5c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2zM12,11c-1.1,0 -2,0.9 -2,2s0.9,2 2,2 2,-0.9 2,-2 -0.9,-2 -2,-2z"
private const val DETAIL_ICON_CHEVRON_DOWN = "M7,10l5,5 5,-5"

/** 详情页功能按钮：5 个白图标，各占 1/5 宽，高 40dp（1:1 Android） */
@Composable
private fun DetailActionBtn(paths: List<String>, desc: String, tint: Color = Color.White, onClick: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth(0.2f).height(40.dp).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        DetailStrokeIcon(paths = paths, tint = tint, modifier = Modifier.size(26.dp))
    }
}

/** 海报上的白色圆环按钮（白环+环内毛玻璃+文字图标，2026-10-13 定稿） */
@Composable
private fun PosterCircleBtn(
    paths: List<String>,
    desc: String,
    isStroke: Boolean = false,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    // 文字图标映射（Canvas SVG 在真机上不渲染，改用文字保证显示）
    val iconText = when (desc) {
        "已看" -> "✓"
        "收藏" -> "♥"
        "版本" -> "🎬"
        "音频" -> "🎧"
        "字幕" -> "CC"
        else -> "•"
    }
    val iconSize = when (desc) {
        "字幕" -> 18.sp
        else -> 26.sp
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier.size(62.dp)
                .shadow(4.dp, CircleShape)
                .clip(CircleShape)
                .background(Color(0x26FFFFFF)) // 环内毛玻璃（半透明白）
                .border(2.5.dp, Color.White, CircleShape), // 白色圆环
            contentAlignment = Alignment.Center
        ) {
            Text(iconText, fontSize = iconSize, color = Color.White)
        }
        Spacer(Modifier.height(4.dp))
        Text(desc, fontSize = 12.sp, color = Color.White)
    }
}

/** 详情页毛底单选弹窗（1:1 安卓 setSingleChoiceItems + 毛底样式） */
@Composable
private fun DetailSingleChoiceDialog(
    title: String,
    names: List<String>,
    checkedIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    // checkedIndex=-1 表示"未选择"，不预勾任何一项（旧代码 coerceIn(0..) 会把未选择显示成选中第一项）
    var selected by remember { mutableStateOf(checkedIndex) }
    GlassDialog(onDismiss = onDismiss) {
        Column(Modifier.padding(vertical = 8.dp)) {
                Text(
                    title,
                    fontSize = 17.sp, fontWeight = FontWeight.Bold, color = GomeTheme.DialogText,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(GomeTheme.Divider))
                names.forEachIndexed { idx, name ->
                    Row(
                        Modifier.fillMaxWidth().clickable { selected = idx; onSelect(idx) }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            name, fontSize = 15.sp, color = GomeTheme.DialogText,
                            modifier = Modifier.weight(1f)
                        )
                        if (idx == selected) {
                            Text("✓", fontSize = 18.sp, color = Color(0xFF2F6FED), fontWeight = FontWeight.Bold)
                        }
                    }
                    if (idx < names.size - 1) {
                        Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(1.dp).background(GomeTheme.Divider))
                    }
                }
        }
    }
}

/** 详情页顶部 40dp 白圆按钮（1:1 Android） */
@Composable
private fun DetailTopCircleBtn(pathData: String, desc: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(40.dp)
            .shadow(4.dp, CircleShape)
            .clip(CircleShape)
            .background(Color.White)
            .clickable(onClick = onClick)
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        DetailFillIcon(pathData = pathData, tint = Color(0xFF1A1A1A), modifier = Modifier.fillMaxSize())
    }
}

private fun formatEpDuration(ticks: Long): String {
    if (ticks <= 0) return ""
    val sec = ticks / 10_000_000L
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 集数缩略图卡（1:1 Android item_episode_card：180×100dp 圆角12dp） */
@Composable
private fun EpisodeThumbCard(ep: UiEpisode, isCurrent: Boolean, isSelected: Boolean = false, onClick: () -> Unit) {
    Column(modifier = Modifier.width(180.dp).clickable(onClick = onClick)) {
        Box(
            modifier = Modifier.width(180.dp).height(100.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFE0E0E0))
                .then(
                    if (isSelected) Modifier.border(3.dp, GomeTheme.Accent, RoundedCornerShape(12.dp))
                    else Modifier
                )
        ) {
            EmbyImage(
                url = YambyClient.imageUrl(ep.id, "Primary", 360),
                contentDescription = ep.name,
                modifier = Modifier.fillMaxSize()
            )
            if (ep.played) {
                Box(
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                        .size(24.dp).clip(CircleShape).background(Color(0xFF34C759)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("√", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
            val dur = formatEpDuration(ep.runTicks)
            if (dur.isNotEmpty()) {
                Box(
                    modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xCC000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(dur, color = Color.White, fontSize = 11.sp)
                }
            }
            if (isCurrent) {
                Box(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth().height(4.dp)
                        .background(GomeTheme.Accent)
                )
            }
            // 播放进度条（有进度且未看完时显示）
            val prog = if (ep.runTicks > 0 && ep.playTicks > 0 && !ep.played) {
                (ep.playTicks.toFloat() / ep.runTicks.toFloat()).coerceIn(0f, 1f)
            } else 0f
            if (prog > 0) {
                Box(
                    modifier = Modifier.align(Alignment.BottomStart)
                        .fillMaxWidth(prog).height(4.dp)
                        .background(GomeTheme.Accent)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            ep.name.ifBlank { "第${ep.index}集" },
            fontSize = 13.sp,
            color = GomeTheme.TextPrimary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** 详情页（1:1 Android activity_detail） */
@Composable
fun DetailScreen(
    itemId: String,
    onBack: () -> Unit,
    onPlay: (UiMediaItem, UiEpisode, PlaybackSelection) -> Unit,
    /** 当前正在播的那集（从播放器返回时传入），用于标"当前集" */
    currentEpisodeId: String? = null
) {
    var item by remember(itemId) { mutableStateOf<UiMediaItem?>(null) }
    var epData by remember(itemId) { mutableStateOf<EpisodeData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    var showFullOverview by remember { mutableStateOf(false) }
    var seasonIdx by remember(itemId) { mutableStateOf(0) }
    var seasonEps by remember(itemId) { mutableStateOf<List<UiEpisode>?>(null) }
    var seasonLoading by remember(itemId) { mutableStateOf(false) }
    var showSeasonMenu by remember { mutableStateOf(false) }
    // 5 功能按钮状态（1:1 安卓 DetailActivity）
    var isWatched by remember(itemId) { mutableStateOf(false) }
    var isFav by remember(itemId) { mutableStateOf(false) }
    var selectedMediaSourceId by remember(itemId) { mutableStateOf("") }
    // 音轨/字幕存 Emby 流 Index（播放器按 ff-index 匹配），不再存同类序号
    var selectedAudioIndex by remember(itemId) { mutableStateOf(-1) }
    // 字幕 -2=未选择（走每剧记忆/默认简中），-1=用户选了"关闭字幕"，>=0=Emby 流 Index
    var selectedSubtitleIndex by remember(itemId) { mutableStateOf(-2) }
    var selectedSubtitleExternal by remember(itemId) { mutableStateOf(false) }
    var selectedSubtitleCodec by remember(itemId) { mutableStateOf("") }
    // 这组版本/音轨/字幕选择是在哪一集上选的：播的集与它不一致时整组忽略
    var streamPickTid by remember(itemId) { mutableStateOf("") }
    var versionDialog by remember { mutableStateOf<DetailVersionDialog?>(null) }
    var audioDialog by remember { mutableStateOf<Pair<String, List<DetailAudioOption>>?>(null) }
    var subtitleDialog by remember { mutableStateOf<Pair<String, List<DetailSubOption>>?>(null) }
    var toastMsg by remember { mutableStateOf<String?>(null) }
    val detailScope = rememberCoroutineScope()
    // 渐变主题：详情页背景跟海报主色走
    // 取色按 itemId 直接拼地址，不等详情数据回来；轮播/卡片预取过的主色同步命中，
    // 进门第一帧背景就是对的色，不再先白/灰再变
    val headerUrls = remember(itemId) {
        listOf(
            YambyClient.imageUrl(itemId, "Thumb", 2560),
            YambyClient.imageUrl(itemId, "Backdrop", 2560),
            YambyClient.imageUrl(itemId, "Primary", 2560)
        ).distinct()
    }
    // 详情只有竖版判定：Thumb/Backdrop 判定链无横图（null=未判定，先按横版渲染，
    // 判定出无横图再切竖版版式；判定结果缓存，进过轮播的条目同步命中）
    var headerLandscape by remember(itemId) {
        mutableStateOf(EmbyImageLoader.cachedBannerLandscape(headerUrls.dropLast(1)))
    }
    LaunchedEffect(itemId) {
        if (headerLandscape == null) {
            headerLandscape = EmbyImageLoader.checkBannerLandscape(headerUrls.dropLast(1))
        }
    }
    val cachedHeaderBg = remember(itemId) { EmbyImageLoader.cachedFirstBg(headerUrls, landscapeOnly = true) }
    var headerBg by remember(itemId) { mutableStateOf<Int?>(cachedHeaderBg?.takeIf { it != 0 }) }
    var headerBgDone by remember(itemId) { mutableStateOf(cachedHeaderBg != null) }
    LaunchedEffect(itemId, GomeTheme.gradient) {
        if (GomeTheme.gradient && !headerBgDone) {
            headerBg = EmbyImageLoader.firstBg(headerUrls, landscapeOnly = true)
            headerBgDone = true
        }
    }
    // 相册：剧照（Backdrop 各张）+ 竖版海报，按原宽高横排；
    // 只显示加载成功的，没有的直接不出现；同一张图（内容相同）只显示一次
    var albumBitmaps by remember(itemId) { mutableStateOf<List<Pair<String, ImageBitmap>>>(emptyList()) }
    // 安卓底板模型：PosterDark 纯色层整屏盖在页面灰上，alpha 随真实滚动偏移
    // 在 1200dp 行程内变透；字色按有效底色硬切，页面局部下发。
    val detailListState = rememberLazyListState()
    val detailScrollAlpha = rememberGradientScrollAlpha(detailListState, sizeCacheKey = "detail")
    val detailDarkColor = if (GomeTheme.gradient && headerBgDone) headerBg?.let { Color(it) } else null
    val detailEffectiveBgState = remember(detailDarkColor, detailScrollAlpha) {
        derivedStateOf {
            detailDarkColor?.let { PosterDark.blend(it, detailScrollAlpha.value) } ?: GomeTheme.Bg
        }
    }
    val detailTextColors by remember(detailDarkColor, detailScrollAlpha) {
        derivedStateOf {
            val dark = detailDarkColor
            if (dark == null) GradientTextColors(Color(0xFF1A1A1A), Color(0xFF555555))
            else {
                val a = kotlin.math.round(detailScrollAlpha.value * 64f) / 64f
                PosterDark.textColorsFor(PosterDark.blend(dark, a))
            }
        }
    }
    val detailFadeHeight = if (GomeTheme.gradient) 220.dp else 140.dp
    // 选中的剧集索引（点击选集只选中加框，不进播放器；点播放按钮才进）
    var selectedEpIndex by remember(itemId) { mutableStateOf(0) }
    // 自动选中只做一次：首次进详情页时选中带进度的那集；切季/刷新时不再自动重选，避免覆盖用户选择
    var autoSelected by remember(itemId) { mutableStateOf(false) }
    var manualSelected by remember(itemId) { mutableStateOf(false) }

    LaunchedEffect(itemId, reloadKey) {
        manualSelected = false
        try {
            error = null
            // 先显示缓存，后台只更新观看记录等变化，不重拉整个详情页等
            val cachedEps0 = Repo.getCachedEpisodes(itemId)
            // 先同步季号再显示缓存，避免季 effect 按旧季号刷新选集转圈
            if (cachedEps0 != null) {
                val s0 = cachedEps0.seasons.indexOfFirst { it.id == cachedEps0.currentSeasonId }
                if (s0 >= 0) seasonIdx = s0
            }
            item = Repo.getCachedItem(itemId); epData = cachedEps0
            val cachedItem = item; val cachedEps = epData
            if (cachedItem != null && cachedEps != null) {
                // 有缓存：只更新观看记录，不刷新详情和选集列表
                isWatched = cachedItem.played; isFav = cachedItem.isFavorite
                val updated = try { Repo.updateWatchRecord(itemId, cachedEps) } catch (_: Exception) { cachedEps }
                if (updated != null) {
                    epData = updated
                    val sIdx = updated.seasons.indexOfFirst { it.id == updated.currentSeasonId }
                    if (sIdx >= 0) { seasonIdx = sIdx; seasonEps = null }
                    selectedMediaSourceId = ""; selectedAudioIndex = -1; selectedSubtitleIndex = -2
                    selectedSubtitleExternal = false; selectedSubtitleCodec = ""; streamPickTid = ""
                    return@LaunchedEffect
                }
            }
            // 无缓存才全量取详情、选集
            val dDeferred = async { Repo.itemDetailCached(itemId) }
            val epDeferred = async { Repo.episodes(itemId) }
            val d = dDeferred.await()
            item = d
            // 先显示基本信息
            isWatched = d.played
            isFav = d.isFavorite
            val epResult = epDeferred.await()
            val eps = epResult.episodes
            // episodes 接口已带 playTicks，无需额外 getResumableEpisodes
            epData = epResult
            val sIdx = epResult.seasons.indexOfFirst { it.id == epResult.currentSeasonId }
            if (sIdx >= 0) { seasonIdx = sIdx; seasonEps = null }
            // 1:1 安卓：重置版本/音轨/字幕选择
            selectedMediaSourceId = ""
            selectedAudioIndex = -1
            selectedSubtitleIndex = -2
            selectedSubtitleExternal = false
            selectedSubtitleCodec = ""
            streamPickTid = ""
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "未知错误"
        }
    }

    when {
        error != null -> ErrorBox(error!!, onRetry = { reloadKey++ })
        item == null || epData == null -> LoadingBox()
        else -> {
            val it = item!!
            val eps = seasonEps ?: epData!!.episodes
            val seasons = epData!!.seasons
            // 相册：剧照 + 竖版海报 + 第一集的 Primary，按原宽高横排（像手机端“相册”）
            LaunchedEffect(item, eps) {
                // 相册在页面下方，进详情先让头图/选集/演职完成首帧与纹理上传，
                // 延后 2 秒再串行下 12 张 800 宽剧照，避免切页瞬间与
                // 192MB 级图片缓存叠加打满 GPU 提交（1.0.551 画面冻结）。
                kotlinx.coroutines.delay(2000)
                val series = item
                if (series == null) {
                    albumBitmaps = emptyList()
                } else {
                    val urls = mutableListOf<String>()
                    // 剧照直接按序号取 0..9，不依赖数量（数量可能读不到）
                    for (i in 0 until 10) urls += YambyClient.imageUrl(series.id, "Backdrop", 800, index = i)
                    urls += YambyClient.imageUrl(series.id, "Primary", 800)
                    // 第一集的 Primary 也放进相册
                    eps.firstOrNull()?.let { urls += YambyClient.imageUrl(it.id, "Primary", 800) }
                    val bmps = mutableListOf<Pair<String, ImageBitmap>>()
                    for (u in urls.distinct()) {
                        val bmp = EmbyImageLoader.load(u) ?: continue
                        if (bmps.any { it.second === bmp }) continue
                        bmps += u to bmp
                    }
                    albumBitmaps = bmps
                }
            }
            // 进入详情页时，自动选中当前有进度的那集（没有则第一集）；只做一次
            LaunchedEffect(eps) {
                if (!manualSelected && eps.isNotEmpty()) {
                    autoSelected = true
                    // 有进度且没看完的那集优先（看完的集 playTicks 也是满的，不能选它）；没有则第一集没看的
                    val lastProg = eps.indexOfLast { it.playTicks > 0 }
                    val lastPlayed = eps.indexOfLast { it.played }
                    val idx = when {
                        lastProg >= 0 && eps[lastProg].played && lastProg + 1 < eps.size -> lastProg + 1
                        lastProg >= 0 -> lastProg
                        lastPlayed >= 0 && lastPlayed + 1 < eps.size -> lastPlayed + 1
                        else -> eps.indexOfFirst { !it.played }.takeIf { it >= 0 } ?: 0
                    }
                    selectedEpIndex = idx.coerceIn(0, eps.size - 1)
                    com.muse.gomepc.player.DebugLog.d("UI", "自动选集 idx=$idx 集=${eps.getOrNull(idx)?.index} ticks=${eps.map { it.playTicks }}")
                }
            }
            LaunchedEffect(seasonIdx) {
                val data = epData ?: return@LaunchedEffect
                if (seasons.isEmpty()) return@LaunchedEffect
                val s = seasons.getOrNull(seasonIdx) ?: return@LaunchedEffect
                // 已有这一季的选集就不刷新
                if (s.id == data.currentSeasonId) { seasonEps = null; seasonLoading = false; return@LaunchedEffect }
                seasonLoading = true
                try {
                    seasonEps = Repo.seasonEpisodes(itemId, s.id)
                    // 切季重置选集索引：新季从第 1 集开始选，不沿用旧季的选中位置
                    selectedEpIndex = 0
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    seasonEps = emptyList()
                }
                seasonLoading = false
            }

            androidx.compose.runtime.CompositionLocalProvider(
                LocalGradientTextColors provides detailTextColors
            ) {
            Box(Modifier.fillMaxSize().background(GomeTheme.Bg)) {
                if (detailDarkColor != null) {
                    Box(
                        Modifier.fillMaxSize().drawBehind {
                            drawRect(detailDarkColor.copy(alpha = detailScrollAlpha.value))
                        }
                    )
                }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = detailListState,
                    contentPadding = PaddingValues(bottom = 110.dp)
                ) {
                    // 海报头保持 PC 现状 640dp（James 决定 D4 不动）
                    item(key = "detail-header", contentType = "detail-header") {
                        androidx.compose.foundation.layout.BoxWithConstraints(
                                // 图高宽x9/16 可超过报告高 640dp，溢出部分裁掉，
                                // 否则 zIndex 在内容块之上会压住选集缩略图顶（1.0.549 实机）
                                Modifier.fillMaxWidth().zIndex(1f).clipToBounds().layout { measurable, constraints ->
                                    val posterH = constraints.maxWidth * 9 / 16
                                    val placeable = measurable.measure(constraints.copy(minHeight = posterH, maxHeight = posterH))
                                    layout(constraints.maxWidth, 640.dp.roundToPx()) { placeable.place(0, 0) }
                                }
                            ) {
                                val infoLift = (maxWidth * 9f / 16f - 640.dp).coerceAtLeast(0.dp)
                            Box(
                                Modifier.fillMaxSize().waveBottomOverlay(
                                    color = detailEffectiveBgState,
                                    fadeHeight = detailFadeHeight,
                                    wave = GomeTheme.gradient,
                                    bottomAt = 640.dp
                                )
                            ) {
                            if (it.imageUrl != null && headerLandscape == false) {
                                // 只有竖版：同轮播竖版版式（模糊铺满+竖图同高640硬边），
                                // Primary 2560 原图不降；底部 WaveFade 由外层 Box 统一叠
                                VerticalPosterHero(
                                    url = YambyClient.imageUrl(it.id, "Primary", 2560),
                                    fallbackUrl = it.imageUrl,
                                    fadeColor = detailEffectiveBgState,
                                    fadeHeight = 0.dp,
                                    wave = GomeTheme.gradient
                                )
                            } else if (it.imageUrl != null) {
                                // 头图：横板海报(Thumb) → 剧照(Backdrop) → 竖版海报(Primary)
                                val headerUrls = listOf(
                                    YambyClient.imageUrl(it.id, "Thumb", 2560),
                                    YambyClient.imageUrl(it.id, "Backdrop", 2560),
                                    YambyClient.imageUrl(it.id, "Primary", 2560)
                                ).distinct()
                                EmbyImage(
                                    url = headerUrls.getOrNull(0),
                                    contentDescription = it.name,
                                    modifier = Modifier.fillMaxSize(),
                                    fallbackUrl = headerUrls.getOrNull(1),
                                    fallbackUrls = headerUrls.drop(2),
                                    landscapeOnly = true,
                                    fallback = {
                                        val (c1, c2) = posterColors(it.hue)
                                        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(c1, c2))))
                                    }
                                )
                            } else {
                                val (c1, c2) = posterColors(it.hue)
                                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(c1, c2))))
                            }
                            if (!GomeTheme.gradient) {
                                // 原版底部深色渐变（保证白色文字可读）；与大图一起被底部遮罩渐隐到页面灰。
                                Box(
                                    Modifier.fillMaxSize().background(
                                        Brush.verticalGradient(
                                            0.35f to Color.Transparent,
                                            0.75f to Color(0xD9000000),
                                            1f to Color(0xD9000000)
                                        )
                                    )
                                )
                            }
                            }
                            // 叠加内容：标题 + 5白圆按钮 + 播放/简介行
                            Column(
                                Modifier.align(Alignment.BottomStart)
                                    .padding(start = 20.dp, end = 20.dp, bottom = 20.dp + infoLift)
                            ) {
                                Text(
                                    it.name,
                                    fontSize = 30.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(12.dp))
                                // 5个白色圆按钮（已看/收藏/合集/音频/评论）
                                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                    // 已看：电影管自己，剧集管未看的第一集
                                    PosterCircleBtn(
                                        DETAIL_ICON_CHECK, "已看",
                                        tint = Color.White
                                    ) {
                                        detailScope.launch {
                                            val tid = if (it.type == "Movie") it.id
                                            else eps.firstOrNull { e -> !e.played }?.id ?: eps.firstOrNull()?.id ?: it.id
                                            val prevWatched = isWatched
                                            val prevEpData = epData
                                            isWatched = !isWatched
                                            // 乐观更新本地选集数据（列表里的已看勾同步变）
                                            epData = prevEpData?.copy(
                                                episodes = prevEpData.episodes.map { ep ->
                                                    if (ep.id == tid) ep.copy(played = isWatched) else ep
                                                }
                                            )
                                            try {
                                                // Repo.setPlayed 返回 Boolean（true=服务器 2xx 确认成功），失败直接抛走回滚；
                                                // 成功时 Repo 已失效对应缓存。Emby 组已把 setPlayed 改为返回 Boolean，不再需要读回校验。
                                                if (!Repo.setPlayed(tid, isWatched)) throw Exception("服务器未生效")
                                                toastMsg = if (isWatched) "已标记为看过" else "已取消标记"
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                // 失败回滚：按钮状态 + 选集数据一起还原
                                                isWatched = prevWatched
                                                epData = prevEpData
                                                toastMsg = "标记失败，已回滚"
                                            }
                                        }
                                    }
                                    // 收藏
                                    PosterCircleBtn(
                                        DETAIL_ICON_HEART_PLUS, "收藏",
                                        tint = Color.White
                                    ) {
                                        detailScope.launch {
                                            val prevFav = isFav
                                            isFav = !isFav
                                            try {
                                                // Repo.setFavorite 返回 Boolean（true=服务器 2xx 确认成功），失败直接抛走回滚；
                                                // 成功时 Repo 已失效详情缓存。Emby 组已把 setFavorite 改为返回 Boolean，不再需要读回校验。
                                                if (!Repo.setFavorite(it.id, isFav)) throw Exception("服务器未生效")
                                                toastMsg = if (isFav) "已收藏" else "已取消收藏"
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                isFav = prevFav
                                                toastMsg = "收藏失败，已回滚"
                                            }
                                        }
                                    }
                                    // 合集→版本选择（tid=选中集，电影为电影 id）
                                    PosterCircleBtn(DETAIL_ICON_FILM, "版本", isStroke = true) {
                                        detailScope.launch {
                                            val tid = if (it.type == "Movie") it.id
                                            else eps.getOrNull(selectedEpIndex)?.id ?: eps.firstOrNull()?.id ?: it.id
                                            try {
                                                val json = YambyClient.getPlaybackInfoJson(tid)
                                                val sources = json.optJSONArray("MediaSources")
                                                if (sources == null || sources.length() == 0) {
                                                    toastMsg = "无版本信息"; return@launch
                                                }
                                                val names = mutableListOf<String>()
                                                val ids = mutableListOf<String>()
                                                val sourceNames = mutableListOf<String>()
                                                for (idx in 0 until sources.length()) {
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
                                                    names.add(desc)
                                                    ids.add(src.optString("Id", ""))
                                                    sourceNames.add(name)
                                                }
                                                // 选择归属别的集时整组作废，再读回本集存过的版本画勾
                                                if (streamPickTid.isNotEmpty() && streamPickTid != tid) {
                                                    selectedMediaSourceId = ""; selectedAudioIndex = -1
                                                    selectedSubtitleIndex = -2; selectedSubtitleExternal = false
                                                    selectedSubtitleCodec = ""; streamPickTid = ""
                                                }
                                                if (selectedMediaSourceId.isEmpty()) {
                                                    selectedMediaSourceId = Prefs.pickedSourceId(tid)
                                                    if (selectedMediaSourceId.isNotEmpty()) streamPickTid = tid
                                                }
                                                // 存的版本已失效：清掉，不画假勾，名下音轨/字幕一并清
                                                if (selectedMediaSourceId.isNotEmpty() && selectedMediaSourceId !in ids) {
                                                    selectedMediaSourceId = ""
                                                    Prefs.setPickedSourceId(tid, "")
                                                    selectedAudioIndex = -1; selectedSubtitleIndex = -2
                                                    selectedSubtitleExternal = false; selectedSubtitleCodec = ""
                                                    streamPickTid = ""
                                                }
                                                versionDialog = DetailVersionDialog(tid, names, ids, sourceNames)
                                            } catch (e: Exception) {
                                                if (e is kotlinx.coroutines.CancellationException) throw e
                                                toastMsg = "获取版本失败"
                                            }
                                        }
                                    }
                                    // 音频（tid=选中集；选项存 Emby 流 Index + 语言）
                                    PosterCircleBtn(DETAIL_ICON_HEADPHONES, "音频", isStroke = true) {
                                        detailScope.launch {
                                            val tid = if (it.type == "Movie") it.id
                                            else eps.getOrNull(selectedEpIndex)?.id ?: eps.firstOrNull()?.id ?: it.id
                                            try {
                                                val json = YambyClient.getPlaybackInfoJson(tid)
                                                val sources = json.optJSONArray("MediaSources")
                                                if (sources == null || sources.length() == 0) {
                                                    toastMsg = "无音轨信息"; return@launch
                                                }
                                                if (streamPickTid.isNotEmpty() && streamPickTid != tid) {
                                                    selectedMediaSourceId = ""; selectedAudioIndex = -1
                                                    selectedSubtitleIndex = -2; selectedSubtitleExternal = false
                                                    selectedSubtitleCodec = ""; streamPickTid = ""
                                                }
                                                if (selectedMediaSourceId.isEmpty()) {
                                                    selectedMediaSourceId = Prefs.pickedSourceId(tid)
                                                    if (selectedMediaSourceId.isNotEmpty()) streamPickTid = tid
                                                }
                                                var srcIdx = 0
                                                if (selectedMediaSourceId.isNotEmpty()) {
                                                    var found = false
                                                    for (i in 0 until sources.length()) {
                                                        if (sources.getJSONObject(i).optString("Id") == selectedMediaSourceId) {
                                                            srcIdx = i; found = true; break
                                                        }
                                                    }
                                                    if (!found) {
                                                        selectedMediaSourceId = ""
                                                        Prefs.setPickedSourceId(tid, "")
                                                        selectedAudioIndex = -1; selectedSubtitleIndex = -2
                                                        selectedSubtitleExternal = false; selectedSubtitleCodec = ""
                                                        streamPickTid = ""
                                                    }
                                                }
                                                val streams = sources.getJSONObject(srcIdx).optJSONArray("MediaStreams")
                                                if (streams == null) { toastMsg = "无音轨信息"; return@launch }
                                                val options = mutableListOf<DetailAudioOption>()
                                                for (i in 0 until streams.length()) {
                                                    val st = streams.getJSONObject(i)
                                                    if (st.optString("Type") == "Audio") {
                                                        var label = st.optString("DisplayTitle", "")
                                                        if (label.isEmpty()) {
                                                            val lang = st.optString("Language", "")
                                                            val codec = st.optString("Codec", "")
                                                            label = listOf(lang, codec).filter { x -> x.isNotEmpty() }.joinToString(" ")
                                                        }
                                                        if (label.isEmpty()) label = "音轨 ${options.size + 1}"
                                                        options.add(
                                                            DetailAudioOption(
                                                                index = st.optInt("Index", -1),
                                                                label = label,
                                                                lang = st.optString("Language", "")
                                                            )
                                                        )
                                                    }
                                                }
                                                if (options.isEmpty()) { toastMsg = "无音轨信息"; return@launch }
                                                // 存的音轨 Index 已不在列表：清掉，不画假勾
                                                if (selectedAudioIndex >= 0 && options.none { o -> o.index == selectedAudioIndex }) {
                                                    selectedAudioIndex = -1
                                                }
                                                audioDialog = tid to options
                                            } catch (e: Exception) {
                                                if (e is kotlinx.coroutines.CancellationException) throw e
                                                toastMsg = "获取音轨失败"
                                            }
                                        }
                                    }
                                    // 评论→字幕选择（tid=选中集；读 IsExternal/Codec 标外挂）
                                    PosterCircleBtn(DETAIL_ICON_SUBTITLE_CC, "字幕", isStroke = true) {
                                        detailScope.launch {
                                            val tid = if (it.type == "Movie") it.id
                                            else eps.getOrNull(selectedEpIndex)?.id ?: eps.firstOrNull()?.id ?: it.id
                                            try {
                                                val json = YambyClient.getPlaybackInfoJson(tid)
                                                val sources = json.optJSONArray("MediaSources")
                                                if (sources == null || sources.length() == 0) {
                                                    toastMsg = "无字幕信息"; return@launch
                                                }
                                                if (streamPickTid.isNotEmpty() && streamPickTid != tid) {
                                                    selectedMediaSourceId = ""; selectedAudioIndex = -1
                                                    selectedSubtitleIndex = -2; selectedSubtitleExternal = false
                                                    selectedSubtitleCodec = ""; streamPickTid = ""
                                                }
                                                if (selectedMediaSourceId.isEmpty()) {
                                                    selectedMediaSourceId = Prefs.pickedSourceId(tid)
                                                    if (selectedMediaSourceId.isNotEmpty()) streamPickTid = tid
                                                }
                                                var srcIdx = 0
                                                if (selectedMediaSourceId.isNotEmpty()) {
                                                    var found = false
                                                    for (i in 0 until sources.length()) {
                                                        if (sources.getJSONObject(i).optString("Id") == selectedMediaSourceId) {
                                                            srcIdx = i; found = true; break
                                                        }
                                                    }
                                                    if (!found) {
                                                        selectedMediaSourceId = ""
                                                        Prefs.setPickedSourceId(tid, "")
                                                        selectedAudioIndex = -1; selectedSubtitleIndex = -2
                                                        selectedSubtitleExternal = false; selectedSubtitleCodec = ""
                                                        streamPickTid = ""
                                                    }
                                                }
                                                val streams = sources.getJSONObject(srcIdx).optJSONArray("MediaStreams")
                                                if (streams == null) { toastMsg = "无字幕信息"; return@launch }
                                                val options = mutableListOf(DetailSubOption(-1, "关闭字幕", false))
                                                for (i in 0 until streams.length()) {
                                                    val st = streams.getJSONObject(i)
                                                    if (st.optString("Type") == "Subtitle") {
                                                        var label = st.optString("DisplayTitle", "")
                                                        if (label.isEmpty()) {
                                                            val lang = st.optString("Language", "")
                                                            label = lang.ifEmpty { "字幕 ${options.size}" }
                                                        }
                                                        val isExternal = st.optBoolean("IsExternal", false)
                                                        val codec = st.optString("Codec", "").lowercase()
                                                        val marks = mutableListOf<String>()
                                                        if (isExternal) marks.add("外挂")
                                                        else if (codec in setOf("pgs", "dvdsub", "dvbsub")) marks.add("图片字幕")
                                                        if (st.optBoolean("IsForced", false)) marks.add("强制")
                                                        if (st.optBoolean("IsDefault", false)) marks.add("默认")
                                                        if (marks.isNotEmpty()) label += "（" + marks.joinToString("·") + "）"
                                                        options.add(
                                                            DetailSubOption(
                                                                index = st.optInt("Index", -1),
                                                                label = label,
                                                                external = isExternal,
                                                                codec = codec
                                                            )
                                                        )
                                                    }
                                                }
                                                if (options.size <= 1) { toastMsg = "无字幕信息"; return@launch }
                                                // 存的字幕 Index 已不在列表：清掉，不画假勾
                                                if (selectedSubtitleIndex >= 0 && options.none { o -> o.index == selectedSubtitleIndex }) {
                                                    selectedSubtitleIndex = -2
                                                    selectedSubtitleExternal = false
                                                    selectedSubtitleCodec = ""
                                                }
                                                subtitleDialog = tid to options
                                            } catch (e: Exception) {
                                                if (e is kotlinx.coroutines.CancellationException) throw e
                                                toastMsg = "获取字幕失败"
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(14.dp))
                                // 播放按钮 + 类型/简介
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(
                                            modifier = Modifier.width(200.dp).height(52.dp)
                                                .shadow(4.dp, RoundedCornerShape(26.dp))
                                                .clip(RoundedCornerShape(26.dp))
                                                .background(Color.White)
                                                .clickable {
                                                    // 播选中的那集，带上版本/音轨/字幕选择
                                                    val target = eps.getOrNull(selectedEpIndex)
                                                        ?: eps.firstOrNull() ?: return@clickable
                                                    val curItem = item ?: return@clickable
                                                    // 选择归属别的集时整组忽略（版本 id/流 Index 套到别的集必指错）
                                                    val pickValid = streamPickTid.isEmpty() || streamPickTid == target.id
                                                    onPlay(
                                                        curItem,
                                                        target,
                                                        if (pickValid) PlaybackSelection(
                                                            mediaSourceId = selectedMediaSourceId,
                                                            audioIndex = selectedAudioIndex,
                                                            subtitleIndex = selectedSubtitleIndex,
                                                            subtitleExternal = selectedSubtitleExternal,
                                                            subtitleExternalIndex = if (selectedSubtitleExternal) selectedSubtitleIndex else -1,
                                                            subtitleExternalCodec = if (selectedSubtitleExternal) selectedSubtitleCodec else ""
                                                        ) else PlaybackSelection()
                                                    )
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            // 用选中的那集来显示按钮进度
                                            val progEp = eps.getOrNull(selectedEpIndex)
                                            val p = if (progEp != null && progEp.runTicks > 0 && progEp.playTicks > 0) {
                                                (progEp.playTicks.toFloat() / progEp.runTicks.toFloat()).coerceIn(0f, 1f)
                                            } else it.progress
                                            if (p != null && p > 0f) {
                                                Box(
                                                    modifier = Modifier.fillMaxWidth(p.coerceIn(0f, 1f))
                                                        .fillMaxHeight()
                                                        .align(Alignment.CenterStart)
                                                        .background(Color(0xFF34C759).copy(alpha = 0.25f))
                                                )
                                            }
                                            Text(
                                                if (p != null && p > 0f) "继续播放" else "▶ 播放",
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Bold,
                                                // 播放按钮白底黑字，不跟主题文字走
                                                color = Color(0xFF1A1A1A)
                                            )
                                        }
                                        // 播放按钮下方显示将要播放的是第几集
                                        val selEp = eps.getOrNull(selectedEpIndex)
                                        if (selEp != null && eps.size > 1) {
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                "第${selEp.index}集",
                                                fontSize = 12.sp,
                                                color = Color(0xE6FFFFFF)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(16.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            listOfNotNull(
                                                it.genres.joinToString(" · ").takeIf { s -> s.isNotEmpty() },
                                                it.year.takeIf { s -> s.isNotEmpty() },
                                                it.rating?.let { r -> "★$r" }
                                            ).joinToString(" · "),
                                            fontSize = 13.sp,
                                            color = Color(0xE6FFFFFF),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (it.overview.isNotEmpty()) {
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                it.overview,
                                                fontSize = 13.sp,
                                                color = Color(0xB3FFFFFF),
                                                lineHeight = 18.sp,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.clickable { showFullOverview = true }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 内容块（安卓详情优化挂法）：负边距重叠大图底部，背景顶部 WaveFade 窗口、
                    // 以下同色纯色延续到选集/演员/相册底下，无上下交接分割线。
                    item(key = "detail-content", contentType = "detail-content") {
                        WaveFadeContentBox(
                            color = detailEffectiveBgState,
                            fadeHeight = detailFadeHeight,
                            wave = GomeTheme.gradient,
                            modifier = Modifier.negativeTopMargin(detailFadeHeight)
                        ) {
                        Column(Modifier.padding(top = detailFadeHeight)) {
                    // 季选择行
                        if (seasons.size > 1) {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(start = 20.dp, end = 12.dp, top = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        seasons.getOrNull(seasonIdx)?.name ?: "",
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = GomeTheme.TextPrimary,
                                        modifier = Modifier.clickable { showSeasonMenu = true }
                                    )
                                    DetailStrokeIcon(
                                        paths = listOf(DETAIL_ICON_CHEVRON_DOWN),
                                        tint = GomeTheme.TextPrimary,
                                        modifier = Modifier.size(20.dp)
                                            .padding(start = 4.dp)
                                            .clickable { showSeasonMenu = true }
                                    )
                                    Spacer(Modifier.weight(1f))
                                    Text("←", fontSize = 16.sp, color = GomeTheme.TextSecondary,
                                        modifier = Modifier.clickable { if (seasonIdx > 0) seasonIdx-- }.padding(8.dp))
                                    Text("→", fontSize = 16.sp, color = GomeTheme.TextSecondary,
                                        modifier = Modifier.clickable { if (seasonIdx < seasons.size - 1) seasonIdx++ }.padding(8.dp))
                                    Text("更多", fontSize = 14.sp, color = GomeTheme.TextSecondary,
                                        modifier = Modifier.clickable { showSeasonMenu = true }.padding(8.dp))
                                }
                                androidx.compose.material3.DropdownMenu(
                                    expanded = showSeasonMenu,
                                    onDismissRequest = { showSeasonMenu = false }
                                ) {
                                    seasons.forEachIndexed { idx, s ->
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text(s.name) },
                                            onClick = { seasonIdx = idx; showSeasonMenu = false }
                                        )
                                    }
                                }
                            }
                        }
                    // 集数横滑缩略图
                        if (seasonLoading) {
                            Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = GomeTheme.Accent)
                            }
                        } else if (eps.isNotEmpty()) {
                            ArrowScrollRow(
                                itemCount = eps.size,
                                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                initialCenterIndex = selectedEpIndex,
                                centerIndex = selectedEpIndex
                            ) { idx ->
                                val ep = eps[idx]
                                EpisodeThumbCard(
                                    ep = ep,
                                    // "当前集"用外部传入的 currentEpisodeId 判断，不要用 playTicks>0 猜
                                    // （有进度 ≠ 正在播，之前几乎所有有进度的集都显示"当前"蓝条）
                                    isCurrent = currentEpisodeId != null && ep.id == currentEpisodeId,
                                    isSelected = idx == selectedEpIndex,
                                    onClick = {
                                        // 点击选集只选中加框，不进播放器
                                        manualSelected = true
                                        selectedEpIndex = idx
                                    }
                                )
                            }
                        }
                    // 演职人员
                        if (it.people.isNotEmpty()) {
                            Text(
                                "演职人员",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = GomeTheme.TextPrimary,
                                modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp)
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                items(it.people.distinctBy { person -> person.id }, key = { person -> person.id }) { person ->
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.width(64.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier.size(60.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFFE0E0E0))
                                        ) {
                                            EmbyImage(
                                                url = YambyClient.imageUrl(person.id, "Primary", 200),
                                                contentDescription = person.name,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        }
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            person.name,
                                            fontSize = 11.sp,
                                            color = GomeTheme.TextPrimary,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }
                    // 相册：剧照 + 竖版海报，按原宽高横排（像手机端“相册”）
                        if (albumBitmaps.isNotEmpty()) {
                            Text(
                                "相册",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = GomeTheme.TextPrimary,
                                modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 8.dp)
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                items(albumBitmaps, key = { (url, _) -> url }) { (_, bmp) ->
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = null,
                                        modifier = Modifier.height(180.dp)
                                            .aspectRatio(bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat())
                                            .clip(RoundedCornerShape(8.dp)),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(Modifier.height(24.dp))
                        }
                        }
                        }
                    }
                }
                // 顶部按钮已统一为透明悬浮标题栏（Main.GomeApp 叠加）：返回走标题栏返回箭头
                // 简介全文弹窗
                if (showFullOverview) {
                    GlassDialog(onDismiss = { showFullOverview = false }) {
                            Text(
                                it.overview,
                                fontSize = 14.sp,
                                color = GomeTheme.DialogText,
                                lineHeight = 20.sp,
                                modifier = Modifier.padding(20.dp)
                            )
                    }
                }
                // 版本选择弹窗（1:1 安卓 showVersionDialog：双写 picked id/名，换版本清音轨字幕）
                versionDialog?.let { dlg ->
                    val checked = dlg.ids.indexOf(selectedMediaSourceId)
                    DetailSingleChoiceDialog(
                        title = "选择版本", names = dlg.names, checkedIndex = checked,
                        onSelect = { which ->
                            selectedMediaSourceId = dlg.ids[which]
                            Prefs.setPickedSourceId(dlg.tid, dlg.ids[which])
                            Prefs.setPickedSourceName(itemId, dlg.sourceNames[which])
                            streamPickTid = dlg.tid
                            selectedAudioIndex = -1
                            selectedSubtitleIndex = -2
                            selectedSubtitleExternal = false
                            selectedSubtitleCodec = ""
                            toastMsg = "已选: ${dlg.names[which]}"
                            versionDialog = null
                        },
                        onDismiss = { versionDialog = null }
                    )
                }
                // 音轨选择弹窗（传 Emby 流 Index；选时存语言偏好，播放器命中后补身份）
                audioDialog?.let { (tid, options) ->
                    val checked = options.indexOfFirst { it.index == selectedAudioIndex }
                    DetailSingleChoiceDialog(
                        title = "选择音轨", names = options.map { it.label }, checkedIndex = checked,
                        onSelect = { which ->
                            selectedAudioIndex = options[which].index
                            streamPickTid = tid
                            if (options[which].lang.isNotEmpty()) {
                                Prefs.setAudioLangForSeries(itemId, options[which].lang)
                            }
                            toastMsg = "已选: ${options[which].label}"
                            audioDialog = null
                        },
                        onDismiss = { audioDialog = null }
                    )
                }
                // 字幕选择弹窗（传 Emby 流 Index；外挂带 external/codec 三字段）
                subtitleDialog?.let { (tid, options) ->
                    val checked = when (selectedSubtitleIndex) {
                        -2 -> -1
                        else -> options.indexOfFirst { it.index == selectedSubtitleIndex }
                    }
                    DetailSingleChoiceDialog(
                        title = "选择字幕", names = options.map { it.label }, checkedIndex = checked,
                        onSelect = { which ->
                            selectedSubtitleIndex = options[which].index
                            selectedSubtitleExternal = options[which].external
                            selectedSubtitleCodec = options[which].codec
                            streamPickTid = tid
                            toastMsg = "已选: ${options[which].label}"
                            subtitleDialog = null
                        },
                        onDismiss = { subtitleDialog = null }
                    )
                }
                // 轻提示（替代安卓 Toast）
                toastMsg?.let { msg ->
                    LaunchedEffect(msg) {
                        kotlinx.coroutines.delay(1500)
                        toastMsg = null
                    }
                    Box(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = 130.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xCC000000))
                            .padding(horizontal = 20.dp, vertical = 10.dp)
                    ) {
                        Text(msg, fontSize = 14.sp, color = Color.White)
                    }
                }
            }
            }
        }
    }
}
// force push
