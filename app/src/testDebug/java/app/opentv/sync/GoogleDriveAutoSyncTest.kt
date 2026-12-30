/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** No OAuth tokens or network are needed to exercise the durable pending-write protocol. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GoogleDriveAutoSyncTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val a = "11111111-1111-4111-8111-111111111111"
    private val b = "22222222-2222-4222-8222-222222222222"

    @Test fun newCommitWhilePublishingIsNotLostAndProfilesStaySeparate() {
        val pending = GoogleDriveAutoSync.Pending
        pending.clear(context, 701)
        pending.clear(context, 702)
        try {
            pending.write(context, 701, a)
            val publishing = requireNotNull(pending.read(context, 701))
            pending.write(context, 702, b)
            pending.write(context, 701, a)
            val latest = requireNotNull(pending.read(context, 701))
            assertNotEquals(publishing.generation, latest.generation)
            pending.clearIf(context, 701, publishing)
            assertEquals(latest, pending.read(context, 701))
            assertEquals(b, pending.read(context, 702)?.slotId)
            pending.clearIf(context, 701, latest)
            assertNull(pending.read(context, 701))
            assertNotNull(pending.read(context, 702))
        } finally {
            pending.clear(context, 701)
            pending.clear(context, 702)
        }
    }

    @Test fun relinkMarkerCannotBeClearedByPreviousSlotUpload() {
        val pending = GoogleDriveAutoSync.Pending
        pending.clear(context, 703)
        try {
            pending.write(context, 703, a)
            val previous = requireNotNull(pending.read(context, 703))
            pending.write(context, 703, b)
            pending.clearIf(context, 703, previous)
            assertEquals(b, pending.read(context, 703)?.slotId)
        } finally { pending.clear(context, 703) }
    }

    @Test fun cooldownAndBackoffAreBounded() {
        assertEquals(30_000L, GoogleDriveAutoSync.READ_INTERVAL_MS)
        assertEquals(listOf(15_000L, 30_000L, 60_000L, 120_000L, 120_000L),
            (1..5).map(GoogleDriveAutoSync::retryDelay))
    }
}
