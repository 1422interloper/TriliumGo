package interloper.io.triliumgo.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import interloper.io.triliumgo.account.AccountRepository
import interloper.io.triliumgo.account.DefaultAccountRepository
import interloper.io.triliumgo.data.db.NoteDao
import interloper.io.triliumgo.data.db.TriliumDatabase
import interloper.io.triliumgo.data.edit.NoteWriter
import interloper.io.triliumgo.data.sync.RoomSyncStore
import interloper.io.triliumgo.security.KeystoreSecretStore
import interloper.io.triliumgo.security.SecretStore
import interloper.io.triliumgo.sync.SyncManager
import interloper.io.triliumgo.sync.SyncScheduler
import interloper.io.triliumgo.sync.WorkManagerSyncScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

/** Work that must outlive any screen: syncs, and saves started as an editor closes. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

private val Context.settings: DataStore<Preferences> by preferencesDataStore(name = "settings")

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton
    fun dataStore(@ApplicationContext context: Context): DataStore<Preferences> = context.settings

    @Provides @Singleton
    fun secretStore(dataStore: DataStore<Preferences>): SecretStore = KeystoreSecretStore(dataStore)

    @Provides @Singleton
    fun database(@ApplicationContext context: Context): TriliumDatabase = TriliumDatabase.open(context)

    @Provides
    fun noteDao(database: TriliumDatabase): NoteDao = database.noteDao()

    @Provides @Singleton
    fun syncStore(database: TriliumDatabase): RoomSyncStore = RoomSyncStore(database)

    @Provides @Singleton
    fun noteWriter(database: TriliumDatabase, store: RoomSyncStore): NoteWriter = NoteWriter(database, store)

    @Provides @Singleton @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides @Singleton
    fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        // The first pull can return large pages; give them time on a slow connection.
        .readTimeout(2, TimeUnit.MINUTES)
        .build()

    @Provides @Singleton
    fun accounts(dataStore: DataStore<Preferences>, secrets: SecretStore, database: TriliumDatabase, httpClient: OkHttpClient): AccountRepository =
        DefaultAccountRepository(dataStore, secrets, database, httpClient)

    @Provides @Singleton
    fun syncScheduler(@ApplicationContext context: Context): SyncScheduler = WorkManagerSyncScheduler(context)

    @Provides @Singleton
    fun syncManager(
        accounts: AccountRepository,
        store: RoomSyncStore,
        httpClient: OkHttpClient,
        @ApplicationScope scope: CoroutineScope,
    ): SyncManager = SyncManager(accounts, store, httpClient, scope = scope)
}
