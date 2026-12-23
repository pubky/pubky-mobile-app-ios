package app.pubky.preferences

import app.pubky.session.boolean
import app.pubky.session.decodeRecord
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A switch of the viewer's `settings.json` that this app shows, by its place there. Each is on unless the file says otherwise. */
enum class ViewerSetting(internal val group: String, internal val key: String) {
    NEW_FOLLOWER(NOTIFICATIONS, "follow"),
    NEW_FRIEND(NOTIFICATIONS, "newFriend"),
    POST_TAGGED(NOTIFICATIONS, "tagPost"),
    PROFILE_TAGGED(NOTIFICATIONS, "tagProfile"),
    MENTION(NOTIFICATIONS, "mention"),
    REPLY(NOTIFICATIONS, "reply"),
    REPOST(NOTIFICATIONS, "repost"),
    POST_DELETED(NOTIFICATIONS, "postDeleted"),
    POST_EDITED(NOTIFICATIONS, "postEdited"),

    /** A web link asks "Leave Pubky?" before it opens. */
    CONFIRMS_LINKS(PRIVACY, "showConfirm"),

    /** Moderated content is blurred until it is tapped. */
    BLURS_MODERATED(PRIVACY, "blurCensored"),
    ;

    val isNotification: Boolean get() = group == NOTIFICATIONS

    companion object {
        val notifications: List<ViewerSetting> = entries.filter { it.isNotification }
    }
}

private const val NOTIFICATIONS = "notifications"
private const val PRIVACY = "privacy"
private val GROUPS = listOf(NOTIFICATIONS, PRIVACY)
private const val UPDATED_AT = "updatedAt"
private const val VERSION = "version"

/** The privacy switches no app shows yet. iOS writes them too, off unless the file says otherwise. */
private val UNSHOWN_PRIVACY = listOf("signOutInactive", "requirePin", "hideWhoToFollow", "hideActiveFriends", "hideSearch", "neverShowPosts")

