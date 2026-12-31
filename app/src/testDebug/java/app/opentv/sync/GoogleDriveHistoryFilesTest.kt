/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.app.Application
import app.opentv.R
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises the actual protocol through an in-memory HTTP interceptor, without network or tokens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GoogleDriveHistoryFilesTest {
    private val slot = GoogleDriveProfileSlots.Slot("11111111-1111-4111-8111-111111111111", "slot-file", "Test")
    private val own = "22222222-2222-4222-8222-222222222222"
    private val peer = "33333333-3333-4333-8333-333333333333"
    private val film = GoogleDriveHistoryData.Entry("movie", "a".repeat(32), 20_000, 100_000, 1_700_000_000_000L)

    private fun folder() = JSONObject().put("id", "folder-id").put("name", "OpenTV Sync")
        .put("mimeType", "application/vnd.google-apps.folder").put("ownedByMe", true)
        .put("trashed", false).put("appProperties", JSONObject().put("otvGseProbe", "folder-v1"))

    private fun slotMetadata() = JSONObject().put("id", slot.fileId)
        .put("name", "otv-profile-${slot.id}.json").put("mimeType", "application/json")
        .put("ownedByMe", true).put("trashed", false).put("description", slot.label)
        .put("parents", JSONArray().put("folder-id"))
        .put("appProperties", JSONObject().put("otvGseSlot", "profile-v1").put("otvSlotId", slot.id))

    private fun slotPayload() = JSONObject().put("kind", "opentv-gse-profile").put("schema", 1)
        .put("slotId", slot.id).put("label", slot.label)

    private data class Stored(val metadata: JSONObject, var payload: String)

    private fun body(body: RequestBody): String = Buffer().apply { body.writeTo(this) }.readUtf8()

    private inner class Drive {
        val records = linkedMapOf<String, Stored>()
        var writes = 0
        var badReadback = false
        fun seed(id: String, device: String, entries: List<GoogleDriveHistoryData.Entry>) {
            val meta = JSONObject().put("id", id).put("name", "otv-history-${slot.id}-$device.json")
                .put("mimeType", "application/json").put("ownedByMe", true).put("trashed", false)
                .put("parents", JSONArray().put("folder-id"))
                .put("appProperties", JSONObject().put("otvGseHistory", "positions-v1")
                    .put("otvSlotId", slot.id).put("otvDeviceId", device))
            val payload = GoogleDriveHistoryData.encode(GoogleDriveHistoryData.snapshot(slot.id, device, entries))
            records[id] = Stored(meta, payload)
        }

        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val q = req.url.queryParameter("q").orEmpty()
            val id = req.url.pathSegments.last()
            assertEquals("www.googleapis.com", req.url.host)
            val text = when {
                "otvGseProbe" in q -> JSONObject().put("files", JSONArray().put(folder())).toString()
                "otvGseSlot" in q -> JSONObject().put("files", JSONArray().put(slotMetadata())).toString()
                "otvGseHistory" in q -> {
                    assertTrue(q.contains(slot.id))
                    assertTrue(q.contains("'folder-id' in parents"))
                    JSONObject().put("files", JSONArray().apply { records.values.forEach { put(it.metadata) } }).toString()
                }
                id == "slot-file" && req.url.queryParameter("alt") == "media" -> slotPayload().toString()
                req.method == "POST" -> {
                    assertEquals("/upload/drive/v3/files", req.url.encodedPath)
                    assertEquals("multipart", req.url.queryParameter("uploadType"))
                    val multipart = req.body as MultipartBody
                    val meta = JSONObject(body(multipart.parts[0].body))
                    val data = body(multipart.parts[1].body)
                    assertEquals(own, meta.getJSONObject("appProperties").getString("otvDeviceId"))
                    GoogleDriveHistoryData.decode(data, slot.id, own)
                    meta.put("id", "own-file").put("ownedByMe", true).put("trashed", false)
                    records["own-file"] = Stored(meta, data)
                    writes++
                    meta.toString()
                }
                req.method == "PATCH" -> {
                    assertEquals("own-file", id)
                    assertEquals("media", req.url.queryParameter("uploadType"))
                    val stored = records.getValue(id)
                    stored.payload = body(req.body!!)
                    GoogleDriveHistoryData.decode(stored.payload, slot.id, own)
                    writes++
                    stored.metadata.toString()
                }
                req.method == "GET" && id in records -> {
                    val stored = records.getValue(id)
                    if (req.url.queryParameter("alt") == "media") {
                        if (badReadback && writes > 0 && id == "own-file") "{}" else stored.payload
                    } else stored.metadata.toString()
                }
                else -> throw AssertionError("Unexpected mocked request: ${req.method} ${req.url.encodedPath}")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }.build()

        suspend fun open() = GoogleDriveHistoryFiles.open(http, "fake", slot) {}
    }

    @Test fun writeOnlyOwnFileAndMergePeersByLatestEvent() = runBlocking {
        val drive = Drive()
        val peerFilm = film.copy(positionMillis = 10_000, updatedAtMillis = film.updatedAtMillis + 2)
        drive.seed("peer-file", peer, listOf(peerFilm))
        val peerBytes = drive.records.getValue("peer-file").payload
        val files = drive.open()
        assertTrue(files.publish(own, listOf(film)).changed)
        assertEquals(1, drive.writes)
        assertEquals(peerBytes, drive.records.getValue("peer-file").payload)
        assertEquals(listOf(peerFilm), files.readAll().entries)
        val episode = film.copy(kind = "ep")
        assertTrue(files.publish(own, listOf(episode)).changed)
        assertEquals(2, drive.writes)
        assertEquals(setOf(peerFilm, episode), files.readAll().entries.toSet())
        assertFalse(files.publish(own, emptyList()).changed)
        assertFalse(files.publish(own, listOf(film.copy(updatedAtMillis = film.updatedAtMillis - 1))).changed)
        assertEquals(2, drive.writes)
        assertEquals(peerBytes, drive.records.getValue("peer-file").payload)
    }

    @Test fun migrationEnrichesOwnLegacyFileWithoutTouchingPeerAndKeepsNewerProgress() = runBlocking {
        val drive = Drive()
        val old = film.copy(kind = "ep")
        val rewind = old.copy(positionMillis = 10_000, updatedAtMillis = old.updatedAtMillis + 1)
        drive.seed("own-file", own, listOf(old))
        drive.seed("peer-file", peer, listOf(rewind))
        // Simulate both files exactly as 06-T1 wrote them: schema 1 and no seriesKey.
        for (stored in drive.records.values) {
            stored.payload = stored.payload.replace("\"schema\":2", "\"schema\":1")
                .replace(",\"seriesKey\":null", "")
        }
        val peerBytes = drive.records.getValue("peer-file").payload
        val files = drive.open()
        assertEquals(listOf(rewind), files.readAll().entries)
        val hint = "b".repeat(32)
        assertTrue(files.publish(own, listOf(old.copy(seriesKey = hint))).changed)
        assertEquals(1, drive.writes)
        assertEquals(peerBytes, drive.records.getValue("peer-file").payload)
        assertEquals(listOf(rewind.copy(seriesKey = hint)), files.readAll().entries)
        assertFalse(files.publish(own, listOf(old.copy(seriesKey = hint))).changed)
        assertEquals(1, drive.writes)
    }

    @Test fun removalOnlySnapshotSuppressesOldPeerAndAllowsReplay() = runBlocking {
        val drive = Drive()
        drive.seed("peer-file", peer, listOf(film))
        val peerBytes = drive.records.getValue("peer-file").payload
        val files = drive.open()
        val removal = GoogleDriveHistoryData.Removal("movie", film.key, film.updatedAtMillis + 1)
        assertTrue(files.publish(own, emptyList(), listOf(removal)).changed)
        assertEquals(1, drive.writes)
        assertEquals(peerBytes, drive.records.getValue("peer-file").payload)
        var result = files.readAll()
        assertEquals(listOf(removal), result.removals)
        assertTrue(result.entries.all { GoogleDriveHistoryData.RemovalIndex(result.removals).blocks(it) })
        assertFalse(files.publish(own, listOf(film), listOf(removal)).changed)
        val replay = film.copy(updatedAtMillis = film.updatedAtMillis + 2, positionMillis = 2_000)
        assertTrue(files.publish(own, listOf(replay)).changed)
        result = files.readAll()
        assertEquals(listOf(replay), result.entries)
        assertFalse(GoogleDriveHistoryData.RemovalIndex(result.removals).blocks(replay))
        assertEquals(peerBytes, drive.records.getValue("peer-file").payload)
    }

    @Test fun readbackFailureDoesNotAcknowledgeRemovalOnlyWrite() = runBlocking {
        val drive = Drive()
        drive.badReadback = true
        val marker = GoogleDriveHistoryData.Removal("all", "", film.updatedAtMillis)
        try {
            drive.open().publish(own, emptyList(), listOf(marker))
            fail("Invalid readback must fail")
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(R.string.gse_history_invalid, e.reason)
        }
    }

    @Test fun emptyAndDuplicateHistoriesNeverTriggerAWrite() = runBlocking {
        val drive = Drive()
        val files = drive.open()
        assertEquals(0, files.readAll().files)
        assertFalse(files.publish(own, emptyList()).changed)
        drive.seed("peer-file", peer, listOf(film))
        drive.seed("duplicate", peer, listOf(film))
        try {
            files.publish(own, listOf(film))
            fail("Duplicate must stop the operation")
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(R.string.gse_history_duplicate, e.reason)
        }
        assertEquals(0, drive.writes)
    }

    @Test fun mismatchedSlotContentAbortsReadRatherThanReturningPartialHistory() = runBlocking {
        val drive = Drive()
        drive.seed("peer-file", peer, listOf(film))
        drive.seed("own-file", own, listOf(film))
        val stored = drive.records.getValue("own-file")
        stored.payload = stored.payload.replace(slot.id, peer)
        try {
            drive.open().readAll()
            fail("Wrong slot must stop the operation")
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(R.string.gse_history_invalid, e.reason)
        }
        assertEquals(0, drive.writes)
    }

    @Test fun readbackFailureIsNotReportedAsSuccess() = runBlocking {
        val drive = Drive()
        drive.badReadback = true
        try {
            drive.open().publish(own, listOf(film))
            fail("Invalid readback must fail")
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(R.string.gse_history_invalid, e.reason)
        }
        assertEquals(1, drive.writes)
    }
}
