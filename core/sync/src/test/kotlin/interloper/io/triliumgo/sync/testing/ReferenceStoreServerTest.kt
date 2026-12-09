package interloper.io.triliumgo.sync.testing

class ReferenceStoreServerTest : TriliumServerContract() {
    override fun newStore(): TestSyncStore = ReferenceSyncStore()
}
