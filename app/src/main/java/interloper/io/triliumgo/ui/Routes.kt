package interloper.io.triliumgo.ui

import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable

@Serializable
data class ConnectRoute(val serverUrl: String? = null) : NavKey

@Serializable
data object FirstSyncRoute : NavKey

/** The children of [noteId]; [title] is shown while the note itself loads. */
@Serializable
data class TreeRoute(val noteId: String = "root", val title: String? = null) : NavKey

@Serializable
data class NoteRoute(val noteId: String) : NavKey
