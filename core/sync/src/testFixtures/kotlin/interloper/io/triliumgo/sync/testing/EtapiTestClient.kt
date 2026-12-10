package interloper.io.triliumgo.sync.testing

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody

/** Minimal ETAPI client for seeding a test server with content the server hashes itself. */
class EtapiTestClient(baseUrl: String, password: String) {
    private val root: HttpUrl = baseUrl.trimEnd('/').plus("/etapi/").toHttpUrl()
    private val http = OkHttpClient()
    private val json = "application/json".toMediaType()
    private val token: String = call("POST", "auth/login", buildJsonObject { put("password", password) }.toString().toRequestBody(json), auth = false)
        .jsonObject["authToken"]!!.jsonPrimitive.content

    /** Creates a note under [parentNoteId]; returns `{note, branch}`. */
    fun createNote(parentNoteId: String, title: String, type: String, content: String, mime: String? = null): JsonObject =
        post("create-note", buildJsonObject {
            put("parentNoteId", parentNoteId); put("title", title); put("type", type); put("content", content)
            if (mime != null) put("mime", mime)
        })

    fun noteId(created: JsonObject): String = created["note"]!!.jsonObject["noteId"]!!.jsonPrimitive.content

    fun putBinaryContent(noteId: String, bytes: ByteArray) {
        call("PUT", "notes/$noteId/content", bytes.toRequestBody("application/octet-stream".toMediaType()))
    }

    fun putContent(noteId: String, content: String) {
        call("PUT", "notes/$noteId/content", content.toRequestBody("text/plain".toMediaType()))
    }

    fun addAttribute(noteId: String, type: String, name: String, value: String, isInheritable: Boolean = false): JsonObject =
        post("attributes", buildJsonObject {
            put("noteId", noteId); put("type", type); put("name", name); put("value", value); put("isInheritable", isInheritable)
        })

    fun addBranch(noteId: String, parentNoteId: String, prefix: String?): JsonObject =
        post("branches", buildJsonObject { put("noteId", noteId); put("parentNoteId", parentNoteId); put("prefix", prefix) })

    fun addAttachment(ownerId: String, title: String, content: String): JsonObject =
        post("attachments", buildJsonObject {
            put("ownerId", ownerId); put("role", "file"); put("mime", "text/plain"); put("title", title); put("content", content)
        })

    fun createRevision(noteId: String) {
        call("POST", "notes/$noteId/revision", "{}".toRequestBody(json))
    }

    fun patchNote(noteId: String, title: String) {
        call("PATCH", "notes/$noteId", buildJsonObject { put("title", title) }.toString().toRequestBody(json))
    }

    fun deleteNote(noteId: String) {
        call("DELETE", "notes/$noteId", null)
    }

    fun getNote(noteId: String): JsonObject = call("GET", "notes/$noteId", null).jsonObject

    fun getContent(noteId: String): String = raw("GET", "notes/$noteId/content", null)

    private fun post(path: String, body: JsonObject): JsonObject = call("POST", path, body.toString().toRequestBody(json)).jsonObject

    private fun call(method: String, path: String, body: RequestBody?, auth: Boolean = true) =
        raw(method, path, body, auth).let { if (it.isBlank()) JsonObject(emptyMap()) else kotlinx.serialization.json.Json.parseToJsonElement(it) }

    private fun raw(method: String, path: String, body: RequestBody?, auth: Boolean = true): String {
        val request = Request.Builder().url(root.resolve(path)!!).method(method, body)
            .apply { if (auth) header("Authorization", token) }
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body.string()
            check(response.isSuccessful) { "ETAPI $method $path failed: ${response.code} $text" }
            return text
        }
    }
}
