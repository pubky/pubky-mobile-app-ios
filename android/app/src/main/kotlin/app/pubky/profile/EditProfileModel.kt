package app.pubky.profile

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.R
import app.pubky.attachments.PickedContent
import app.pubky.attachments.PreparationException
import app.pubky.attachments.PreparedAttachment
import app.pubky.compose.ComposeRules
import app.pubky.compose.WriteException
import app.pubky.home.LoadPhase
import app.pubky.nexus.LocalFirstRead
import app.pubky.nexus.NexusException
import app.pubky.nexus.NexusReader
import app.pubky.nexus.NexusUserDetails
import app.pubky.nexus.NexusUserLink
import app.pubky.rustadapter.ProfileLinkValue
import app.pubky.rustadapter.ProfileValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * The form of the viewer's own profile: iOS `EditProfileModel`. The Edit profile screen's, and the onboarding's, which also creates the
 * profile ([Start]). The name, the bio, the links and the avatar of the viewer, filled in
 * once ([load]) from what Nexus and this login know of them, and checked as they are typed.
 *
 * [save] sends only what differs from what the form was filled in with, made to the profile as it is on the homeserver by then
 * ([ProfileWrites.update]): what another client changed since stays. The avatar goes up before that, and stays there when the profile is
 * then refused, as on web and iOS; the next try sends the same file.
 *
 * In the onboarding the form is not done with after a save: it goes on as an edit of what was just stored. Its first save creates the
 * profile ([ProfileWrites.create]); one that is there by then is shown in the form instead, and what was typed is dropped.
 *
 * It works in [scope], the login's, so a save goes on when the screen is left or rebuilt, and reports through [onSaved] or [onFailure].
 * Once the login has ended nothing more is written, shown or told. Whoever shows the form calls [leave] when it is gone for good. On the
 * main thread.
 *
 * A pick is opened in [pickScope] and cancelled as soon as nobody waits for it, since the provider may never finish and what it has given
 * so far is the original, with the place in it: by the next pick, [removeAvatar], [leave], and the login's end, which cancels [pickScope].
 * A crop being written and a save are not cancelled.
 */
