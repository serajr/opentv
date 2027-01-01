/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import org.junit.Assert.*
import org.junit.Test

/** Timing and profile gating are independent of OAuth, network and Compose. */
class GoogleDriveHistoryReadIndicatorTest {
    @Test fun noIndicatorBeforeOneSecondFromActualReadStart() {
        val read = GoogleDriveAutoSync.ReadActivity(10L, 5_000L)
        assertEquals(1_000L, read.remainingDelay(5_000L))
        assertEquals(1L, read.remainingDelay(5_999L))
        assertEquals(0L, read.remainingDelay(6_000L))
        assertEquals(0L, read.remainingDelay(8_000L))
    }

    @Test fun laterNavigationDoesNotRestartDelayAndOnlyActiveEligibleProfileMatches() {
        val read = GoogleDriveAutoSync.ReadActivity(10L, 5_000L)
        assertTrue(read.belongsTo(10L, true))
        assertFalse(read.belongsTo(11L, true))
        assertFalse(read.belongsTo(10L, false))
        assertEquals(200L, read.remainingDelay(5_800L))
        assertEquals(0L, read.remainingDelay(7_000L))
    }

    @Test fun identicalStartTimesStillHaveIndependentReadIdentity() {
        val read = GoogleDriveAutoSync.ReadActivity(10L, 5_000L)
        val next = GoogleDriveAutoSync.ReadActivity(10L, 5_000L)
        assertNotSame(read, next)
        assertNotEquals(read, next)
    }
}
