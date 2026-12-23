package app.pubky.preferences

import app.pubky.compose.built
import app.pubky.compose.deleteIfThere
import app.pubky.compose.write
import app.pubky.rustadapter.SocialObjects
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin

/**
 * Writes the viewer's settings and mutes to their homeserver: the writing half of iOS `PreferencesSyncService`. Each call is pinned
 * to one login, sends nothing once that has ended, and fails with a [app.pubky.compose.WriteException].
 */
class ViewerPreferencesWriter(private val holder: SessionHolder, private val objects: SocialObjects) {
    /** Replaces the whole private v1 file, whichever file the settings were read from. */
    suspend fun saveSettings(login: SessionLogin, settings: ViewerSettings) {
        holder.write(login) { it.putText(settingsUrl(login.owner), settings.encode()) }
    }

    /** One file per person, so sending it again after a lost answer changes nothing but its time. */
    suspend fun mute(login: SessionLogin, pubky: String) {
        val mute = built { objects.createMute(login.owner, pubky) }
        holder.write(login) { it.putText(mute.url, mute.json) }
    }

    /** Both files a mute can be in, the 0.x one first. What is already gone counts as deleted. */
    suspend fun unmute(login: SessionLogin, pubky: String) {
        for (url in built { objects.muteDeletion(login.owner, pubky) }) holder.write(login) { it.deleteIfThere(url) }
    }
}

/** Where a signed-in client keeps [pubky]'s settings. */
internal fun settingsUrl(pubky: String) = "pubky://$pubky/priv/app.pubky/v1/settings.json"
