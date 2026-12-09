package interloper.io.triliumgo.account

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.security.SecretStore
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.net.SyncException
import interloper.io.triliumgo.sync.net.SyncHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException

/** The Trilium server and document this phone syncs with. */
data class Account(val serverUrl: String, val documentId: String, val syncVersion: Int)

/** What a server answered before connecting, for the line under the URL field. */
sealed interface ServerProbe {
    data class Compatible(val syncVersion: Int) : ServerProbe

    /** Speaks a sync version we have not tested; connecting is allowed after a warning. */
    data class Untested(val syncVersion: Int) : ServerProbe

    /** A Trilium server with no document yet: finish its setup in a browser first. */
    data object NotSetUp : ServerProbe
    data class Unreachable(val message: String) : ServerProbe
    data object InvalidUrl : ServerProbe
}

sealed interface ConnectResult {
    data class Connected(val account: Account) : ConnectResult
    data class Failed(val reason: SyncException.Reason?, val message: String) : ConnectResult
}

interface AccountRepository {
    val account: Flow<Account?>
    suspend fun probe(url: String): ServerProbe

    /** Uses [password] once to fetch the document secret; only the secret is kept. */
    suspend fun connect(url: String, password: String, totpCode: String?): ConnectResult

    suspend fun documentSecret(): String?

    /** Forgets the server and the secret, and empties the local database. */
    suspend fun disconnect()
}

class DefaultAccountRepository(
    private val dataStore: DataStore<Preferences>,
    private val secrets: SecretStore,
    private val database: TriliumDatabase,
    private val httpClient: OkHttpClient,
) : AccountRepository {
    override val account: Flow<Account?> = dataStore.data.map { prefs ->
        val url = prefs[SERVER_URL] ?: return@map null
        val documentId = prefs[DOCUMENT_ID] ?: return@map null
        Account(url, documentId, prefs[SYNC_VERSION] ?: SyncConstants.TESTED_SYNC_VERSIONS.max())
    }

    override suspend fun probe(url: String): ServerProbe {
        val base = ServerUrls.normalize(url) ?: return ServerProbe.InvalidUrl
        return try {
            val status = SyncHttpClient(base, httpClient).setupStatus()
            when {
                !status.isInitialized -> ServerProbe.NotSetUp
                status.syncVersion in SyncConstants.TESTED_SYNC_VERSIONS -> ServerProbe.Compatible(status.syncVersion)
                else -> ServerProbe.Untested(status.syncVersion)
            }
        } catch (e: IOException) {
            ServerProbe.Unreachable(e.message ?: e.javaClass.simpleName)
        } catch (e: SerializationException) {
            ServerProbe.Unreachable("That address answered, but not like a Trilium server")
        }
    }

    override suspend fun connect(url: String, password: String, totpCode: String?): ConnectResult {
        val base = ServerUrls.normalize(url) ?: return ConnectResult.Failed(null, "That doesn't look like a server address")
        val client = SyncHttpClient(base, httpClient)
        return try {
            val status = client.setupStatus()
            if (!status.isInitialized) {
                return ConnectResult.Failed(SyncException.Reason.SERVER_NOT_SET_UP, "This Trilium server has no notes yet. Finish its setup in a browser first.")
            }
            val seed = client.fetchSyncSeed(password, totpCode?.takeIf { it.isNotBlank() })
            val account = Account(base.toString(), seed.documentId, status.syncVersion)

            val previous = this.account.first()
            if (previous != null && previous.documentId != account.documentId) clearDatabase()
            secrets.write(DOCUMENT_SECRET, seed.documentSecret)
            dataStore.edit {
                it[SERVER_URL] = account.serverUrl
                it[DOCUMENT_ID] = account.documentId
                it[SYNC_VERSION] = account.syncVersion
            }
            ConnectResult.Connected(account)
        } catch (e: SyncException) {
            ConnectResult.Failed(e.reason, e.message ?: "The server refused to connect")
        } catch (e: IOException) {
            ConnectResult.Failed(null, "Couldn't reach the server: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: SerializationException) {
            ConnectResult.Failed(null, "That address answered, but not like a Trilium server")
        }
    }

    override suspend fun documentSecret(): String? = secrets.read(DOCUMENT_SECRET)

    override suspend fun disconnect() {
        secrets.delete(DOCUMENT_SECRET)
        dataStore.edit {
            it.remove(SERVER_URL)
            it.remove(DOCUMENT_ID)
            it.remove(SYNC_VERSION)
        }
        clearDatabase()
    }

    private suspend fun clearDatabase() = withContext(Dispatchers.IO) { database.clearAllTables() }

    private companion object {
        val SERVER_URL = stringPreferencesKey("account.serverUrl")
        val DOCUMENT_ID = stringPreferencesKey("account.documentId")
        val SYNC_VERSION = intPreferencesKey("account.syncVersion")
        const val DOCUMENT_SECRET = "documentSecret"
    }
}

object ServerUrls {
    /**
     * Turns what the user typed into a base URL whose path ends in "/", so API paths resolve under
     * it ("notes.example.com/trilium" becomes "https://notes.example.com/trilium/"). HTTPS is
     * assumed when no scheme is given.
     */
    fun normalize(input: String): HttpUrl? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val url = withScheme.toHttpUrlOrNull() ?: return null
        if (url.host.isEmpty()) return null
        val path = url.encodedPath.let { if (it.endsWith("/")) it else "$it/" }
        return url.newBuilder().encodedPath(path).query(null).fragment(null).build()
    }

    /** Plain HTTP to anything but this device or a private network sends the secret in the clear. */
    fun isInsecure(url: HttpUrl): Boolean {
        if (url.isHttps) return false
        val host = url.host
        return !(host == "localhost" || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") ||
            Regex("""^172\.(1[6-9]|2\d|3[01])\..*""").matches(host) || host.endsWith(".local"))
    }
}
