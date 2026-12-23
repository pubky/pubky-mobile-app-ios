package app.pubky.debug

import app.pubky.nexus.HotTimeframe
import app.pubky.nexus.NexusHotTag
import java.util.Locale

/**
 * What the synthetic Nexus calls hot, by reach (`wot`, `following`, `friends`, null for everyone) and timeframe, all of it invented: the
 * wider the reach and the longer the timeframe, the more. For everyone there are more tags than Nexus gives at once and more people than
 * Hot asks for; among friends there is nothing today. The first tags are those of the feed's posts. No timeframe has a tag's count
 * of another, so a list says which one it is of.
 */
object SyntheticHot {
    val LABELS = listOf("synthetic", "fixtures", "long-read", "pubky", "links", "quote", "bitcoin") +
        (8..45).map { String.format(Locale.ROOT, "$TOPIC%02d", it) }

    /** The start of the labels no post of the feed carries: searched for, every post does. */
    const val TOPIC = "topic-"

    /** Those who apply them, the most of them first on every tag. */
    val TAGGERS = listOf(SyntheticNexus.ADA, SyntheticNexus.BO, SyntheticNexus.CY)

    /** Most used first. */
    fun tags(reach: String?, timeframe: HotTimeframe): List<NexusHotTag> {
        val size = when (reach) {
            null -> LABELS.size
            "wot" -> 12
            "following" -> 5
            else -> if (timeframe == HotTimeframe.TODAY) 0 else 2
        }
        return LABELS.take(size).mapIndexed { index, label ->
            val taggers = maxOf(1, 9 - index * 2)
            NexusHotTag(
                label = label,
                taggersId = TAGGERS.take(taggers).map { it.id },
                taggedCount = (LABELS.size - index) * 10L + timeframe.ordinal,
                taggersCount = taggers.toLong(),
            )
        }
    }

    /** Most active first; [SyntheticNexus.GIL]'s picture is blurred, and [SyntheticNexus.MO] is muted. */
    fun people(reach: String?, timeframe: HotTimeframe): List<SyntheticNexus.Author> {
        val everyone = SyntheticNexus.PEOPLE - SyntheticNexus.VIEWER
        val within = when (reach) {
            null -> everyone
            "wot" -> everyone.take(5)
            "following" -> listOf(SyntheticNexus.ADA, SyntheticNexus.BO)
            else -> if (timeframe == HotTimeframe.TODAY) emptyList() else listOf(SyntheticNexus.ADA)
        }
        // Another order for another timeframe.
        return if (within.isEmpty()) within else within.drop(timeframe.ordinal % within.size) + within.take(timeframe.ordinal % within.size)
    }

    fun timeframe(wire: String?): HotTimeframe = HotTimeframe.entries.first { it.wire == wire }
}
