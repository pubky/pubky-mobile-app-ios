package app.pubky.profile

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import app.pubky.nexus.NexusReader
import kotlinx.coroutines.CoroutineScope

/** Why a change of the profile failed, in the words to show. No two are equal: the same one again is told again. */
class ProfileFailure(@param:StringRes val message: Int)

/** What the viewer changes in their own profile. Part of the login's [app.pubky.compose.Composers], and over with it. On the main thread. */
class OwnProfile(writes: ProfileWrites, private val reader: NexusReader, scope: CoroutineScope) {
    private var failure: ProfileFailure? by mutableStateOf(null)

    val status = ProfileStatusModel(writes, reader, scope) { failure = it }

    /** Why the last change that failed did, until [dismissError]: iOS's "profile-error" banner. */
    val lastError: ProfileFailure? get() = failure?.takeIf { reader.isOpen }

    fun dismissError() {
        failure = null
    }
}

/** The login's [OwnProfile]; null where nothing can be written, and the own profile is only read there. */
val LocalOwnProfile = staticCompositionLocalOf<OwnProfile?> { null }
