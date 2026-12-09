package interloper.io.triliumgo.sync.testing

class ReferenceStoreContractTest : SyncStoreContract() {
    override fun newStore(): TestSyncStore = ReferenceSyncStore()
}
