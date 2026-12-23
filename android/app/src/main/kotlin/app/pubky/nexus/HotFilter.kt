@file:UseSerializers(StrictLongSerializer::class)

package app.pubky.nexus

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** The `timeframe` hot tags and active users are asked for (iOS `HotTimeframe`). Titles are UI copy, in the drawer. */
enum class HotTimeframe(val wire: String) {
    TODAY("today"),
    THIS_WEEK("this_week"),
    THIS_MONTH("this_month"),
    ALL_TIME("all_time"),
}

/** What Hot shows (iOS `HotFilter`). */
data class HotFilter(
    val reach: FeedReach = FeedReach.ALL,
    val timeframe: HotTimeframe = HotTimeframe.THIS_MONTH,
) {
    /** This filter's part of the cache keys: iOS `cacheKeyComponent`, character for character. */
    val cacheKeyComponent: String get() = "${reach.rawValue}:${timeframe.wire}"

    /** The trending posts: the most engaged with in the reach. As on iOS, Nexus's popular stream takes no timeframe. */
    val postsFilter: FeedFilter
        get() = FeedFilter(reach = if (reach == FeedReach.ME) FeedReach.ALL else reach, sort = FeedSort.POPULARITY)

    companion object {
        /** The reaches Hot offers, in iOS's order. */
        val REACHES: List<FeedReach> = listOf(FeedReach.ALL, FeedReach.NETWORK, FeedReach.FOLLOWING, FeedReach.FRIENDS)
    }
}

/** A tag of `v1/tags/hot`: iOS `NexusHotTag`. */
@Serializable
data class NexusHotTag(
    val label: String,
    /** Some of the people who applied it. */
    @SerialName("taggers_id") val taggersId: List<String>,
    /** How many posts carry it in the timeframe. */
    @SerialName("tagged_count") val taggedCount: Long,
    @SerialName("taggers_count") val taggersCount: Long,
) {
    override fun toString(): String = "NexusHotTag(<redacted>)"
}

/** The `reach` of hot tags and active users (iOS `hotReachParameter`); null, for everyone, is not sent. */
internal val FeedReach.hotReach: String?
    get() = when (this) {
        FeedReach.NETWORK, FeedReach.FOLLOWING, FeedReach.FRIENDS -> source.wire
        FeedReach.ME, FeedReach.ALL -> null
    }
