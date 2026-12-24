package app.pubky

import app.pubky.compose.Composers
import app.pubky.compose.OwnPosts
import app.pubky.feeds.SavedFeeds
import app.pubky.moderation.Protections
import app.pubky.nexus.NexusReader
import app.pubky.notifications.Notifications
import app.pubky.onboarding.Arrival
import app.pubky.pictures.Pictures
import app.pubky.preferences.ViewerPreferences
import app.pubky.search.RecentSearchStore
import app.pubky.search.RecentSearches
import app.pubky.session.SessionLogin
import java.util.UUID

/** What the shell shows posts from: the reads of one viewer, what is blurred and hidden for them, and the pictures. */
class Feed(
    val reader: NexusReader,
    val protections: Protections,
    val pictures: Pictures?,
    /** The login it belongs to. The default is of a made-up viewer, who has none: a real one's epoch is never 0. */
    login: SessionLogin = SessionLogin(reader.viewer, epoch = 0),
    /** Null where nothing can be written. */
    composers: Composers.Factory? = null,
    /** Where searches are remembered; null remembers them in this feed only. */
    recentSearches: RecentSearchStore? = null,
    /** What the viewer sets and whom they mute, where they can change it. */
    val preferences: ViewerPreferences? = null,
    /** Null where the viewer's notifications are not shown. */
    notifications: Notifications.Factory? = null,
    /** Null where the viewer's saved feeds cannot be read. */
    savedFeeds: SavedFeeds.Factory? = null,
) {
    /** What the viewer did in this login that Nexus does not know yet. */
    val ownPosts = OwnPosts(reader, login)

    /** Its composer; null for a feed that is only read, as the benchmark build's. */
    val composers: Composers? = composers?.composers(reader, ownPosts, login)

    /** What its viewer searched for. */
    val recentSearches: RecentSearches = recentSearches?.of(reader.viewer) ?: RecentSearches()

    /** What others did that concerns its viewer, for the badge and the list. */
    val notifications: Notifications? = notifications?.notifications(reader, login)

    /** The tabs of its viewer's Home. */
    val savedFeeds: SavedFeeds? = savedFeeds?.savedFeeds(reader, login)

    /** How its Home opens, which the onboarding sets. */
    val arrival = Arrival()

    /** No two feeds share it, in this process or another. */
    val id: String = UUID.randomUUID().toString()
}
