package app.pubky.settings

import app.pubky.preferences.ViewerSetting

/** The test tags of Settings and of Mute, named as iOS's identifiers where it has them; [app.pubky.ui.TestTags] has all others. */
object SettingsTags {
    /** "Mute" or "Unmute" on someone's profile. */
    const val PROFILE_MUTE = "profile.mute"

    const val EDIT_PROFILE = "settings.editProfile"
    const val OPEN_RING = "settings.openRing"
    const val RING_NOTICE = "settings.ringNotice"
    const val GET_RING = "settings.getRing"
    const val MUTED_EMPTY = "settings.mutedEmpty"
    const val UNMUTE_ALL = "settings.unmuteAll"

    /** Under the FAQ: the app's version. */
    const val VERSION = "settings.version"

    /** A button that opens a page in the browser, e.g. `settings.legal.terms`. */
    internal fun page(page: SettingsPage): String = when (page) {
        SettingsPage.GUIDE -> "settings.help.guide"
        SettingsPage.SUPPORT -> "settings.help.support"
        SettingsPage.TERMS -> "settings.legal.terms"
        SettingsPage.PRIVACY -> "settings.legal.privacy"
    }

    /** A question of the FAQ, by its place among all of them. */
    fun question(index: Int): String = "settings.faq.$index"

    fun tab(section: SettingsSection): String = "settings.tab.${section.rawValue}"

    /** The card of the open tab. */
    fun section(section: SettingsSection): String = "screen.settings.${section.rawValue}"

    fun toggle(setting: ViewerSetting): String = "settings.toggle.${setting.name}"

    fun mutedUser(pubky: String): String = "settings.mutedUser.$pubky"

    fun unmute(pubky: String): String = "settings.unmute.$pubky"
}
