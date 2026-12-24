package app.pubky.compose

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.pubky.attachments.AttachmentTools
import app.pubky.attachments.LegacyFileDeletion
import app.pubky.bookmarks.BookmarkStore
import app.pubky.bookmarks.Bookmarks
import app.pubky.collections.CollectionCuration
import app.pubky.collections.CollectionWrites
import app.pubky.collections.CoverPicker
import app.pubky.deletion.AccountDeletion
import app.pubky.home.COLLECTION
import app.pubky.nexus.NexusReader
import app.pubky.nexus.TimelinePost
import app.pubky.onboarding.Arrival
import app.pubky.onboarding.InterestsModel
import app.pubky.onboarding.Onboarding
import app.pubky.onboarding.OnboardingSnapshot
import app.pubky.profile.AvatarTools
import app.pubky.profile.OwnProfile
import app.pubky.profile.ProfileWrites
import app.pubky.session.SessionLogin
import app.pubky.social.Follows
import app.pubky.social.SocialWrites
import app.pubky.social.Tagging
import app.pubky.support.Support
import app.pubky.support.SupportService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * What a login writes with: the one composer that can be open, the notice after it, the deletions, the [follows], the [tagging], the [bookmarks], the [collections] and the
 * changes to the viewer's own [profile]. iOS's `ComposePresenter`,
 * `PublishNoticeCenter`, `FollowModel`, `TagModel`, `BookmarkModel`, `ProfileStatusModel` and what starts `DeletedPostsModel.delete`. Part of the
 * login's [app.pubky.Feed], and over with it ([end]).
 *
 * It lives in [scope], which outlives the activity: a rebuilt activity finds the composer as it was, also one that is publishing, so
 * nothing of it is in the activity's saved state. Only the end of the process ends it, and what is left then is the draft
 * ([saveDraft], whenever the app leaves the foreground), which the next process opens again ([restore]). On the main thread.
 */
