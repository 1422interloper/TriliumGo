package interloper.io.triliumgo.sync

import android.content.Context

/** Starts and stops background sync; an interface so view models can be tested without WorkManager. */
interface SyncScheduler {
    fun schedule()
    fun cancel()
}

class WorkManagerSyncScheduler(private val context: Context) : SyncScheduler {
    override fun schedule() = SyncWorker.schedule(context)
    override fun cancel() = SyncWorker.cancel(context)
}
