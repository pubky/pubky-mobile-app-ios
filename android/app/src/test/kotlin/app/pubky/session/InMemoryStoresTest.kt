package app.pubky.session

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InMemoryStoresTest {
    private val failure = StoreFailure(StoreFailure.Source.KEYSTORE, "Fake")

    @Test
    fun theSessionStoreHoldsOneRecordAndFailsOnceWhenAsked() = runBlocking {
        val store = InMemorySessionStore()
        store.nextWriteFailure = failure
        assertThrows(SessionStoreException::class.java) { runBlocking { store.write(testSession) } }
        assertEquals(SessionRead.Absent, store.read())
        store.write(testSession)
        store.nextRead = SessionRead.Unavailable(failure)
        assertEquals(SessionRead.Unavailable(failure), store.read())
        assertEquals(SessionRead.Supported(testSession), store.read())
        store.delete()
        assertEquals(SessionRead.Absent, store.read())
    }

    @Test
    fun thePendingFlowStoreHoldsOneRecordAndFailsOnceWhenAsked() = runBlocking {
        val store = InMemoryPendingFlowStore(testPendingFlow)
        store.nextDeleteFailure = failure
        assertThrows(SessionStoreException::class.java) { runBlocking { store.delete() } }
        assertEquals(PendingFlowRead.Found(testPendingFlow), store.read())
        store.delete()
        assertEquals(PendingFlowRead.Absent, store.read())
    }
}
