/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.app.Application
import app.opentv.R
import kotlinx.coroutines.runBlocking
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tests use an in-memory interceptor, never the public Google endpoints. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GoogleDriveProfileSlotsTest {
    private val slot = GoogleDriveProfileSlots.Slot(
        "12345678-1234-4234-8234-123456789abc", "slot-file", "Jú",
    )
    private fun folder() = JSONObject().put("id", "folder-id").put("name", "OpenTV Sync")
        .put("mimeType", "application/vnd.google-apps.folder").put("ownedByMe", true)
        .put("trashed", false).put("appProperties", JSONObject().put("otvGseProbe", "folder-v1"))

    private fun metadata() = JSONObject()
        .put("id", slot.fileId).put("name", "otv-profile-${slot.id}.json")
        .put("mimeType", "application/json").put("ownedByMe", true).put("trashed", false)
        .put("parents", JSONArray().put("folder-id")).put("description", slot.label)
        .put("appProperties", JSONObject().put("otvGseSlot", "profile-v1").put("otvSlotId", slot.id))

    private fun payload() = JSONObject().put("kind", "opentv-gse-profile").put("schema", 1)
        .put("slotId", slot.id).put("label", slot.label)

    private fun client(duplicate: Boolean = false, badContent: Boolean = false): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            assertEquals("GET", req.method)
            assertEquals("www.googleapis.com", req.url.host)
            val q = req.url.queryParameter("q").orEmpty()
            val reply = when {
                "otvGseProbe" in q -> JSONObject().put("files", JSONArray().put(folder()))
                "otvGseSlot" in q -> JSONObject().put("files", JSONArray().put(metadata()).apply {
                    if (duplicate) put(metadata())
                })
                req.url.encodedPath.endsWith("/slot-file") && req.url.queryParameter("alt") == "media" ->
                    payload().apply { if (badContent) put("slotId", "tampered") }
                else -> throw AssertionError("Unexpected mocked request")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(reply.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()

    private suspend fun expectFailure(reason: Int, action: suspend () -> Unit) {
        try {
            action()
            fail("Expected safe failure")
        } catch (failure: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(reason, failure.reason)
        }
    }

    @Test fun listAndVerifyExistingProfile() = runBlocking {
        val http = client()
        assertEquals(listOf(slot), GoogleDriveProfileSlots.list(http, "fake"))
        assertEquals(slot, GoogleDriveProfileSlots.verify(http, "fake", slot))
    }

    @Test fun duplicateIdentifiersAreRefused() = runBlocking {
        expectFailure(R.string.gse_slot_duplicate) { GoogleDriveProfileSlots.list(client(duplicate = true), "fake") }
    }

    @Test fun descriptorIdentityMustMatch() = runBlocking {
        expectFailure(R.string.gse_slot_invalid) {
            GoogleDriveProfileSlots.verify(client(badContent = true), "fake", slot)
        }
    }

    @Test fun missingExactFileIdCannotBindByName() = runBlocking {
        expectFailure(R.string.gse_slot_missing) {
            GoogleDriveProfileSlots.verify(client(), "fake", slot.copy(fileId = "different-file"))
        }
    }

    @Test fun createWritesOnlyExplicitProfileDescriptor() = runBlocking {
        var savedMetadata: JSONObject? = null
        var savedPayload: JSONObject? = null
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val q = req.url.queryParameter("q").orEmpty()
            val reply = when {
                req.method == "POST" -> {
                    assertEquals("/upload/drive/v3/files", req.url.encodedPath)
                    assertEquals("multipart", req.url.queryParameter("uploadType"))
                    val upload = req.body as MultipartBody
                    assertEquals(2, upload.parts.size)
                    val metadataBuffer = Buffer()
                    val payloadBuffer = Buffer()
                    upload.parts[0].body.writeTo(metadataBuffer)
                    upload.parts[1].body.writeTo(payloadBuffer)
                    val meta = JSONObject(metadataBuffer.readUtf8())
                    val data = JSONObject(payloadBuffer.readUtf8())
                    assertEquals(setOf("kind", "schema", "slotId", "label"),
                        data.keys().asSequence().toSet())
                    assertEquals("opentv-gse-profile", data.getString("kind"))
                    assertEquals(1, data.getInt("schema"))
                    assertEquals("Jú", data.getString("label"))
                    val id = data.getString("slotId")
                    assertEquals("otv-profile-$id.json", meta.getString("name"))
                    assertEquals(id, meta.getJSONObject("appProperties").getString("otvSlotId"))
                    savedPayload = data
                    meta.put("id", "created-file").put("ownedByMe", true).put("trashed", false)
                    savedMetadata = meta
                    meta
                }
                "otvGseProbe" in q -> JSONObject().put("files", JSONArray().put(folder()))
                "otvGseSlot" in q -> JSONObject().put("files", JSONArray().apply {
                    savedMetadata?.let { put(it) }
                })
                req.url.encodedPath.endsWith("/created-file") && req.url.queryParameter("alt") == "media" ->
                    savedPayload ?: throw AssertionError("No created descriptor")
                else -> throw AssertionError("Unexpected mocked request")
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200)
                .message("OK").body(reply.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val created = GoogleDriveProfileSlots.create(http, "fake", "Jú")
        assertTrue(GoogleDriveProfileSlots.validSlot(created))
        assertEquals("created-file", created.fileId)
        assertEquals("Jú", created.label)
        assertEquals(created.id, savedPayload?.getString("slotId"))
    }

}