class Composers(
    private val writes: PostWrites,
    private val reader: NexusReader,
    private val ownPosts: OwnPosts,
    store: ComposerDraftStore,
    private val scope: CoroutineScope,
    social: SocialWrites,
    profileWrites: ProfileWrites,
    /** Null attaches nothing. */
    private val tools: AttachmentTools? = null,
    /** Null leaves the viewer's picture as it is. */
    avatars: AvatarTools? = null,
    /** Null leaves the files of a deleted post. */
    private val files: LegacyFileDeletion? = null,
    /** Null saves nothing. */
    bookmarkStore: BookmarkStore? = null,
    /** Null, or without bookmarks, leaves the viewer's collections as they are. */
    collectionWrites: CollectionWrites? = null,
    /** Null sends nothing to Pubky's support desk, and shows no way to. */
    support: SupportService? = null,
    /** "Delete Account"; null where nobody can. */
    val accountDeletion: AccountDeletion? = null,
) {
    /** Makes those of a feed, of which there is one for each login. */
    fun interface Factory {
        fun composers(reader: NexusReader, ownPosts: OwnPosts, login: SessionLogin): Composers
    }

    /** Whom the viewer follows and stops following. */
    val follows = Follows(social, reader, scope)

    /** The viewer's tags on posts and profiles. */
    val tagging = Tagging(ownPosts.tags, reader, social, scope, writes::storedLabel)

    /** What the viewer saved, privately. */
    val bookmarks: Bookmarks? = bookmarkStore?.let { Bookmarks(it, reader, scope) }

    /** What the viewer does to their collections. */
    val collections: CollectionCuration? = collectionWrites?.let { writer ->
        bookmarks?.let {
            CollectionCuration(writer, writes::delete, reader, ownPosts, it, scope, tools?.let(::CoverPicker)) {
                if (!hasEnded) notice = PublishNotice(PublishNotice.Kind.COLLECTION, someTagsFailed = false, target = null)
            }
        }
    }

    /** What the viewer changes in their own profile. */
    val profile = OwnProfile(profileWrites, reader, ownPosts.profile, scope, avatars) {
        if (!hasEnded) notice = PublishNotice(PublishNotice.Kind.PROFILE, someTagsFailed = false, target = null)
    }

    /** The onboarding of the login's account, which has no profile, or had none when the app was killed ([saved]). */
    internal fun onboarding(arrival: Arrival, saved: OnboardingSnapshot?, hasProfile: Boolean, onFinish: () -> Unit) =
        Onboarding(reader, follows, profile, InterestsModel(reader, scope, writes.limits.tagLength, writes::storedLabel), arrival, scope, saved, hasProfile, onFinish)

    /** The forms to Pubky's support desk. */
    val support = support?.let { Support(it, reader, ownPosts.profile, scope) }

    private val drafts = ComposerDrafts(store, reader, scope)

    /** The composer on screen. */
    var open: ComposerModel? by mutableStateOf(null)
        private set

    /** What was published last, until it is dismissed. */
    var notice: PublishNotice? by mutableStateOf(null)
        private set

    /** Names the last deletion the homeserver accepted, until it is told ([dismissDeletion]); every one has another. */
    var deletion: String? by mutableStateOf(null)
        private set

    private var restoring: Job? = null
    private var hasEnded = false

    /**
     * Opens the composer that was open when the last process was left, with what was typed. Once: the first call decides, and one that is
     * open by then stays.
     */
    fun restore() {
        if (restoring != null) return
        restoring = scope.launch {
            val draft = drafts.read()?.takeIf { it.hasContent } ?: return@launch
            open(ComposeContext.of(draft.target), draft)
        }
    }

    /** Opens a composer, unless one is open. While the draft is still being read it waits: a new composer would write over it. */
    fun start(context: ComposeContext) {
        restore()
        val read = checkNotNull(restoring)
        if (read.isCompleted) {
            open(context, draft = null)
        } else {
            scope.launch {
                read.join()
                open(context, draft = null)
            }
        }
    }

    private fun open(context: ComposeContext, draft: ComposerDraft?) {
        if (open != null || hasEnded || !reader.isOpen) return
        // The draft was still being read when the user deleted it, or the card is of a copy older than the deletion.
        if (context is ComposeContext.Edit && ownPosts.deleted.takesNoEdit(context.post.id)) return
        open = ComposerModel(context, writes, reader, ownPosts, scope, drafts, draft, tools) { published ->
            open = null
            notice = PublishNotice.of(published, context)
        }
    }

    /** The user has closed the composer. */
    fun close() {
        open?.end()
        open = null
    }

    /** The app leaves the foreground. */
    fun saveDraft() {
        open?.saveDraft()
    }

    /** [shown] goes, unless a newer one has taken its place. */
    fun dismiss(shown: PublishNotice) {
        if (notice == shown) notice = null
    }

    /**
     * Deletes [post] ([DeletedPosts.delete]), which the user has confirmed. Whether it began; then it is shown as deleted already. It runs in
     * [scope]: leaving the screen or rotating does not stop it. The old [files] go last, when all there is to see of it is done.
     *
     * Not while the post's own edit is open: that may be on its way, and stored after the deletion it would bring the post back. The composer
     * covers every card and stays until its answer is in, so nobody meets this. The other way round, [open] opens no edit of a deleted post.
     * Neither knows of a request whose answer was lost, which the homeserver may carry out late.
     *
     * Not a collection: that waits for its other writes ([CollectionCuration.delete]).
     */
    fun delete(post: TimelinePost): Boolean {
        val edited = (open?.context as? ComposeContext.Edit)?.post?.id
        if (hasEnded || edited == post.id || post.details.kind == COLLECTION || !ownPosts.deleted.canDelete(post)) return false
        // At once, so that the post is gone before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!ownPosts.deleted.delete(post, writes::delete)) return@launch
            if (!hasEnded) deletion = UUID.randomUUID().toString()
            // One that stays as a placeholder keeps them.
            if (ownPosts.deleted.hides(post)) files?.deleteFiles(post)
        }
        return true
    }

    /** [told] is done with, unless a newer one has taken its place. */
    fun dismissDeletion(told: String) {
        if (deletion == told) deletion = null
    }

    /** The login has ended: its composer closes, and nothing opens or is told any more. The files of what it published go too. */
    fun end() {
        hasEnded = true
        close()
        notice = null
        deletion = null
        profile.end()
        bookmarks?.end()
        collections?.end()
        support?.end()
        ownPosts.deleteFiles()
        ownPosts.profile.end()
    }
}
