/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import androidx.annotation.StringRes
import app.opentv.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Debug-only, account-level interoperability test. Never accesses app databases or
 * writes provider credentials, account/profile identifiers, history or device IDs.
 * The test is intentionally sequential; conflict resolution is not implemented.
 */
internal object GoogleDriveFileProbe {
    enum class Action { CREATE, READ, UPDATE }
    enum class Writer(val wire: String) { ANDROID("android"), TV("tv") }
    class Result(val action: Action, val revision: Int, val marker: String, val writer: Writer)

    private const val FOLDER = "OpenTV Sync"
    private const val FILE = "otv-gse-test.json"
    private const val FOLDER_TYPE = "application/vnd.google-apps.folder"
    private const val FILE_TYPE = "application/json"
    private const val PROPERTY = "otvGseProbe"
    private const val FOLDER_TAG = "folder-v1"
    private const val FILE_TAG = "interop-v1"
    private const val KIND = "opentv-gse-interop"
    private const val FIELDS = "id,name,mimeType,ownedByMe,trashed,appProperties"
    private val files = "https://www.googleapis.com/drive/v3/files".toHttpUrl()
    private val uploads = "https://www.googleapis.com/upload/drive/v3/files".toHttpUrl()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val idPattern = Regex("[A-Za-z0-9_-]{1,256}")
    private val markerPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    private data class Payload(val revision: Int, val marker: String, val writer: Writer) {
        fun json(): JSONObject = JSONObject()
            .put("kind", KIND)
            .put("schema", 1)
            .put("revision", revision)
            .put("marker", marker)
            .put("writer", writer.wire)
    }

    suspend fun run(
        http: OkHttpClient,
        accessToken: String,
        action: Action,
        writer: Writer,
    ): Result {
        // No automatic creation from TV: otherwise an invisible cross-client file could
        // be mistaken for an absent file and the interoperability test would be invalid.
        if (action == Action.CREATE && writer != Writer.ANDROID) fail(R.string.gse_file_missing)
        val drive = Drive(http, accessToken)
        val folder = drive.find("root", FOLDER, FOLDER_TYPE, FOLDER_TAG)
            ?: if (action == Action.CREATE) drive.createFolder()
            else fail(R.string.gse_folder_missing)
        val existing = drive.find(folder, FILE, FILE_TYPE, FILE_TAG)
        val payload = when (action) {
            Action.CREATE -> {
                if (existing != null) fail(R.string.gse_file_exists)
                val expected = newPayload(1, writer)
                val fileId = drive.createFile(folder, expected)
                drive.verify(fileId, expected)
            }
            Action.READ -> drive.read(existing ?: fail(R.string.gse_file_missing))
            Action.UPDATE -> {
                val fileId = existing ?: fail(R.string.gse_file_missing)
                val current = drive.read(fileId)
                if (current.revision >= 1_000_000) fail(R.string.gse_file_invalid)
                val expected = newPayload(current.revision + 1, writer)
                drive.update(fileId, expected)
                drive.verify(fileId, expected)
            }
        }
        return Result(action, payload.revision, payload.marker, payload.writer)
    }

    private fun newPayload(revision: Int, writer: Writer) =
        Payload(revision, UUID.randomUUID().toString(), writer)

    private fun fail(@StringRes reason: Int): Nothing =
        throw GoogleDriveAuthorizationProbe.Failure(reason)

    private fun parseObject(text: String): JSONObject =
        try { JSONObject(text) } catch (_: JSONException) { fail(R.string.gse_file_invalid) }

    private fun parsePayload(text: String): Payload {
        val obj = parseObject(text)
        if (obj.length() != 5 || obj.opt("kind") != KIND || obj.opt("schema") != 1) {
            fail(R.string.gse_file_invalid)
        }
        val revision = obj.opt("revision") as? Int ?: fail(R.string.gse_file_invalid)
        val marker = obj.opt("marker") as? String ?: fail(R.string.gse_file_invalid)
        val writer = Writer.entries.firstOrNull { it.wire == obj.opt("writer") }
            ?: fail(R.string.gse_file_invalid)
        if (revision !in 1..1_000_000 || !markerPattern.matches(marker)) fail(R.string.gse_file_invalid)
        return Payload(revision, marker, writer)
    }

    private fun metadata(parent: String, name: String, mime: String, tag: String) = JSONObject()
        .put("name", name)
        .put("mimeType", mime)
        .put("parents", JSONArray().put(parent))
        .put("appProperties", JSONObject().put(PROPERTY, tag))

