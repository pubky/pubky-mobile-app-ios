package app.pubky.notifications

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The file itself; what the marks do is in [NotificationsLastReadTest] and [NotificationsAccountTest]. */
class LastReadStoreTest {
    @get:Rule
    val disk = TemporaryFolder()

    @Test
    fun aFieldAddedByALaterBuildIsIgnored() = runBlocking {
        fun saved() = LastReadStore(disk.root, Dispatchers.IO).of("ada")
        saved().write(7)
        val file = checkNotNull(disk.root.listFiles()).single()
        file.writeText(file.readText().replaceFirst("{", "{\"later\":[1],"))
        assertEquals(7L, saved().read())
    }
}
