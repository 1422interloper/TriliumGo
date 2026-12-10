package interloper.io.triliumgo.sync

import interloper.io.triliumgo.account.Account
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.sync.engine.SyncEngine
import interloper.io.triliumgo.sync.engine.SyncProgress
import interloper.io.triliumgo.sync.engine.SyncResult
import interloper.io.triliumgo.sync.net.SyncException
import interloper.io.triliumgo.sync.net.SyncHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.time.Clock
import java.time.Instant

/** What the sync badge and the first-sync screen show. */
sealed interface SyncState {
    data object Idle : SyncState
    data class Running(val progress: SyncProgress) : SyncState
    data class Done(val result: SyncResult, val at: Instant) : SyncState
    data class Failed(val reason: SyncException.Reason?, val message: String, val at: Instant) : SyncState {
        /** The secret or password no longer works: the user must connect again. */
        val needsReconnect: Boolean get() = reason == SyncException.Reason.WRONG_PASSWORD || reason == SyncException.Reason.WRONG_DOCUMENT
    }
}

/**
 * Runs sync for the connected account. One engine per account; concurrent calls (pull-to-refresh
 * during a background sync) wait for the running one and then sync again.
 */
class SyncManager(
    private val accounts: AccountRepository,
    private val store: RoomSyncStore,
    private val httpClient: OkHttpClient,
    private val clock: Clock = Clock.systemUTC(),
    /** Outlives screens: leaving the first-sync screen must not cancel the sync it started. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private val lock = Mutex()
    private var engine: Pair<Pair<Account, String>, SyncEngine>? = null
    private var requested: Job? = null

    /** Starts a sync in the background unless one the UI asked for is already running. */
    fun requestSync(): Job = synchronized(this) {
        requested?.takeIf { it.isActive } ?: scope.launch { sync() }.also { requested = it }
    }

    suspend fun sync(): SyncState = lock.withLock {
        val account = accounts.account.first()
            ?: return@withLock fail(null, "Not connected to a Trilium server")
        val secret = accounts.documentSecret()
            ?: return@withLock fail(SyncException.Reason.WRONG_PASSWORD, "The sync secret is missing. Connect again.")
        val engine = engineFor(account, secret)

        try {
            coroutineScope {
                val progress = launch { engine.progress.collect { _state.value = SyncState.Running(it) } }
                val result = engine.sync()
                progress.cancel()
                SyncState.Done(result, clock.instant()).also { _state.value = it }
            }
        } catch (e: SyncException) {
            fail(e.reason, e.message ?: "The server refused to sync")
        } catch (e: IOException) {
            fail(null, "Couldn't reach the server: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun engineFor(account: Account, secret: String): SyncEngine {
        val key = account to secret // a new secret after reconnecting needs a new engine
        engine?.let { (cached, existing) -> if (cached == key) return existing }
        val client = SyncHttpClient(account.serverUrl.toHttpUrl(), httpClient)
        return SyncEngine(client, store, secret, account.syncVersion).also { engine = key to it }
    }

    private fun fail(reason: SyncException.Reason?, message: String): SyncState.Failed =
        SyncState.Failed(reason, message, clock.instant()).also { _state.value = it }
}
