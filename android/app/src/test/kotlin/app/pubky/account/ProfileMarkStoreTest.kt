package app.pubky.account

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The file itself; what the marks do is in [AccountEngineProfileTest]. */
class ProfileMarkStoreTest {
    @get:Rule
    val disk = TemporaryFolder()

    @Test
    fun aMarkALaterBuildWroteSomethingIntoStillCounts() = runBlocking {
        fun store() = ProfileMarkStore(disk.root, Dispatchers.IO)
        store().mark("ada")
        val file = checkNotNull(disk.root.listFiles()).single()
        file.writeText("later")
        assertTrue(store().isMarked("ada"))
        store().mark("ada")
        assertEquals("and is not written over", "later", file.readText())
    }
}
