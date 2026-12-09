package interloper.io.triliumgo.data

import interloper.io.triliumgo.sync.testing.TestSyncStore
import interloper.io.triliumgo.sync.testing.TriliumServerContract
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The real-server scenarios with real SQLite underneath. */
@RunWith(RobolectricTestRunner::class)
class RoomStoreServerTest : TriliumServerContract() {
    override fun newStore(): TestSyncStore = RoomTestStore.inMemory()

    @After
    fun close() = RoomTestStore.closeAll()
}