class EditProfileModel internal constructor(
    private val reader: NexusReader,
    private val writes: ProfileWrites,
    private val saved: SavedProfile,
    private val scope: CoroutineScope,
    private val pickScope: CoroutineScope,
    /** Null leaves the avatar as it is. */
    private val avatars: AvatarTools?,
    private val start: Start = Start.Edit,
    private val onSaved: (Save) -> Unit,
    private val onFailure: (ProfileFailure) -> Unit,
) {
    /** How the form begins. */
    sealed interface Start {
        /** Filled in from Nexus. */
        data object Edit : Start

        /** The account has no profile: a random name, or what was [typed] before the app was killed. Nothing is read. */
        data class Create(val typed: Typed? = null) : Start

        /**
         * The onboarding goes on after the app was killed, and the account has a profile: filled in from the homeserver, which Nexus may be
         * behind. [wasCreated] tells whether it was known to be the onboarding's own by then. If not it may be that of a save whose answer
         * nobody got, or another client's.
         */
        data class Resume(val typed: Typed, val wasCreated: Boolean) : Start
    }

    /** What was typed and not saved; null for what is as the profile has it. */
    @Serializable
    data class Typed(
        val name: String? = null,
        val bio: String? = null,
        /** Title and address of each row. */
        val links: List<Pair<String, String>>? = null,
        val removesAvatar: Boolean = false,
    ) {
        /** In UTF-16 units. */
        internal val length: Int
            get() = (name?.length ?: 0) + (bio?.length ?: 0) + links.orEmpty().sumOf { (title, url) -> title.length + url.length }

        override fun toString(): String = "Typed(<redacted>)"
    }

    /** What a save, or the look at the profile before one, came to. */
    enum class Save {
        CREATED,
        UPDATED,

        /** The account got its profile elsewhere. It is in the form now, and nothing was written. */
        EXISTED,
    }

    /** What the form says of the avatar. */
    sealed interface Avatar {
        /** What the profile has, or none. */
        data object Unchanged : Avatar

        data object Removed : Avatar

        /** A new crop, uploaded by the next save. */
        data class Picked(val picture: PreparedAttachment) : Avatar
    }

    /** What the button that saves says. */
    enum class SubmitText(@param:StringRes val text: Int) {
        SAVE(R.string.edit_profile_save),
        CONTINUE(R.string.onboarding_continue),
        SAVING(R.string.edit_profile_saving),
        UPLOADING_AVATAR(R.string.edit_profile_uploading_avatar),
        SAVING_PROFILE(R.string.edit_profile_saving_profile),
        TRY_AGAIN(R.string.edit_profile_try_again),
    }

    /** A link's row. Its [id] goes with it when another row is removed, so what is typed stays in its own. */
    data class Row(val id: Int, val link: ProfileLinkValue)

    /** What a save writes, after everything was checked. */
    private class Draft(val name: String, val bio: String, val links: List<ProfileLinkValue>)

    /** Null leaves what the homeserver has. */
    private class Changes(val name: String?, val bio: String?, val links: List<ProfileLinkValue>?)

    private val limits = writes.limits
    private val rules = ProfileFormRules(limits)

    val viewer: String get() = reader.viewer

    var phase: LoadPhase by mutableStateOf(LoadPhase.Idle)
        private set
    var name by mutableStateOf("")
        private set
    var bio by mutableStateOf("")
        private set
    var links: List<Row> by mutableStateOf(emptyList())
        private set

    var nameError: FieldError? by mutableStateOf(null)
        private set
    var bioError: FieldError? by mutableStateOf(null)
        private set

    /** By [Row.id]. */
    var linkErrors: Map<Int, FieldError> by mutableStateOf(emptyMap())
        private set
    var avatarError: Int? by mutableStateOf(null)
        private set

    var avatar: Avatar by mutableStateOf(Avatar.Unchanged)
        private set

    /** A picture that waits for its crop, whose screen is shown while it is there. */
    var pendingCrop: AvatarSource? by mutableStateOf(null)
        private set

    /** What the "Add link" sheet holds: kept when that is closed without saving. */
    var newLink by mutableStateOf(NewLink(rules, limits))
        private set

    /** A save waits for the pick being opened and the crops being written. */
    private var isOpeningPick by mutableStateOf(false)
    private var cropsBeingWritten by mutableIntStateOf(0)

    /** The last pick alone counts, and none that was dropped. */
    private var picks = 0
    private var opening: Job? = null

    /** The last crop alone counts, and none from before a removal. */
    private var crops = 0
    private var rowIds = 0
    private var hasLeft = false

    /**
     * The picker was opened for this form. It is another app's screen, and the activity can be rebuilt while it is open; what is picked then
     * arrives in the new one. After the process was killed the form is another, and drops it.
     */
    internal var awaitsPick = false

    private val isOnboarding = start != Start.Edit
    private val idleText = if (isOnboarding) SubmitText.CONTINUE else SubmitText.SAVE

    /** Whether the next save makes the account's first profile. */
    var isCreating by mutableStateOf(start is Start.Create)
        private set

    /** Another each time the form was filled in: fields that keep their own text start anew with it. */
    var fillings by mutableIntStateOf(0)
        private set
    var submitText by mutableStateOf(idleText)
        private set

    /** Also after a save that worked, but in the onboarding: the form is done with then. */
    var isSaving by mutableStateOf(false)
        private set
    var isSaved by mutableStateOf(false)
        private set

    /** The profile the form was filled in with. */
    var seed: NexusUserDetails? by mutableStateOf(null)
        private set
    private var loading: Job? = null

    val canChangeAvatar: Boolean get() = avatars != null
    val isPreparingAvatar: Boolean get() = isOpeningPick || cropsBeingWritten > 0
    val canAddLink: Boolean get() = links.size < limits.linksMaxCount

    val canSubmit: Boolean
        get() = phase == LoadPhase.Loaded && nameError == null && bioError == null && linkErrors.isEmpty() && avatarError == null &&
            ComposeRules.specsLength(name) >= limits.nameMinLength && !isSaving && !isPreparingAvatar && pendingCrop == null

    /** Whether there is a picture to remove. */
    val hasPicture: Boolean
        get() = when (avatar) {
            Avatar.Unchanged -> !seed?.image.isNullOrEmpty()
            Avatar.Removed -> false
            is Avatar.Picked -> true
        }

    /** Whether a save would change the profile the form was filled in with, or its fields are not as they were. Never while there is none. */
    val isDirty: Boolean
        get() {
            val seed = seed ?: return false
            val isPictureChanged = avatar is Avatar.Picked || (avatar == Avatar.Removed && !seed.image.isNullOrEmpty())
            return name != seed.name || bio != seed.bio || links.map { it.link } != ProfileFormRules.rowsOf(seed) || isPictureChanged
        }

    /** What the form goes on from after the app was killed, until the profile stored now was looked at: only that says whose it is. */
    val unresolved: Start.Resume? get() = (start as? Start.Resume)?.takeIf { phase != LoadPhase.Loaded }

    /** What is to outlive the process. A picked picture does not: its file is gone with the next start, as an attachment's is. */
    val typed: Typed
        get() {
            // Killed again before it was filled in.
            if (phase != LoadPhase.Loaded) return unresolved?.typed ?: Typed()
            val seed = seed
            val rows = links.map { it.link }
            return Typed(
                name = name.takeIf { it != seed?.name },
                bio = bio.takeIf { it != seed?.bio },
                links = rows.takeIf { seed == null || it != ProfileFormRules.rowsOf(seed) }?.map { it.title to it.url },
                removesAvatar = avatar == Avatar.Removed && seed != null,
            )
        }

    /** Fills the form in, once: a second call never writes over what was typed. After a failure it takes [retry]. */
    fun load() {
        if (phase != LoadPhase.Idle || loading?.isActive == true) return
        if (start is Start.Create) return fillInNew(start.typed)
        phase = LoadPhase.Loading
        loading = scope.launch {
            try {
                if (start is Start.Resume) return@launch resume(start)
                // This login's own save is newer than what Nexus may have.
                fillIn(saved.shown(details()))
            } catch (error: WriteException) {
                phase = if (reader.isOpen) LoadPhase.Failed(NexusException.Network(error)) else LoadPhase.Idle
            } catch (error: NexusException) {
                phase = if (error is NexusException.Cancelled) LoadPhase.Idle else LoadPhase.Failed(error)
            }
        }
    }

    fun retry() {
        if (phase !is LoadPhase.Failed) return
        phase = LoadPhase.Idle
        load()
    }

    /** The cached profile while it is fresh, else Nexus's; a stale one only when that cannot be had. */
    private suspend fun details(): NexusUserDetails {
        val cached = reader.read { nexus, _ -> nexus.cachedUser(viewer, viewer) }
        if (cached is LocalFirstRead.Fresh) return cached.value.details
        return try {
            reader.read { nexus, epoch -> nexus.fetchUser(viewer, viewer, epoch) }.details
        } catch (error: NexusException) {
            if (error is NexusException.Cancelled) throw error
            cached.valueOrNull?.details ?: throw error
        }
    }

    private fun fillIn(details: NexusUserDetails) {
        seed = details
        name = details.name
        bio = details.bio
        links = ProfileFormRules.rowsOf(details).map(::row)
        fillings += 1
        phase = LoadPhase.Loaded
    }

    private fun fillInNew(typed: Typed?) {
        name = typed?.name ?: ProfileFormRules.randomName()
        bio = typed?.bio.orEmpty()
        links = (typed?.links?.map { (title, url) -> ProfileLinkValue(title, url) } ?: ProfileFormRules.DEFAULT_LINKS).map(::row)
        fillings += 1
        phase = LoadPhase.Loaded
    }

    /** [Start.Resume]. What was typed goes over the profile as it is now, unless that may be another client's. */
    private suspend fun resume(from: Start.Resume) {
        val stored = writes.stored()
        if (!reader.isOpen) return
        if (stored == null) {
            // Deleted meanwhile: there is one to create again.
            isCreating = true
            return fillInNew(from.typed)
        }
        saved.record(stored, SavedProfile.Picture.Unchanged)
        fillInFrom(stored)
        val typed = from.typed
        if (!from.wasCreated) {
            if (!isWhatWasTyped(stored, typed)) onSaved(Save.EXISTED)
            return
        }
        typed.name?.let(::typeName)
        typed.bio?.let(::typeBio)
        typed.links?.let { rows -> links = rows.map { (title, url) -> row(ProfileLinkValue(title, url)) } }
        if (typed.removesAvatar) removeAvatar()
        fillings += 1
    }

    /** Whether [stored] is what a save of [typed] would have made, but for its picture. */
    private fun isWhatWasTyped(stored: ProfileValue, typed: Typed): Boolean {
        val rows = typed.links.orEmpty().map { (title, url) -> ProfileLinkValue(title, url) }
        return stored.name == ComposeRules.trimmed(typed.name.orEmpty()) && stored.bio.orEmpty() == ComposeRules.trimmed(typed.bio.orEmpty()) &&
            stored.links.orEmpty() == ProfileFormRules.saved(rows)
    }

    /** The form as an edit of what the homeserver has. */
    private fun fillInFrom(stored: ProfileValue) = fillIn(
        NexusUserDetails(
            id = viewer,
            name = stored.name,
            bio = stored.bio.orEmpty(),
            image = stored.image,
            links = stored.links.orEmpty().map { NexusUserLink(it.title, it.url) },
            status = stored.status,
            indexedAt = 0,
        ),
    )

    private fun row(link: ProfileLinkValue) = Row(rowIds++, link)

    fun typeName(typed: String) {
        name = typed
        nameError = rules.nameError(typed)
    }

    fun typeBio(typed: String) {
        bio = typed
        bioError = rules.bioError(typed)
    }

    fun typeLink(id: Int, url: String) {
        val row = links.firstOrNull { it.id == id } ?: return
        val link = row.link.copy(url = url)
        links = links.map { if (it.id == id) row.copy(link = link) else it }
        val error = rules.linkError(link)
        linkErrors = if (error == null) linkErrors - id else linkErrors + (id to error)
    }

    /** The other rows' errors go too, as on web and iOS: they are back at the next change or save. */
    fun removeLink(id: Int) {
        links = links.filterNot { it.id == id }
        linkErrors = emptyMap()
    }

    /** Adds what [newLink] holds as a row and starts another. Whether it could. */
    fun addLink(): Boolean {
        if (!canAddLink || !newLink.canSave) return false
        links = links + row(ProfileLinkValue(ComposeRules.trimmed(newLink.label), ComposeRules.trimmed(newLink.url)))
        newLink = NewLink(rules, limits)
        return true
    }

    /** A picture was picked. It takes the place of one that is still being opened. */
    fun pick(content: PickedContent) {
        val tools = avatars ?: return
        if (isSaving || hasLeft || !reader.isOpen) return
        dropPick()
        val pick = picks
        avatarError = null
        isOpeningPick = true
        opening = pickScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                show(tools.open(content), pick)
            } finally {
                if (pick == picks) isOpeningPick = false
            }
        }
    }

    private fun show(opened: AvatarPick, pick: Int) {
        if (pick != picks || !reader.isOpen) {
            (opened as? AvatarPick.Opened)?.source?.release()
            return
        }
        when (opened) {
            is AvatarPick.Opened -> {
                pendingCrop?.release()
                pendingCrop = opened.source
            }
            AvatarPick.NotAPicture -> avatarError = R.string.edit_profile_avatar_invalid
            AvatarPick.TooLarge -> avatarError = R.string.edit_profile_avatar_too_large
            AvatarPick.NotLoaded -> Unit
        }
    }

    /** Ends the pick being opened, if there is one: its provider is cancelled and what it gave is deleted. */
    private fun dropPick() {
        picks += 1
        isOpeningPick = false
        opening?.cancel()
        opening = null
    }

    /** The crop screen's Done. If nothing can be written the avatar stays as it was. */
    fun crop(area: CropArea) {
        val tools = avatars ?: return
        val source = pendingCrop ?: return
        pendingCrop = null
        crops += 1
        val crop = crops
        cropsBeingWritten += 1
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val picture = try {
                    tools.cut(source, area)
                } finally {
                    source.release()
                } ?: return@launch
                if (crop != crops || hasLeft || !reader.isOpen) {
                    tools.remove(picture)
                    return@launch
                }
                removePicked()
                avatar = Avatar.Picked(picture)
            } finally {
                cropsBeingWritten -= 1
            }
        }
    }

    fun cancelCrop() {
        pendingCrop?.release()
        pendingCrop = null
    }

    /**
     * The next save leaves the profile without a picture, also when one was still being opened or cropped. On the homeserver the old file
     * stays, as on web and iOS.
     */
    fun removeAvatar() {
        if (isSaving) return
        dropPick()
        crops += 1
        removePicked()
        avatar = Avatar.Removed
        avatarError = null
    }

    private fun removePicked() {
        (avatar as? Avatar.Picked)?.let { avatars?.remove(it.picture) }
    }

    /** Checks everything, then saves what was changed. Whether that began. */
    fun save(): Boolean {
        val seed = seed
        if (!canSubmit || (seed == null && !isCreating)) return false
        val draft = checked() ?: return false
        isSaving = true
        submitText = SubmitText.SAVING
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var save = Save.UPDATED
            val failure = failureOf { save = if (isCreating || seed == null) create(draft) else write(changes(draft, seed)) }
            if (failure == null) {
                if (isOnboarding) goOn() else isSaved = true
                onSaved(save)
            } else {
                isSaving = false
                submitText = SubmitText.TRY_AGAIN
                if (hasLeft) removePicked()
                onFailure(ProfileFailure(failure))
            }
        }
        return true
    }

    /** The form is ready for its next save. */
    private fun goOn() {
        isSaving = false
        submitText = idleText
    }

    private suspend fun upload(picked: PreparedAttachment?): String? {
        val uploaded = picked?.let {
            submitText = SubmitText.UPLOADING_AVATAR
            checkNotNull(avatars).upload(it)
        }
        submitText = SubmitText.SAVING_PROFILE
        return uploaded
    }

    /** The first profile, without a status. A picture that no profile names stays on the homeserver when there is one already. */
    private suspend fun create(draft: Draft): Save {
        val picked = (avatar as? Avatar.Picked)?.picture
        val image = upload(picked)
        val creation = writes.create(ProfileValue(draft.name, draft.bio, image, draft.links, status = null))
        val isOurs = creation is ProfileCreation.Created
        if (!isOurs) removePicked()
        record(creation.profile, picked.takeIf { isOurs }, isRemoved = false)
        if (reader.isOpen) {
            isCreating = false
            avatar = Avatar.Unchanged
            fillInFrom(creation.profile)
        }
        return if (isOurs) Save.CREATED else Save.EXISTED
    }

    private suspend fun write(changes: Changes): Save {
        val picked = (avatar as? Avatar.Picked)?.picture
        val isRemoved = avatar == Avatar.Removed
        val uploaded = upload(picked)
        val stored = writes.update { published ->
            published.copy(
                name = changes.name ?: published.name,
                bio = changes.bio ?: published.bio,
                links = changes.links ?: published.links,
                image = if (isRemoved) null else uploaded ?: published.image,
            )
        }
        record(stored, picked, isRemoved)
        if (isOnboarding && reader.isOpen) {
            avatar = Avatar.Unchanged
            fillInFrom(stored)
        }
        return Save.UPDATED
    }

    /** From here on the picture's file is [saved]'s. */
    private suspend fun record(stored: ProfileValue, picked: PreparedAttachment?, isRemoved: Boolean) = saved.record(
        stored,
        when {
            isRemoved -> SavedProfile.Picture.Removed
            picked != null -> SavedProfile.Picture.Replaced(picked.file)
            else -> SavedProfile.Picture.Unchanged
        },
    )

    /** The words for why [write] failed; null when it did not. iOS `ComposeFailure.profileMessage`. */
    private suspend fun failureOf(write: suspend () -> Unit): Int? = try {
        write()
        null
    } catch (_: ProfileGoneException) {
        failedText
    } catch (_: PreparationException) {
        failedText
    } catch (error: WriteException) {
        when {
            error is WriteException.NotSignedIn -> R.string.edit_profile_failed_session
            error is WriteException.TryAgain && error.status == 403 -> R.string.edit_profile_failed_forbidden
            else -> failedText
        }
    }

    private val failedText: Int get() = if (isCreating) R.string.onboarding_profile_failed else R.string.edit_profile_failed

    /** What the fields hold, or null after an error was put under each that is wrong. */
    private fun checked(): Draft? {
        nameError = rules.nameError(name)
        bioError = rules.bioError(bio)
        linkErrors = links.mapNotNull { row -> rules.linkError(row.link)?.let { row.id to it } }.toMap()
        if (nameError != null || bioError != null || linkErrors.isNotEmpty()) return null
        return Draft(ComposeRules.trimmed(name), ComposeRules.trimmed(bio), ProfileFormRules.saved(links.map { it.link }))
    }

    /** iOS `EditProfileModel.changes`. A stored link that the rules would write otherwise is left as it is until its row is edited. */
    private fun changes(draft: Draft, seed: NexusUserDetails): Changes {
        val original = seed.links.orEmpty().map { ProfileLinkValue(it.title.uppercase(Locale.ROOT), ComposeRules.trimmed(it.url)) }
        val areRowsEdited = links.map { it.link } != ProfileFormRules.rowsOf(seed)
        return Changes(
            name = draft.name.takeIf { it != ComposeRules.trimmed(seed.name) },
            bio = draft.bio.takeIf { it != ComposeRules.trimmed(seed.bio) },
            links = draft.links.takeIf { areRowsEdited && it != original },
        )
    }

    /** The form is gone for good. A save under way goes on; a picture that no save needs is deleted. */
    fun leave() {
        hasLeft = true
        dropPick()
        cancelCrop()
        if (!isSaving) removePicked()
    }
}

/** What is typed into the "Add link" sheet: each field cut to its limit as it is typed, then checked (iOS `AddLinkDraft`). */
class NewLink internal constructor(private val rules: ProfileFormRules, private val limits: ProfileLimits) {
    var label by mutableStateOf("")
        private set
    var url by mutableStateOf("")
        private set
    var labelError: FieldError? by mutableStateOf(null)
        private set
    var urlError: FieldError? by mutableStateOf(null)
        private set

    val maxLabelUnits: Int get() = limits.linkTitleMaxLength
    val maxUrlUnits: Int get() = limits.linkUrlMaxLength

    val canSave: Boolean get() = rules.newLabelError(label) == null && rules.newUrlError(url) == null

    fun typeLabel(typed: String) {
        label = ProfileFormRules.capped(typed, limits.linkTitleMaxLength)
        labelError = rules.newLabelError(label)
    }

    fun typeUrl(typed: String) {
        url = ProfileFormRules.capped(typed, limits.linkUrlMaxLength)
        urlError = rules.newUrlError(url)
    }
}
