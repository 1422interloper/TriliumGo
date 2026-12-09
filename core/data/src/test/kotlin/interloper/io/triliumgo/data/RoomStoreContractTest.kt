package interloper.io.triliumgo.data

import interloper.io.triliumgo.sync.testing.SyncStoreContract
import interloper.io.triliumgo.sync.testing.TestSyncStore
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomStoreContractTest : SyncStoreContract() {
    override fun newStore(): TestSyncStore = RoomTestStore.inMemory()

    @After
    fun close() = RoomTestStore.closeAll()
}
