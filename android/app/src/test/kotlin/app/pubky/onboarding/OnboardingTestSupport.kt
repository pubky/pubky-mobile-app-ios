package app.pubky.onboarding

import app.pubky.compose.FakeSocialObjects
import app.pubky.compose.OwnPostsRig
import app.pubky.compose.VIEWER
import app.pubky.nexus.Fixtures
import app.pubky.nexus.NexusHttpRequest
import app.pubky.nexus.NexusHttpResponse
import app.pubky.nexus.NexusTransport
import app.pubky.nexus.bodyStrings
import app.pubky.nexus.notFound
import app.pubky.nexus.ok
import app.pubky.nexus.path
import app.pubky.profile.FakeAvatarTools
import app.pubky.profile.OwnProfile
import app.pubky.profile.ProfileWriteService
import app.pubky.session.FakeSession
import app.pubky.session.SentWrite
import app.pubky.session.SessionHolder
import app.pubky.session.SessionLogin
import app.pubky.social.Follows
import app.pubky.social.SocialWriteService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import java.io.File
import java.io.IOException

internal const val ANA = Fixtures.AUTHOR_A
internal const val BEN = Fixtures.AUTHOR_B
internal const val CAT = Fixtures.AUTHOR_C

/** A Nexus with popular tags and people to follow, which counts what it is asked. */
internal class OnboardingNexus : NexusTransport {
    var labels = listOf("bitcoin", "keys", "pubky")
    var ids = listOf(ANA, BEN)
    var followed = emptySet<String>()
    var tags = emptyMap<String, List<String>>()

    /** Those `by_ids` has no profile for. */
    var unknown = emptySet<String>()

    /** Run before each answer: throw here, or wait. */
    var before: suspend (NexusHttpRequest) -> Unit = {}
    val requests = mutableListOf<NexusHttpRequest>()

    fun requestsTo(path: String) = requests.filter { it.path == path }

    private fun user(id: String): String {
        val labels = tags[id].orEmpty().joinToString(",") { """{"label":"$it","taggers":["$ANA"],"taggers_count":1}""" }
        return Fixtures.userJson(id, "User ${id.take(4)}").replace("\"tags\":[]", "\"tags\":[$labels]")
            .replace("\"following\":false", "\"following\":${id in followed}")
    }

    override suspend fun execute(request: NexusHttpRequest): NexusHttpResponse {
        requests += request
        before(request)
        return when (request.path) {
            "/v1/tags/hot" -> ok(labels.joinToString(",", "[", "]") { """{"label":"$it","taggers_id":["$ANA"],"tagged_count":5,"taggers_count":1}""" })
            "/v1/stream/users/ids" -> ok(ids.joinToString(",", "[", "]") { "\"$it\"" })
            "/v1/stream/users" -> ok(ids.joinToString(",", "[", "]", transform = ::user))
            // In another order than asked for, which the reader has to restore.
            "/v1/stream/users/by_ids" -> ok(request.bodyStrings("user_ids").reversed().filterNot { it in unknown }.joinToString(",", "[", "]", transform = ::user))
            else -> notFound
        }
    }

    companion object {
        val OFFLINE: suspend (NexusHttpRequest) -> Unit = { throw IOException("no route to host") }
    }
}

/** One login's onboarding over a made-up homeserver and [nexus], with everything between them the app's. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OnboardingRig(test: TestScope, directory: File) {
    val nexus = OnboardingNexus()
    val own = OwnPostsRig(directory, UnconfinedTestDispatcher(test.testScheduler), nexus)
    val session = FakeSession(VIEWER).apply { text = { stored[it] } }
    val holder = SessionHolder()
    val login: SessionLogin = holder.install(session)
    val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(test.testScheduler))
    private val objects = FakeSocialObjects()
    val follows = Follows(SocialWriteService(holder, login, objects), own.reader, scope)
    val arrival = Arrival()
    var finished = 0
    private val profile = OwnProfile(ProfileWriteService(holder, login, objects), own.reader, own.posts.profile, scope, FakeAvatarTools()) {}
    val interests = InterestsModel(own.reader, scope, tagLength = 20, objects::tagLabel)
    val suggestions = SuggestionsModel(own.reader, follows, scope)

    fun onboarding(saved: OnboardingSnapshot? = null, hasProfile: Boolean = false) = Onboarding(
        own.reader, follows, profile, InterestsModel(own.reader, scope, tagLength = 20, FakeSocialObjects()::tagLabel), arrival, scope, saved, hasProfile,
    ) { finished += 1 }

    /** The writes of a profile, and whom a follow was sent for, in order. */
    val profileWrites get() = session.writes.count { it.url == PROFILE }
    val followWrites get() = session.writes.map { it.url }.filter { it.startsWith(FOLLOW) }.map { it.removePrefix(FOLLOW) }

    /** The homeserver answers a follow of any of [pubkys], or of anybody, only once this is completed. */
    fun holdFollows(vararg pubkys: String): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        session.beforeWrite = { if (it.isFollowOf(*pubkys)) gate.await() }
        return gate
    }

    companion object {
        const val PROFILE = "fake://$VIEWER/profile"
        const val FOLLOW = "fake://$VIEWER/follow/"

        fun SentWrite.isFollowOf(vararg pubkys: String) = url.startsWith(FOLLOW) && (pubkys.isEmpty() || url.removePrefix(FOLLOW) in pubkys)
    }
}
