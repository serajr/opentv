/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import org.junit.Assert.*
import org.junit.Test

/** Pure state checks; no device, Google authorization or network required. */
class GoogleDriveManualSyncTest {
    private val slot = GoogleDriveProfileSlots.Slot(
        "11111111-1111-4111-8111-111111111111", "cloud-file", "Jú",
    )
    private val link = GoogleDriveProfileLinkStore.Link(
        "permission-id", "Account", "account@example.invalid", slot, enabled = false,
    )

    @Test fun changingPreferencePreservesVerifiedResultsAndLastSuccess() {
        val read = GoogleDriveHistorySync.Result(GoogleDriveHistorySync.Action.READ, 5,
            applied = 2, files = 3, removals = 1, removed = 1)
        val write = GoogleDriveHistorySync.Result(GoogleDriveHistorySync.Action.WRITE, 4,
            changed = true, removals = 2)
        val status = GoogleDriveAutoSync.Status(slot.id, GoogleDriveAutoSync.Phase.SUCCESS,
            lastSuccessMillis = 123456789L, read = read, write = write)
        val paused = status.afterPreferenceChange()
        assertEquals(GoogleDriveAutoSync.Phase.IDLE, paused.phase)
        assertEquals(status.lastSuccessMillis, paused.lastSuccessMillis)
        assertEquals(read, paused.read)
        assertEquals(write, paused.write)
        assertEquals(status.slotId, paused.slotId)
        assertNull(paused.reason)
    }

    @Test fun invalidatingPreferenceClearsTransientErrorNotDiagnosticCounts() {
        val result = GoogleDriveHistorySync.Result(GoogleDriveHistorySync.Action.READ, 3)
        val old = GoogleDriveAutoSync.Status(slot.id, GoogleDriveAutoSync.Phase.ATTENTION,
            lastSuccessMillis = 42L, read = result, reason = 123)
        val next = old.afterPreferenceChange()
        assertEquals(42L, next.lastSuccessMillis)
        assertEquals(result, next.read)
        assertEquals(GoogleDriveAutoSync.Phase.IDLE, next.phase)
        assertNull(next.reason)
    }

    @Test fun explicitRequestRequiresExactDisabledBindingAndEpoch() {
        val request = GoogleDriveAutoSync.ManualRequest(link, 7L)
        assertTrue(request.matches(link, 7L))
        assertFalse(request.matches(link.copy(enabled = true), 7L))
        assertFalse(request.matches(link, 8L))
        assertFalse(request.matches(link.copy(permissionId = "other"), 7L))
        assertFalse(request.matches(link.copy(slot = slot.copy(fileId = "other-file")), 7L))
        assertNotSame(request, GoogleDriveAutoSync.ManualRequest(link, 7L))
    }
}
