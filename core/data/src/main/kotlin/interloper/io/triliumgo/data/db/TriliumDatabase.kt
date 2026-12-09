package interloper.io.triliumgo.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/** One database per connected Trilium document. */
@Database(
    entities = [
        SyncRow::class, BlobRow::class, EntityChangeRow::class, ParkedConflictRow::class, SyncStateRow::class,
        NoteEntity::class, BranchEntity::class, AttributeEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
public abstract class TriliumDatabase : RoomDatabase() {
    internal abstract fun syncDao(): SyncDao
    public abstract fun noteDao(): NoteDao

    public companion object {
        public fun open(context: Context, name: String = "trilium.db"): TriliumDatabase =
            Room.databaseBuilder(context.applicationContext, TriliumDatabase::class.java, name).build()

        public fun inMemory(context: Context): TriliumDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, TriliumDatabase::class.java).build()
    }
}
