package interloper.io.triliumgo

import interloper.io.triliumgo.account.Account
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.account.ConnectResult
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.security.SecretStore
import interloper.io.triliumgo.sync.SyncScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FakeSecretStore : SecretStore {
    val values = mutableMapOf<String, String>()
    override suspend fun read(name: String) = values[name]
    override suspend fun write(name: String, value: String) { values[name] = value }
    override suspend fun delete(name: String) { values.remove(name) }
}

class FakeScheduler : SyncScheduler {
    var scheduled = 0
    var cancelled = 0
    override fun schedule() { scheduled++ }
    override fun cancel() { cancelled++ }
}

class FakeAccounts(
    var probeResult: ServerProbe = ServerProbe.Compatible(41),
    var connectResult: ConnectResult = ConnectResult.Connected(Account("https://notes.example.com/", "doc1", 41)),
) : AccountRepository {
    private val current = MutableStateFlow<Account?>(null)
    override val account: StateFlow<Account?> = current
    val probed = mutableListOf<String>()
    val connects = mutableListOf<Triple<String, String, String?>>()

    override suspend fun probe(url: String): ServerProbe = probeResult.also { probed += url }

    override suspend fun connect(url: String, password: String, totpCode: String?): ConnectResult {
        connects += Triple(url, password, totpCode)
        return connectResult.also { if (it is ConnectResult.Connected) current.value = it.account }
    }

    override suspend fun documentSecret(): String? = null
    override suspend fun disconnect() { current.value = null }
}
