package app.pubky.compose

import app.pubky.nexus.TimelinePost

/** What a composer writes: iOS `ComposeContext`. */
sealed interface ComposeContext {
    data object Post : ComposeContext

    data class Reply(val parent: TimelinePost) : ComposeContext {
        override fun toString(): String = "Reply(<redacted>)"
    }

    /** With words of its own it is a quote. */
    data class Repost(val original: TimelinePost) : ComposeContext {
        override fun toString(): String = "Repost(<redacted>)"
    }

    /** The next version of one of the viewer's own posts. */
    data class Edit(val post: TimelinePost) : ComposeContext {
        override fun toString(): String = "Edit(<redacted>)"
    }

    /** What a draft of it is filed as; null for an edit, which has none. */
    val draftTarget: ComposerDraft.Target?
        get() = when (this) {
            Post -> ComposerDraft.Target.Post
            is Reply -> ComposerDraft.Target.Reply(parent)
            is Repost -> ComposerDraft.Target.Repost(original)
            is Edit -> null
        }

    companion object {
        fun of(target: ComposerDraft.Target): ComposeContext = when (target) {
            ComposerDraft.Target.Post -> Post
            is ComposerDraft.Target.Reply -> Reply(target.parent)
            is ComposerDraft.Target.Repost -> Repost(target.original)
        }
    }
}
