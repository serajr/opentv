/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import app.opentv.R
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
 * Each installation writes only its own file for an explicitly linked cloud profile.
 * Peers' files are never modified. A listing, metadata or content error stops the operation.
 * No Drive Delete, broad Drive scopes or use of the synthetic test file.
 */
internal class GoogleDriveHistoryFiles private constructor(
    private val http: OkHttpClient,
    private val token: String,
    private val slotId: String,
    private val parent: String,
    private val guard: suspend () -> Unit,
) {
    private data class FileRef(val fileId: String, val deviceId: String)
    data class ReadResult(
        val entries: List<GoogleDriveHistoryData.Entry>, val files: Int,
        val removals: List<GoogleDriveHistoryData.Removal> = emptyList(),
    )
    data class WriteResult(val entries: Int, val changed: Boolean, val removals: Int = 0)

    companion object {
        private const val TAG_KEY = "otvGseHistory"
        private const val TAG = "positions-v1"
        private const val SLOT_KEY = "otvSlotId"
        private const val DEVICE_KEY = "otvDeviceId"
        private const val MIME = "application/json"
        private const val FIELDS = "id,name,mimeType,ownedByMe,trashed,appProperties,parents"
        private const val MAX_FILES = 32
        private const val MAX_READ_ENTRIES = 160_000
        private val files = "https://www.googleapis.com/drive/v3/files".toHttpUrl()
        private val uploads = "https://www.googleapis.com/upload/drive/v3/files".toHttpUrl()
        private val jsonType = "application/json; charset=utf-8".toMediaType()
        private val driveId = Regex("[A-Za-z0-9_-]{1,256}")

        suspend fun open(
            http: OkHttpClient,
            token: String,
            slot: GoogleDriveProfileSlots.Slot,
            guard: suspend () -> Unit,
        ): GoogleDriveHistoryFiles {
            guard()
            val parent = GoogleDriveProfileSlots.verifiedFolder(http, token, slot)
            guard()
            if (!driveId.matches(parent)) GoogleDriveHistoryData.invalid()
            return GoogleDriveHistoryFiles(http, token, slot.id, parent, guard)
        }
    }

    private fun name(device: String) = "otv-history-$slotId-$device.json"

    private fun parse(text: String): JSONObject = try { JSONObject(text) }
        catch (_: Exception) { GoogleDriveHistoryData.invalid() }

    private suspend fun request(
        url: HttpUrl,
        method: String = "GET",
        body: RequestBody? = null,
        maxBytes: Long = 262_144,
    ): String {
        guard()
        val text = withContext(Dispatchers.IO) {
            ensureActive()
            http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token")
                .method(method, body).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_file_http_failed, response.code)
                }
                val source = response.body?.source() ?: GoogleDriveHistoryData.invalid()
                if (source.request(maxBytes + 1)) GoogleDriveHistoryData.tooLarge()
                source.readUtf8()
            }
        }
        guard()
        return text
    }

    private fun metadata(obj: JSONObject): FileRef {
        val id = obj.optString("id")
        val props = obj.optJSONObject("appProperties") ?: GoogleDriveHistoryData.invalid()
        val device = props.optString(DEVICE_KEY)
        val parents = obj.optJSONArray("parents") ?: GoogleDriveHistoryData.invalid()
        if (!driveId.matches(id) || !GoogleDriveHistoryData.validId(device) ||
            obj.opt("mimeType") != MIME || obj.opt("ownedByMe") != true || obj.opt("trashed") != false ||
            obj.opt("name") != name(device) || props.opt(TAG_KEY) != TAG ||
            props.opt(SLOT_KEY) != slotId || parents.length() != 1 || parents.optString(0) != parent
        ) GoogleDriveHistoryData.invalid()
        return FileRef(id, device)
    }

    private suspend fun list(): List<FileRef> {
        val query = "trashed = false and 'me' in owners and '$parent' in parents " +
            "and appProperties has { key='$TAG_KEY' and value='$TAG' } " +
            "and appProperties has { key='$SLOT_KEY' and value='$slotId' }"
        val result = mutableListOf<FileRef>()
        val devices = HashSet<String>()
        val ids = HashSet<String>()
        val pages = HashSet<String>()
        var page: String? = null
        repeat(40) {
            val url = files.newBuilder().addQueryParameter("q", query)
                .addQueryParameter("spaces", "drive").addQueryParameter("corpora", "user")
                .addQueryParameter("pageSize", "100")
                .addQueryParameter("fields", "nextPageToken,incompleteSearch,files($FIELDS)")
                .apply { page?.let { addQueryParameter("pageToken", it) } }.build()
            val obj = parse(request(url))
            if (obj.optBoolean("incompleteSearch")) GoogleDriveHistoryData.invalid()
            val array = obj.optJSONArray("files") ?: GoogleDriveHistoryData.invalid()
            for (i in 0 until array.length()) {
                val ref = metadata(array.optJSONObject(i) ?: GoogleDriveHistoryData.invalid())
                if (!devices.add(ref.deviceId) || !ids.add(ref.fileId)) {
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_duplicate)
                }
                result += ref
                if (result.size > MAX_FILES) GoogleDriveHistoryData.tooLarge()
            }
            page = obj.optString("nextPageToken").takeIf { it.isNotBlank() }
            val next = page ?: return result
            if (!pages.add(next)) GoogleDriveHistoryData.invalid()
        }
        GoogleDriveHistoryData.invalid()
    }

    private suspend fun verify(ref: FileRef) {
        val url = files.newBuilder().addPathSegment(ref.fileId).addQueryParameter("fields", FIELDS).build()
        if (metadata(parse(request(url))) != ref) GoogleDriveHistoryData.invalid()
    }

    private suspend fun read(ref: FileRef): GoogleDriveHistoryData.Snapshot {
        verify(ref)
        val url = files.newBuilder().addPathSegment(ref.fileId).addQueryParameter("alt", "media").build()
        return GoogleDriveHistoryData.decode(
            request(url, maxBytes = GoogleDriveHistoryData.MAX_BYTES.toLong()), slotId, ref.deviceId)
    }

    suspend fun readAll(): ReadResult {
        val refs = list()
        val merged = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        val removals = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Removal>()
        var count = 0
        var removalCount = 0
        for (ref in refs) {
            val snapshot = read(ref)
            count += snapshot.positions.size
            removalCount += snapshot.removals.size
            if (count > MAX_READ_ENTRIES || removalCount > MAX_READ_ENTRIES) GoogleDriveHistoryData.tooLarge()
            GoogleDriveHistoryData.mergeInto(merged, snapshot.positions)
            GoogleDriveHistoryData.mergeRemovals(removals, snapshot.removals)
        }
        return ReadResult(merged.values.toList(), refs.size, removals.values.toList())
    }

    suspend fun publish(
        deviceId: String, local: List<GoogleDriveHistoryData.Entry>,
        localRemovals: List<GoogleDriveHistoryData.Removal> = emptyList(),
        knownRemovals: List<GoogleDriveHistoryData.Removal> = emptyList(),
    ): WriteResult {
        if (!GoogleDriveHistoryData.validId(deviceId)) GoogleDriveHistoryData.invalid()
        val refs = list()
        val ref = refs.singleOrNull { it.deviceId == deviceId }
        val previous = ref?.let { read(it) }
        val merged = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        // Keep previously uploaded keys, even if the local catalogue no longer contains them.
        // A stale local DB cannot roll back the previous snapshot of this installation.
        val removals = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Removal>()
        GoogleDriveHistoryData.mergeRemovals(removals, previous?.removals.orEmpty())
        GoogleDriveHistoryData.mergeRemovals(removals, localRemovals)
        val known = LinkedHashMap(removals)
        GoogleDriveHistoryData.mergeRemovals(known, knownRemovals)
        val barriers = GoogleDriveHistoryData.RemovalIndex(known.values)
        GoogleDriveHistoryData.mergeInto(merged, previous?.positions.orEmpty().filterNot { barriers.blocks(it) },
            GoogleDriveHistoryData.MAX_ENTRIES)
        GoogleDriveHistoryData.mergeInto(merged, local.filterNot { barriers.blocks(it) }, GoogleDriveHistoryData.MAX_ENTRIES)
        val snapshot = GoogleDriveHistoryData.snapshot(slotId, deviceId, merged.values, removals.values)
        if (previous != null && previous.positions.toSet() == snapshot.positions.toSet() &&
            previous.removals.toSet() == snapshot.removals.toSet()) {
            return WriteResult(snapshot.positions.size, false, snapshot.removals.size)
        }
        // A removal-only snapshot is meaningful; a truly empty file is not.
        if (ref == null && snapshot.positions.isEmpty() && snapshot.removals.isEmpty()) return WriteResult(0, false)
        if (ref == null && refs.size >= MAX_FILES) GoogleDriveHistoryData.tooLarge()
        val content = GoogleDriveHistoryData.encode(snapshot).toRequestBody(jsonType)
        val written = if (ref == null) {
            val description = JSONObject().put("name", name(deviceId)).put("mimeType", MIME)
                .put("parents", JSONArray().put(parent))
                .put("appProperties", JSONObject().put(TAG_KEY, TAG).put(SLOT_KEY, slotId).put(DEVICE_KEY, deviceId))
            val multipart = MultipartBody.Builder().setType("multipart/related".toMediaType())
                .addPart(description.toString().toRequestBody(jsonType))
                .addPart(content).build()
            val url = uploads.newBuilder().addQueryParameter("uploadType", "multipart")
                .addQueryParameter("fields", FIELDS).build()
            metadata(parse(request(url, "POST", multipart)))
        } else {
            verify(ref)
            val url = uploads.newBuilder().addPathSegment(ref.fileId)
                .addQueryParameter("uploadType", "media").addQueryParameter("fields", FIELDS).build()
            metadata(parse(request(url, "PATCH", content)))
        }
        if (written.deviceId != deviceId || (ref != null && written != ref)) GoogleDriveHistoryData.invalid()
        // Detect duplicate creation, verify ownership/parent, then compare actual file content.
        if (list().singleOrNull { it.deviceId == deviceId } != written ||
            read(written) != snapshot) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_readback_failed)
        }
        return WriteResult(snapshot.positions.size, true, snapshot.removals.size)
    }
}