    private fun validatedId(obj: JSONObject, name: String, mime: String, tag: String): String {
        val id = obj.optString("id")
        if (!idPattern.matches(id) || obj.opt("name") != name || obj.opt("mimeType") != mime ||
            obj.opt("ownedByMe") != true || obj.opt("trashed") != false ||
            obj.optJSONObject("appProperties")?.opt(PROPERTY) != tag
        ) fail(R.string.gse_file_invalid)
        return id
    }

    private class Drive(private val http: OkHttpClient, private val accessToken: String) {
        private suspend fun request(
            url: HttpUrl,
            method: String = "GET",
            body: RequestBody? = null,
            maxBytes: Long = 65_536,
        ): String = withContext(Dispatchers.IO) {
            ensureActive()
            val request = Request.Builder().url(url)
                .header("Authorization", "Bearer $accessToken")
                .method(method, body).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // No response body, token, account information or file ID in diagnostics.
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_file_http_failed, response.code)
                }
                val source = response.body?.source() ?: fail(R.string.gse_file_invalid)
                if (source.request(maxBytes + 1)) fail(R.string.gse_file_invalid)
                source.readUtf8()
            }
        }

        suspend fun find(parent: String, name: String, mime: String, tag: String): String? {
            if (!idPattern.matches(parent)) fail(R.string.gse_file_invalid)
            // Match our private marker, not an arbitrary user file with the same name.
            // Query the marker even if renamed so we fail safely rather than overwrite it.
            val query = "trashed = false and 'me' in owners and '$parent' in parents " +
                "and appProperties has { key='$PROPERTY' and value='$tag' }"
            var next: String? = null
            var found: String? = null
            repeat(50) {
                val url = files.newBuilder()
                    .addQueryParameter("q", query)
                    .addQueryParameter("spaces", "drive")
                    .addQueryParameter("corpora", "user")
                    .addQueryParameter("pageSize", "100")
                    .addQueryParameter("fields", "nextPageToken,incompleteSearch,files($FIELDS)")
                    .apply { next?.let { addQueryParameter("pageToken", it) } }
                    .build()
                val result = parseObject(request(url))
                if (result.optBoolean("incompleteSearch", false)) fail(R.string.gse_file_search_failed)
                val items = result.optJSONArray("files") ?: fail(R.string.gse_file_invalid)
                for (i in 0 until items.length()) {
                    if (found != null) fail(R.string.gse_file_duplicate)
                    val item = items.optJSONObject(i) ?: fail(R.string.gse_file_invalid)
                    found = validatedId(item, name, mime, tag)
                }
                next = result.optString("nextPageToken").takeIf { it.isNotBlank() }
                if (next == null) return found
            }
            fail(R.string.gse_file_search_failed)
        }

        suspend fun createFolder(): String {
            val url = files.newBuilder().addQueryParameter("fields", FIELDS).build()
            val body = metadata("root", FOLDER, FOLDER_TYPE, FOLDER_TAG).toString().toRequestBody(jsonType)
            return validatedId(parseObject(request(url, "POST", body)), FOLDER, FOLDER_TYPE, FOLDER_TAG)
        }

        suspend fun createFile(folder: String, payload: Payload): String {
            val url = uploads.newBuilder()
                .addQueryParameter("uploadType", "multipart")
                .addQueryParameter("fields", FIELDS).build()
            val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(metadata(folder, FILE, FILE_TYPE, FILE_TAG).toString().toRequestBody(jsonType))
                .addPart(payload.json().toString().toRequestBody(jsonType))
                .build()
            return validatedId(parseObject(request(url, "POST", body)), FILE, FILE_TYPE, FILE_TAG)
        }

        suspend fun read(id: String): Payload {
            // Only IDs returned by the validated marker lookup or our own creation reach this call.
            val url = files.newBuilder().addPathSegment(id).addQueryParameter("alt", "media").build()
            return parsePayload(request(url, maxBytes = 4096))
        }

        suspend fun update(id: String, payload: Payload) {
            val url = uploads.newBuilder().addPathSegment(id)
                .addQueryParameter("uploadType", "media")
                .addQueryParameter("fields", "id").build()
            val reply = parseObject(request(url, "PATCH", payload.json().toString().toRequestBody(jsonType)))
            if (reply.opt("id") != id) fail(R.string.gse_file_invalid)
        }

        suspend fun verify(id: String, expected: Payload): Payload {
            val actual = read(id)
            if (actual != expected) fail(R.string.gse_file_verify_failed)
            return actual
        }
    }
}
