package com.muse.gomepc.ui

import com.muse.gomepc.emby.YambyClient
import java.util.Locale

/**
 * UI 统一模型：屏蔽 MockItem 与 YambyClient.Item 的差异。
 * 真实模式用 imageUrl 加载海报；演示模式用 hue 占位渐变。
 */

/** 媒体库 */
data class UiLibrary(
    val id: String,
    val name: String,
    val hue: Float = 210f
)

/** 演职人员 */
data class UiPerson(
    val id: String,
    val name: String,
    val role: String
)

/** 媒体条目（电影/剧集） */
data class UiMediaItem(
    val id: String,
    val name: String,
    val year: String,
    val rating: String?,
    val overview: String,
    val libName: String,
    /** 真实海报 URL（演示模式为 null，走占位渐变） */
    val imageUrl: String?,
    /** 背景大图 URL（轮播横幅用，无则 null 回退到 imageUrl） */
    val backdropUrl: String? = null,
    /** 横板海报 URL（Emby Thumb，轮播/详情头图优先用，无则回退 Backdrop→Primary） */
    val thumbUrl: String? = null,
    /** 竖版大图 URL（Primary 1280，轮播无横图兜底用；卡片 imageUrl 400 不够高） */
    val primaryLargeUrl: String? = null,
    val hue: Float = 210f,
    /** 继续观看进度 0..1（无则 null） */
    val progress: Float? = null,
    /** 继续观看徽章文案（如"剩余：22分47秒"，无则 null） */
    val badge: String? = null,
    /** 副标题（如剧集的"第1集"，无则空） */
    val subtitle: String = "",
    /** 集数（剧集显示右上角徽章，0 则不显示） */
    val episodeCount: Int = 0,
    /** 是否已收藏（显示左上角红心） */
    val isFavorite: Boolean = false,
    /** 类型（Movie/Series/Episode，对齐 YambyClient.Item.type） */
    val type: String = "",
    /** 是否已看（电影管自己） */
    val played: Boolean = false,
    /** 类型（如 ["剧情", "爱情"]） */
    val genres: List<String> = emptyList(),
    /** 演职人员 */
    val people: List<UiPerson> = emptyList(),
    /** 所属剧集 ID（Episode 类型时为剧的 ID，用于详情页导航） */
    val seriesId: String = "",
    /** 剧照张数（Emby BackdropImageTags 数量，相册用） */
    val backdropCount: Int = 0
)

/** 选集 */
data class UiEpisode(
    val id: String,
    val index: Int,
    val name: String,
    val width: Int = 0,
    val height: Int = 0,
    val runTicks: Long = 0L,
    val sizeBytes: Long = 0L,
    val played: Boolean = false,
    /** 上次播放位置（ticks，Emby UserData.PlaybackPositionTicks），用于断点续播 */
    val playTicks: Long = 0L
)

/** YambyClient.Item → UiMediaItem */
fun YambyClient.Item.toUi(libName: String = ""): UiMediaItem {
    val progress = if (runTicks > 0 && playTicks > 0) {
        (playTicks.toFloat() / runTicks.toFloat()).coerceIn(0f, 1f)
    } else null
    // 剧集单集通常没有自己的 Primary 海报，用剧的海报（修复继续观看占位图 bug）
    val posterId = if (type == "Episode" && seriesId.isNotEmpty()) seriesId else id
    val badge = if (progress != null && remainingTicks > 0) {
        YambyClient.remainingLabel(remainingTicks)
    } else null
    val isEp = type == "Episode"
    return UiMediaItem(
        id = id,
        // 剧集单集保留自己的集名（不要用系列名覆盖）；名字为空时才回退系列名
        name = name.ifEmpty { seriesName },
        year = if (year > 0) year.toString() else "",
        rating = if (communityRating > 0) String.format(Locale.US, "%.1f", communityRating) else null,
        overview = overview,
        libName = libName,
        imageUrl = YambyClient.imageUrl(posterId, "Primary", 400),
        primaryLargeUrl = YambyClient.imageUrl(posterId, "Primary", 1280),
        // 背景大图用剧的 Backdrop（单集自己通常没有 Backdrop）
        // 已知服务器没这张图（ImageTags 里没有）就不构造 URL，免得判定/展示逐个试 404；
        // 单集的图在剧身上、自己的 ImageTags 不作数，不拦
        backdropUrl = if (!isEp && hasBackdrop == false) null
            else YambyClient.imageUrl(posterId, "Backdrop", 1920),
        // 横板海报用剧的 Thumb（单集自己通常没有 Thumb）
        thumbUrl = if (!isEp && hasThumb == false) null
            else YambyClient.imageUrl(posterId, "Thumb", 1920),
        progress = progress,
        badge = badge,
        subtitle = if (isEp) epLabel() else "",
        episodeCount = episodeCount,
        isFavorite = isFavorite,
        type = type,
        played = played,
        genres = genres,
        people = people.map { UiPerson(it.id, it.name, it.role) },
        seriesId = seriesId,
        backdropCount = backdropCount
    )
}

/** YambyClient.Library → UiLibrary */
fun YambyClient.Library.toUi(): UiLibrary {
    // 按类型给个固定色相（演示占位用，真实模式有海报时不用）
    val hue = when (type.lowercase()) {
        "movies" -> 210f
        "tvshows" -> 150f
        "music" -> 280f
        else -> 190f
    }
    return UiLibrary(id, name, hue)
}

/** MockItem → UiMediaItem（演示模式） */
fun MockItem.toUi(): UiMediaItem = UiMediaItem(
    id = id,
    name = name,
    year = year,
    rating = rating,
    overview = overview,
    libName = libName,
    imageUrl = null,
    hue = hue,
    progress = progress
)

/** MockEpisode → UiEpisode（演示模式） */
fun MockEpisode.toUi(itemId: String): UiEpisode = UiEpisode(
    id = "$itemId-ep$index",
    index = index,
    name = name
)
