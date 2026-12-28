/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.app.Application
import android.content.Context
import app.opentv.R
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GoogleDriveProfileLinkStoreTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val sample = GoogleDriveProfileLinkStore.Link(
        "synthetic-permission", "tester@example.invalid", "tester@example.invalid",
        GoogleDriveProfileSlots.Slot("12345678-1234-4234-8234-123456789abc", "fake-file-id", "Jú"),
    )

    private suspend fun expectFailure(reason: Int, action: suspend () -> Unit) {
        try {
            action()
            fail("Expected safe failure")
        } catch (failure: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(reason, failure.reason)
        }
    }

    @Test fun newLinkIsOffAndPreferencesSurviveReadback() = runBlocking {
        val id = 51L
        GoogleDriveProfileLinkStore.forget(context, id)
        try {
            assertNull(GoogleDriveProfileLinkStore.read(context, id))
            assertFalse(sample.enabled)
            GoogleDriveProfileLinkStore.save(context, id, sample)
            assertEquals(sample, GoogleDriveProfileLinkStore.read(context, id))
            val enabled = sample.copy(enabled = true)
            GoogleDriveProfileLinkStore.save(context, id, enabled)
            assertEquals(enabled, GoogleDriveProfileLinkStore.read(context, id))
            assertNull(GoogleDriveProfileLinkStore.read(context, 52L))
            GoogleDriveProfileLinkStore.save(context, id, enabled.copy(enabled = false))
            assertEquals(sample, GoogleDriveProfileLinkStore.read(context, id))
        } finally {
            GoogleDriveProfileLinkStore.forget(context, id)
        }
    }

    @Test fun duplicateSlotAndImplicitAccountReplacementAreRejected() = runBlocking {
        val a = 61L
        val b = 62L
        GoogleDriveProfileLinkStore.forget(context, a)
        GoogleDriveProfileLinkStore.forget(context, b)
        try {
            GoogleDriveProfileLinkStore.save(context, a, sample)
            expectFailure(R.string.gse_slot_already_linked) {
                GoogleDriveProfileLinkStore.save(context, b, sample)
            }
            expectFailure(R.string.gse_link_store_failed) {
                GoogleDriveProfileLinkStore.save(context, a, sample.copy(permissionId = "different-account"))
            }
            assertEquals(sample, GoogleDriveProfileLinkStore.read(context, a))
            assertNull(GoogleDriveProfileLinkStore.read(context, b))
            GoogleDriveProfileLinkStore.forget(context, a)
            GoogleDriveProfileLinkStore.save(context, b, sample)
            assertEquals(sample, GoogleDriveProfileLinkStore.read(context, b))
        } finally {
            GoogleDriveProfileLinkStore.forget(context, a)
            GoogleDriveProfileLinkStore.forget(context, b)
        }
    }

    @Test fun corruptLocalFileFailsClosed() = runBlocking {
        val id = 71L
        val file = File(context.noBackupFilesDir, "otv-gse-link-v1-$id.json")
        file.parentFile?.mkdirs()
        file.writeText("{invalid")
        try {
            expectFailure(R.string.gse_link_store_failed) { GoogleDriveProfileLinkStore.read(context, id) }
        } finally {
            GoogleDriveProfileLinkStore.forget(context, id)
        }
        assertNull(GoogleDriveProfileLinkStore.read(context, id))
    }

    @Test fun deletedProfileRejectsLateSave() = runBlocking {
        val id = 81L
        GoogleDriveProfileLinkStore.save(context, id, sample)
        GoogleDriveProfileLinkStore.forget(context, id, retire = true)
        assertTrue(GoogleDriveProfileLinkStore.isRetired(id))
        assertNull(GoogleDriveProfileLinkStore.read(context, id))
        expectFailure(R.string.gse_link_store_failed) { GoogleDriveProfileLinkStore.save(context, id, sample) }
    }

    @Test fun slotIdentifiersAndLabelsAreValidated() {
        assertTrue(GoogleDriveProfileSlots.validSlot(sample.slot))
        assertFalse(GoogleDriveProfileSlots.validSlot(sample.slot.copy(id = "Jú")))
        assertFalse(GoogleDriveProfileSlots.validSlot(sample.slot.copy(fileId = "../file")))
        assertFalse(GoogleDriveProfileSlots.validLabel("bad\nlabel"))
        assertFalse(GoogleDriveProfileSlots.validLabel(" "))
        assertEquals("Jú", GoogleDriveProfileSlots.proposedLabel("  Jú  "))
        val label = GoogleDriveProfileSlots.proposedLabel("a".repeat(99) + "😀")
        assertEquals(99, label.length)
    }
}
