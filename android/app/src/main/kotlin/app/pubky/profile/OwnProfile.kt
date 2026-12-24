package app.pubky.profile

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.nexus.NexusReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.plus

/** Why a change of the profile failed, in the words to show. No two are equal: the same one again is told again. */
class ProfileFailure(@param:StringRes val message: Int)

/** What the viewer changes in their own profile. Part of the login's [app.pubky.compose.Composers], and over with it. On the main thread. */
class OwnProfile(
    private val writes: ProfileWrites,
    private val reader: NexusReader,
    private val saved: SavedProfile,
    private val scope: CoroutineScope,
    /** Null leaves the avatar as it is. */
    private val avatars: AvatarTools? = null,
    /** The form was saved, wherever the user is by now. */
    private val onSaved: () -> Unit,
) {
    private var failure: ProfileFailure? by mutableStateOf(null)
    private var isToBeShown by mutableStateOf(false)

    /** Where the forms open what is picked. Unlike [scope] it is over with the login. */
    private val pickScope = scope + SupervisorJob(scope.coroutineContext[Job])

    val status = ProfileStatusModel(writes, reader, scope) { failure = it }

    /** Why the last change that failed did, until [dismissError]: iOS's "profile-error" banner. */
    val lastError: ProfileFailure? get() = failure?.takeIf { reader.isOpen }

    /** A form was saved and the profile is not shown yet: the app goes there, as on iOS, then calls [hasBeenShown]. */
    val showsSaved: Boolean get() = isToBeShown && reader.isOpen

    fun dismissError() {
        failure = null
    }

    fun hasBeenShown() {
        isToBeShown = false
    }

    /** A new form, empty until it is loaded. */
    fun edit() = EditProfileModel(
        reader,
        writes,
        saved,
        scope,
        pickScope,
        avatars,
        onSaved = {
            if (reader.isOpen) {
                failure = null
                isToBeShown = true
                onSaved()
            }
        },
        onFailure = { failure = it },
    )

    /** The onboarding's form, which tells it alone how a save went, while the login goes on. */
    fun onboard(start: EditProfileModel.Start, onSaved: (EditProfileModel.Save) -> Unit, onFailure: (ProfileFailure) -> Unit) = EditProfileModel(
        reader,
        writes,
        saved,
        scope,
        pickScope,
        avatars,
        start,
        onSaved = { if (reader.isOpen) onSaved(it) },
        onFailure = { if (reader.isOpen) onFailure(it) },
    )

    /** The login has ended. A picture still being opened is dropped; a save finds out by itself. */
    fun end() = pickScope.cancel()
}

/** The login's [OwnProfile]; null where nothing can be written, and the own profile is only read there. */
val LocalOwnProfile = staticCompositionLocalOf<OwnProfile?> { null }
