package eu.kanade.tachiyomi.extension.zh.lizimh

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal class ComicDto(
    val id: Long,
    val name: String,
    private val alias: String?,
    private val author: String?,
    private val tags: String?,
    private val content: String?,
    @SerialName("picY")
    private val coverPortrait: String?,
    @SerialName("picX")
    private val coverLandscape: String?,
    private val isend: Int?,
    private val hits: Long?,
    private val score: Double?,
    private val nums: Int?,
    @SerialName("class")
    private val classId: Int?,
) {
    internal fun toSManga(resolveImage: (String) -> String): SManga = buildSManga(
        id = id,
        name = name,
        alias = alias,
        author = author,
        tags = tags,
        content = content,
        cover = coverPortrait?.takeIf(String::isNotBlank) ?: coverLandscape,
        isend = isend,
        hits = hits,
        score = score,
        classId = classId,
        resolveImage = resolveImage,
    )
}

@Serializable
internal class DetailDto(
    val id: Long,
    val name: String,
    private val alias: String?,
    private val author: String?,
    private val tags: String?,
    private val content: String?,
    @SerialName("picY")
    private val coverPortrait: String?,
    @SerialName("picX")
    private val coverLandscape: String?,
    private val isend: Int?,
    private val hits: Long?,
    private val score: Double?,
    private val nums: Int?,
    @SerialName("class")
    private val classId: Int?,
    val chapters: List<ChapterDto> = emptyList(),
) {
    internal fun toSManga(resolveImage: (String) -> String): SManga = buildSManga(
        id = id,
        name = name,
        alias = alias,
        author = author,
        tags = tags,
        content = content,
        cover = coverPortrait?.takeIf(String::isNotBlank) ?: coverLandscape,
        isend = isend,
        hits = hits,
        score = score,
        classId = classId,
        resolveImage = resolveImage,
    )
}

private fun buildSManga(
    id: Long,
    name: String,
    alias: String?,
    author: String?,
    tags: String?,
    content: String?,
    cover: String?,
    isend: Int?,
    hits: Long?,
    score: Double?,
    classId: Int?,
    resolveImage: (String) -> String,
): SManga = SManga(
    url = id.toString(),
    title = name,
    altTitles = alias.splitList(),
    thumbnailUrl = cover?.let(resolveImage),
    author = author?.takeIf(String::isNotBlank),
    status = when (isend) {
        2 -> SManga.Status.COMPLETED
        1 -> SManga.Status.ONGOING
        else -> SManga.Status.UNKNOWN
    },
    description = content?.takeIf(String::isNotBlank),
    genres = tags.splitList() + listOfNotNull(CLASS_NAMES[classId]),
    rating = SManga.Rating.of(score, 10.0),
    stats = SManga.Stats(views = hits),
)

@Serializable
internal class ChapterDto(
    val id: Long,
    val name: String,
    private val type: Int?,
    private val cover: String?,
    private val order: Int = 0,
    @SerialName("created_at")
    private val createdAt: JsonElement?,
) {
    internal fun toSChapter(parseDate: (JsonElement?) -> Long): SChapter {
        val chapterOrder = order.takeIf { it > 0 } ?: ORDER_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return SChapter(
            url = id.toString(),
            name = name,
            number = if (type == 1 && chapterOrder > 0) chapterOrder.toDouble() else Double.NaN,
            dateUpload = parseDate(createdAt),
            memo = buildJsonObject {
                put("cover", cover.orEmpty())
                put("order", chapterOrder)
            },
        )
    }
}

@Serializable
internal class RankData(
    @SerialName("rank_list")
    val groups: List<RankGroup> = emptyList(),
)

@Serializable
internal class RankGroup(
    val name: String?,
    @SerialName("comic_list")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class CategoryData(
    @SerialName("category_list")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class SearchData(
    @SerialName("search_full")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class ChapterPagesDto(
    val pics: List<String> = emptyList(),
)

@Serializable
internal class AdProgressDto(
    @SerialName("completed_count")
    val completedCount: Int = 0,
    @SerialName("cooldown_until")
    val cooldownUntil: Long = 0,
    @SerialName("daily_limit")
    val dailyLimit: Int = 0,
    @SerialName("remaining_count")
    val remainingCount: Int = 0,
    @SerialName("remaining_seconds")
    val remainingSeconds: Long = 0,
)

@Serializable
internal class LoginData(
    val token: String?,
)

@Serializable
internal class LoginRequest(
    val email: String,
    val pwd: String,
)

private fun String?.splitList(): List<String> = this?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    .orEmpty()

private val ORDER_REGEX = Regex("""第\s*(\d+)\s*[话話卷]""")

internal val CLASS_NAMES = mapOf(
    1 to "国漫",
    2 to "日漫",
    3 to "韩漫",
    4 to "美漫",
    5 to "精选推荐",
)
