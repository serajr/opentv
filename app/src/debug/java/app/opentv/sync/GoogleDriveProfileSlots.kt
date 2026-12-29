/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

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
import org.json.JSONObject

/**
 * Stable, explicitly selected cloud profiles. The descriptor contains only a random UUID and
 * a user-approved display label; it is never a backup or watch-history payload.
 * The existing interoperability test file is not read or modified.
 */
internal object GoogleDriveProfileSlots {
    data class Slot(val id: String, val fileId: String, val label: String)

    private const val FOLDER = "OpenTV Sync"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    private const val JSON_MIME = "application/json"
    private const val FOLDER_PROPERTY = "otvGseProbe"
    private const val FOLDER_TAG = "folder-v1"
    private const val SLOT_PROPERTY = "otvGseSlot"
    private const val SLOT_TAG = "profile-v1"
    private const val ID_PROPERTY = "otvSlotId"
    private const val KIND = "opentv-gse-profile"
    private const val FIELDS = "id,name,mimeType,ownedByMe,trashed,appProperties,description,parents"
    private val files = "https://www.googleapis.com/drive/v3/files".toHttpUrl()
    private val uploads = "https://www.googleapis.com/upload/drive/v3/files".toHttpUrl()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val driveIdPattern = Regex("[A-Za-z0-9_-]{1,256}")
    private val slotIdPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    fun validSlot(slot: Slot) = slotIdPattern.matches(slot.id) &&
        driveIdPattern.matches(slot.fileId) && validLabel(slot.label)

    fun validLabel(label: String) = label.isNotBlank() && label.length <= 100 &&
        label.none { it.isISOControl() }

    // Unicode-safe truncation: do not cut a surrogate pair in half.
    fun proposedLabel(name: String): String {
        val cleaned = name.filterNot { it.isISOControl() }.trim()
        return cleaned.take(100).trimEnd { Character.isHighSurrogate(it) }.trim()
    }

