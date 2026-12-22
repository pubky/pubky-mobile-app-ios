package app.pubky.preferences

import androidx.compose.runtime.snapshots.Snapshot
import app.pubky.preferences.ViewerPreferencesState.Known
import app.pubky.preferences.ViewerPreferencesState.NotKnown
import app.pubky.preferences.ViewerPreferencesState.Unavailable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PreferencesPolicyTest {
    private val state = MutableStateFlow<ViewerPreferencesState>(NotKnown)

    private fun known(blurs: Boolean, vararg mutes: String) = Known("pubky", blurs, mutes.toSet(), isFresh = true, confirmsLinks = blurs)

    @Test
    fun itAnswersWhatIsKnown() = runTest {
        state.value = known(blurs = false, "muted")
        val policy = PreferencesPolicy(state, backgroundScope)
        assertFalse(policy.blursModerated)
        assertFalse(policy.confirmsLinks)
        assertEquals(setOf("muted"), policy.mutedAuthors)
        state.value = known(blurs = true, "muted", "another")
        runCurrent()
        assertTrue(policy.blursModerated)
        assertEquals(setOf("muted", "another"), policy.mutedAuthors)
    }

    @Test
    fun itBlursAndAsksWhileNothingIsKnown() = runTest {
        val policy = PreferencesPolicy(state, backgroundScope)
        for (unknown in listOf(NotKnown, Unavailable)) {
            state.value = known(blurs = false, "muted")
            runCurrent()
            assertFalse(policy.blursModerated)
            state.value = unknown
            runCurrent()
            assertTrue("$unknown", policy.blursModerated)
            assertTrue("$unknown", policy.confirmsLinks)
            assertEquals("$unknown", emptySet<String>(), policy.mutedAuthors)
        }
    }

    /** Compose draws again only what read snapshot state. */
    @Test
    fun aReaderIsToldOfAChange() = runTest {
        val policy = PreferencesPolicy(state, backgroundScope)
        val read = mutableSetOf<Any>()
        Snapshot.observe(readObserver = { read.add(it) }) { policy.blursModerated }
        val changed = mutableSetOf<Any>()
        val observer = Snapshot.registerApplyObserver { objects, _ -> changed.addAll(objects) }
        try {
            state.value = known(blurs = false)
            runCurrent()
            Snapshot.sendApplyNotifications()
        } finally {
            observer.dispose()
        }
        assertTrue(read.isNotEmpty() && changed.containsAll(read))
    }
}