/** The viewer's `settings.json`: iOS `SettingsDocument`. The defaults are those of an account that has no such file. */
data class ViewerSettings(
    /** `privacy.blurCensored`: moderated content is blurred until it is tapped. */
    val blursModerated: Boolean = true,
    /** Epoch milliseconds of the last change. */
    val updatedAt: Long = 0,
    val version: Long = 1,
    /** `privacy.showConfirm`: a web link asks "Leave Pubky?" before it opens. */
    val confirmsLinks: Boolean = true,
    /** The notifications that are switched off. */
    val notificationsOff: Set<ViewerSetting> = emptySet(),
    /**
     * Every other member of the file, at its place there: web's `moderationBot`, what this app does not know, and a switch whose value it
     * does not understand, which has its default here. It is written back.
     */
    val rest: JsonObject = JsonObject(emptyMap()),
) {
    operator fun get(setting: ViewerSetting): Boolean = when (setting) {
        ViewerSetting.BLURS_MODERATED -> blursModerated
        ViewerSetting.CONFIRMS_LINKS -> confirmsLinks
        else -> setting !in notificationsOff
    }

    /** Also in the place of a value that was not understood. */
    fun with(setting: ViewerSetting, isOn: Boolean): ViewerSettings {
        val rest = rest.without(setting)
        return when (setting) {
            ViewerSetting.BLURS_MODERATED -> copy(blursModerated = isOn, rest = rest)
            ViewerSetting.CONFIRMS_LINKS -> copy(confirmsLinks = isOn, rest = rest)
            else -> copy(notificationsOff = if (isOn) notificationsOff - setting else notificationsOff + setting, rest = rest)
        }
    }

    /** The groups of switches that are something else in the file. */
    private val unreadGroups: List<String> get() = GROUPS.filter { group -> rest[group].let { it != null && it !is JsonObject } }

    /** False when a whole group of switches is something else in the file, which is then not written over. A group that is `null` counts as missing. */
    val isWritable: Boolean get() = unreadGroups.isEmpty()

    /** What can be shown of a file that is not [isWritable]: its own but for the groups that cannot be read, which are [known]'s. */
    fun readableOver(known: ViewerSettings): ViewerSettings {
        val unread = unreadGroups
        val switches = ViewerSetting.entries.filter { it.group in unread }.associateWith { known[it] }
        return with(switches).copy(rest = JsonObject(rest - unread + known.rest.filterKeys { it in unread }))
    }

    fun with(changes: Map<ViewerSetting, Boolean>): ViewerSettings = changes.entries.fold(this) { settings, (setting, isOn) -> settings.with(setting, isOn) }

    /**
     * These, with the members only [other] has: a whole file that replaces [other] erases none of them (web's `withRemoteModerationBot`).
     * Every switch has its value here, so none comes from [other], not even one that is not understood there.
     */
    fun carrying(other: ViewerSettings): ViewerSettings =
        copy(rest = ViewerSetting.entries.fold(other.rest) { others, setting -> others.without(setting) }.overlaid(rest))

    /** Web's conflict rule: a higher version, or the same version with a newer stamp. */
    fun isNewerThan(other: ViewerSettings): Boolean =
        version > other.version || (version == other.version && updatedAt > other.updatedAt)

    /** The whole file: every switch web and iOS know with its value, the stamp, the version, and [rest]. */
    fun encode(): String = buildJsonObject {
        val settings = this@ViewerSettings
        put(NOTIFICATIONS, buildJsonObject { ViewerSetting.notifications.forEach { put(it.key, settings[it]) } })
        put(
            PRIVACY,
            buildJsonObject {
                ViewerSetting.entries.filterNot { it.isNotification }.forEach { put(it.key, settings[it]) }
                UNSHOWN_PRIVACY.forEach { put(it, false) }
            },
        )
        put(UPDATED_AT, updatedAt)
        put(VERSION, version)
    }.overlaid(rest).toString()

    /** No setting is for a log. */
    override fun toString(): String = "ViewerSettings(<redacted>)"

    companion object {
        /**
         * Null unless [text] is a JSON object. In one, whatever is missing or of another type has its default. For the stamp and the version, 0 and 1,
         * that is all: unlike a switch's, such a value is not kept but written over, as on iOS, or the viewer could change nothing any more.
         */
        fun parse(text: String): ViewerSettings? {
            val json = decodeRecord(text.encodeToByteArray()) ?: return null
            val default = ViewerSettings(
                updatedAt = json.wholeNumber(UPDATED_AT) ?: 0,
                version = json.wholeNumber(VERSION) ?: 1,
                rest = restOf(json),
            )
            return ViewerSetting.entries.fold(default) { settings, setting ->
                val isOn = (json[setting.group] as? JsonObject)?.boolean(setting.key)
                if (isOn == null) settings else settings.with(setting, isOn)
            }
        }

        private fun restOf(json: JsonObject): JsonObject {
            val rest = (json - UPDATED_AT - VERSION).toMutableMap()
            for (group in GROUPS) {
                val members = json[group]
                if (members != null && members !is JsonObject && members != JsonNull) continue
                val others = (members as? JsonObject).orEmpty().filterNot { (key, _) ->
                    ViewerSetting.entries.any { it.group == group && it.key == key } && (members as JsonObject).boolean(key) != null
                }
                if (others.isEmpty()) rest -= group else rest[group] = JsonObject(others)
            }
            return JsonObject(rest)
        }

        private fun JsonObject.without(setting: ViewerSetting): JsonObject {
            val group = this[setting.group] as? JsonObject ?: return this
            if (setting.key !in group) return this
            val others = group - setting.key
            return JsonObject(if (others.isEmpty()) this - setting.group else this + (setting.group to JsonObject(others)))
        }

        /** This with [over]'s members in it, object by object. */
        private fun JsonObject.overlaid(over: JsonObject): JsonObject = JsonObject(
            this + over.mapValues { (key, value) ->
                val under = this[key]
                if (under is JsonObject && value is JsonObject) under.overlaid(value) else value
            },
        )

        /** Another client may have written a fraction or an exponent, which iOS reads too. */
        private fun JsonObject.wholeNumber(key: String): Long? {
            val number = (this[key] as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
            return number.longOrNull ?: number.doubleOrNull?.toLong()
        }
    }
}