    private fun invalid(): Nothing =
        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_invalid)

    private fun parse(text: String): JSONObject =
        try { JSONObject(text) } catch (_: Exception) { invalid() }

    private fun descriptor(slot: Slot): JSONObject = JSONObject()
        .put("kind", KIND).put("schema", 1).put("slotId", slot.id).put("label", slot.label)

    private fun fileName(id: String) = "otv-profile-$id.json"

    suspend fun list(http: OkHttpClient, token: String): List<Slot> =
        Drive(http, token).listSlots()

    suspend fun create(http: OkHttpClient, token: String, label: String): Slot =
        Drive(http, token).createSlot(label)

    suspend fun verify(http: OkHttpClient, token: String, slot: Slot): Slot =
        Drive(http, token).verifySlot(slot)

    /** The same full 05-T1 verification, returning the validated parent for history files. */
    suspend fun verifiedFolder(http: OkHttpClient, token: String, slot: Slot): String =
        Drive(http, token).verifySlotFolder(slot)

    private class Drive(private val http: OkHttpClient, private val token: String) {
        private suspend fun request(
            url: HttpUrl, method: String = "GET", body: RequestBody? = null,
            maxBytes: Long = 262_144,
        ): String = withContext(Dispatchers.IO) {
            ensureActive()
            http.newCall(Request.Builder().url(url)
                .header("Authorization", "Bearer $token").method(method, body).build())
                .execute().use { response ->
                    if (!response.isSuccessful) {
                        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_file_http_failed, response.code)
                    }
                    val source = response.body?.source() ?: invalid()
                    if (source.request(maxBytes + 1)) invalid()
                    source.readUtf8()
                }
        }

        private suspend fun search(query: String): List<JSONObject> {
            val result = mutableListOf<JSONObject>()
            var page: String? = null
            val seen = mutableSetOf<String>()
            repeat(20) {
                val url = files.newBuilder().addQueryParameter("q", query)
                    .addQueryParameter("spaces", "drive").addQueryParameter("corpora", "user")
                    .addQueryParameter("pageSize", "100")
                    .addQueryParameter("fields", "nextPageToken,incompleteSearch,files($FIELDS)")
                    .apply { page?.let { addQueryParameter("pageToken", it) } }.build()
                val json = parse(request(url))
                if (json.optBoolean("incompleteSearch")) invalid()
                val items = json.optJSONArray("files") ?: invalid()
                for (i in 0 until items.length()) {
                    result += items.optJSONObject(i) ?: invalid()
                    if (result.size > 500) invalid()
                }
                page = json.optString("nextPageToken").takeIf { it.isNotBlank() }
                val next = page ?: return result
                if (!seen.add(next)) invalid()
            }
            invalid()
        }

        private fun checkMetadata(obj: JSONObject, mime: String): String {
            val id = obj.optString("id")
            if (!driveIdPattern.matches(id) || obj.opt("mimeType") != mime ||
                obj.opt("ownedByMe") != true || obj.opt("trashed") != false
            ) invalid()
            return id
        }

        private suspend fun folder(): String? {
            val items = search("trashed = false and 'me' in owners and 'root' in parents " +
                "and appProperties has { key='$FOLDER_PROPERTY' and value='$FOLDER_TAG' }")
            if (items.size > 1) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_duplicate)
            val obj = items.singleOrNull() ?: return null
            if (obj.opt("name") != FOLDER ||
                obj.optJSONObject("appProperties")?.opt(FOLDER_PROPERTY) != FOLDER_TAG) invalid()
            return checkMetadata(obj, FOLDER_MIME)
        }

        private suspend fun createFolder(): String {
            val body = JSONObject().put("name", FOLDER).put("mimeType", FOLDER_MIME)
                .put("parents", JSONArray().put("root"))
                .put("appProperties", JSONObject().put(FOLDER_PROPERTY, FOLDER_TAG))
            val url = files.newBuilder().addQueryParameter("fields", FIELDS).build()
            val obj = parse(request(url, "POST", body.toString().toRequestBody(jsonType)))
            val id = checkMetadata(obj, FOLDER_MIME)
            if (obj.opt("name") != FOLDER ||
                obj.optJSONObject("appProperties")?.opt(FOLDER_PROPERTY) != FOLDER_TAG) invalid()
            // If two devices created a collection at once, never choose a winner silently.
            if (folder() != id) invalid()
            return id
        }

        private fun decodeSlot(obj: JSONObject, folder: String): Slot {
            val fileId = checkMetadata(obj, JSON_MIME)
            val props = obj.optJSONObject("appProperties") ?: invalid()
            val id = props.optString(ID_PROPERTY)
            val label = obj.opt("description") as? String ?: invalid()
            val slot = Slot(id, fileId, label)
            val parents = obj.optJSONArray("parents") ?: invalid()
            if (props.opt(SLOT_PROPERTY) != SLOT_TAG || !validSlot(slot) ||
                obj.opt("name") != fileName(id) || parents.length() != 1 ||
                parents.optString(0) != folder) invalid()
            return slot
        }

        private suspend fun slotsIn(folder: String): List<Slot> {
            if (!driveIdPattern.matches(folder)) invalid()
            val slots = search("trashed = false and 'me' in owners and '$folder' in parents " +
                "and appProperties has { key='$SLOT_PROPERTY' and value='$SLOT_TAG' }")
                .map { decodeSlot(it, folder) }
            if (slots.distinctBy { it.id }.size != slots.size ||
                slots.distinctBy { it.fileId }.size != slots.size
            ) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_duplicate)
            return slots.sortedWith(compareBy<Slot> { it.label.lowercase() }.thenBy { it.id })
        }

        suspend fun listSlots(): List<Slot> = folder()?.let { slotsIn(it) } ?: emptyList()

        suspend fun createSlot(label: String): Slot {
            if (!validLabel(label)) invalid()
            val parent = folder() ?: createFolder()
            val id = UUID.randomUUID().toString()
            val metadata = JSONObject().put("name", fileName(id)).put("mimeType", JSON_MIME)
                .put("description", label).put("parents", JSONArray().put(parent))
                .put("appProperties", JSONObject().put(SLOT_PROPERTY, SLOT_TAG).put(ID_PROPERTY, id))
            val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(metadata.toString().toRequestBody(jsonType))
                .addPart(descriptor(Slot(id, "", label)).toString().toRequestBody(jsonType))
                .build()
            val url = uploads.newBuilder().addQueryParameter("uploadType", "multipart")
                .addQueryParameter("fields", FIELDS).build()
            val created = decodeSlot(parse(request(url, "POST", body)), parent)
            if (created.id != id || created.label != label) invalid()
            return verifySlot(created)
        }

        suspend fun verifySlot(expected: Slot): Slot {
            verifySlotFolder(expected)
            return expected
        }

        suspend fun verifySlotFolder(expected: Slot): String {
            if (!validSlot(expected)) invalid()
            val parent = folder() ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_missing)
            val slot = slotsIn(parent).singleOrNull { it.id == expected.id && it.fileId == expected.fileId }
                ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_missing)
            val url = files.newBuilder().addPathSegment(slot.fileId).addQueryParameter("alt", "media").build()
            val obj = parse(request(url, maxBytes = 4096))
            if (obj.length() != 4 || obj.opt("kind") != KIND || obj.opt("schema") != 1 ||
                obj.opt("slotId") != slot.id || obj.opt("label") != slot.label ||
                slot.label != expected.label) invalid()
            return parent
        }
    }
}
