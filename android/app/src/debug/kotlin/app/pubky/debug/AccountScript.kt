package app.pubky.debug

/** What the wallet does with the sign-in it is handed. */
enum class ScriptedWallet { APPROVES, SILENT, CANCELS, DECLINES, MISSING, NO_BITKIT_KEY, BROKEN }

/** What is on the device when the app starts. */
enum class ScriptedRecord { NONE, SESSION, NEW_SESSION, OTHER_VERSION, KEY_LOST, UNREADABLE_ONCE, UNREADABLE_SIGN_IN_ONCE }

/** How a call of the scripted account ends. The ones that fail once work when retried. */
enum class ScriptedAnswer { WORKS, NEVER, OFFLINE_ONCE, REFUSED_ONCE }

/** What the homeserver says about the account's profile. [MISSING] until the onboarding creates it. */
enum class ScriptedProfile { EXISTS, MISSING, OFFLINE_ONCE, LATE }

/** What fails of the onboarding, once: the write of the profile, the popular interests, the people to follow, or the write of one follow. */
enum class ScriptedOnboarding { WORKS, PROFILE_FAILS, INTERESTS_FAIL, SUGGESTIONS_FAIL, FOLLOW_FAILS }

/**
 * What [ScriptedAccount] plays, by the value of the launch extra `pubky.account`. Each reaches one of the account's screens
 * and, where that screen offers a way on, lets it work. See android/README.md, "Scripted account".
 */
enum class AccountScript(
    val value: String,
    val record: ScriptedRecord = ScriptedRecord.NONE,
    val start: ScriptedAnswer = ScriptedAnswer.WORKS,
    val wallet: ScriptedWallet = ScriptedWallet.APPROVES,
    val approvesEverything: Boolean = true,
    val restore: ScriptedAnswer = ScriptedAnswer.WORKS,
    val flag: ScriptedAnswer = ScriptedAnswer.WORKS,
    val needsMigration: Boolean = false,
    val profile: ScriptedProfile = ScriptedProfile.EXISTS,
    val homegate: ScriptedHomegate = ScriptedHomegate.WORKS,
    /** Then it approves a sign-up with that one, as Bitkit does. Ring always makes a new one. */
    val bitkitHasPubky: Boolean = true,
    val onboarding: ScriptedOnboarding = ScriptedOnboarding.WORKS,
) {
    SIGN_IN("signIn"),
    STARTING("starting", start = ScriptedAnswer.NEVER),
    NOT_STARTED("notStarted", start = ScriptedAnswer.OFFLINE_ONCE),
    WAITING("waiting", wallet = ScriptedWallet.SILENT),
    CANCELLED("cancelled", wallet = ScriptedWallet.CANCELS),
    DECLINED("declined", wallet = ScriptedWallet.DECLINES),
    NO_WALLET("noWallet", wallet = ScriptedWallet.MISSING),
    BITKIT_CANNOT_SIGN_IN("bitkitCannotSignIn", wallet = ScriptedWallet.NO_BITKIT_KEY),
    WALLET_BROKEN("walletBroken", wallet = ScriptedWallet.BROKEN),
    PERMISSIONS_MISSING("permissionsMissing", approvesEverything = false),
    SIGNED_IN("signedIn", record = ScriptedRecord.SESSION),
    RESTORING("restoring", record = ScriptedRecord.SESSION, restore = ScriptedAnswer.NEVER),
    OFFLINE("offline", record = ScriptedRecord.SESSION, restore = ScriptedAnswer.OFFLINE_ONCE),
    NOT_CHECKED("notChecked", record = ScriptedRecord.SESSION, restore = ScriptedAnswer.REFUSED_ONCE),
    STORE_UNAVAILABLE("storeUnavailable", record = ScriptedRecord.UNREADABLE_ONCE),
    SIGN_IN_UNAVAILABLE("signInUnavailable", record = ScriptedRecord.UNREADABLE_SIGN_IN_ONCE),
    OTHER_VERSION("otherVersion", record = ScriptedRecord.OTHER_VERSION),
    KEY_LOST("keyLost", record = ScriptedRecord.KEY_LOST),
    MIGRATION("migration", record = ScriptedRecord.SESSION, needsMigration = true),
    MIGRATION_NOT_CHECKED("migrationNotChecked", record = ScriptedRecord.SESSION, flag = ScriptedAnswer.OFFLINE_ONCE),
    NO_PROFILE("noProfile", profile = ScriptedProfile.MISSING, record = ScriptedRecord.NEW_SESSION),
    NO_PROFILE_WRITE_FAILS("noProfileWriteFails", ScriptedRecord.NEW_SESSION, profile = ScriptedProfile.MISSING, onboarding = ScriptedOnboarding.PROFILE_FAILS),
    NO_PROFILE_INTERESTS_FAIL("noProfileInterestsFail", ScriptedRecord.NEW_SESSION, profile = ScriptedProfile.MISSING, onboarding = ScriptedOnboarding.INTERESTS_FAIL),
    NO_PROFILE_SUGGESTIONS_FAIL("noProfileSuggestionsFail", ScriptedRecord.NEW_SESSION, profile = ScriptedProfile.MISSING, onboarding = ScriptedOnboarding.SUGGESTIONS_FAIL),
    NO_PROFILE_FOLLOW_FAILS("noProfileFollowFails", ScriptedRecord.NEW_SESSION, profile = ScriptedProfile.MISSING, onboarding = ScriptedOnboarding.FOLLOW_FAILS),
    PROFILE_NOT_CHECKED("profileNotChecked", profile = ScriptedProfile.OFFLINE_ONCE, record = ScriptedRecord.SESSION),
    PROFILE_LATE("profileLate", profile = ScriptedProfile.LATE, record = ScriptedRecord.SESSION),
    SIGN_UP("signUp", profile = ScriptedProfile.MISSING, bitkitHasPubky = false),
    SIGN_UP_GEOBLOCKED("signUpGeoblocked", homegate = ScriptedHomegate.GEOBLOCKED),
    SIGN_UP_UNAVAILABLE("signUpUnavailable", homegate = ScriptedHomegate.UNAVAILABLE),
    SIGN_UP_NUMBER_REFUSED("signUpNumberRefused", homegate = ScriptedHomegate.BLOCKED_ONCE),
    SIGN_UP_TOO_MANY("signUpTooMany", homegate = ScriptedHomegate.RATE_LIMITED_ONCE),
    SIGN_UP_SEND_FAILS("signUpSendFails", homegate = ScriptedHomegate.SEND_FAILS_ONCE),
    SIGN_UP_OFFLINE("signUpOffline", homegate = ScriptedHomegate.SEND_UNREACHABLE_ONCE),
    ;

    companion object {
        /** The launch extra that asks for one. */
        const val EXTRA = "pubky.account"

        /** Null for a name that is no script's: any app can start the activity with any extra. */
        fun named(value: String): AccountScript? = entries.find { it.value == value }
    }
}
