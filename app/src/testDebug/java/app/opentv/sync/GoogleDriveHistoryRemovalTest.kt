/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import org.junit.Assert.*
import org.junit.Test

class GoogleDriveHistoryRemovalTest {
    private val slot = "11111111-1111-4111-8111-111111111111"
    private val device = "22222222-2222-4222-8222-222222222222"
    private val time = 1_700_000_000_000L
    private val film = GoogleDriveHistoryData.Entry("movie", "a".repeat(32), 25, 100, time)
    private val show = "b".repeat(32)
    private val episode = film.copy(kind = "ep", key = "c".repeat(32), seriesKey = show)
    private val movieRemoval = GoogleDriveHistoryData.Removal("movie", film.key, time)
    private val showRemoval = GoogleDriveHistoryData.Removal("series", show, time)
    private val clear = GoogleDriveHistoryData.Removal("all", "", time)

    @Test fun tieFavorsRemovalAndNewerViewingSurvives() {
        val index = GoogleDriveHistoryData.RemovalIndex(listOf(movieRemoval))
        assertTrue(index.blocks(film))
        assertTrue(index.blocks(film.copy(updatedAtMillis = time - 1)))
        assertFalse(index.blocks(film.copy(updatedAtMillis = time + 1, positionMillis = 1)))
        assertFalse(index.blocks(film.copy(kind = "ep")))
    }

    @Test fun groupCoversOtherEpisodesAndLegacyWithLocalIdentity() {
        val index = GoogleDriveHistoryData.RemovalIndex(listOf(showRemoval))
        assertTrue(index.blocks(episode))
        assertTrue(index.blocks(episode.copy(key = "d".repeat(32))))
        assertTrue(index.blocks(episode.copy(seriesKey = null), show))
        assertFalse(index.blocks(episode.copy(seriesKey = "e".repeat(32))))
        assertFalse(index.blocks(episode.copy(updatedAtMillis = time + 1)))
        assertFalse(index.blocks(film))
    }

    @Test fun clearAllCompactsAndNeverErasesNewerEvents() {
        val recent = showRemoval.copy(updatedAtMillis = time + 2)
        for (order in listOf(listOf(clear, movieRemoval, recent), listOf(recent, movieRemoval, clear))) {
            val merged = linkedMapOf<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Removal>()
            order.forEach { GoogleDriveHistoryData.mergeRemovals(merged, listOf(it)) }
            assertEquals(setOf(clear, recent), merged.values.toSet())
            val index = GoogleDriveHistoryData.RemovalIndex(merged.values)
            assertTrue(index.blocks(film))
            assertTrue(index.blocks(episode.copy(updatedAtMillis = time + 1)))
            assertFalse(index.blocks(film.copy(updatedAtMillis = time + 1)))
            assertFalse(index.blocks(episode.copy(updatedAtMillis = time + 3)))
        }
    }

    @Test fun schemaThreeRoundTripsRemovalOnlyAndRejectsInvalidMarkers() {
        val snapshot = GoogleDriveHistoryData.snapshot(slot, device, listOf(film), listOf(movieRemoval))
        assertEquals(3, snapshot.schema)
        assertTrue(snapshot.positions.isEmpty())
        val wire = GoogleDriveHistoryData.encode(snapshot)
        assertEquals(snapshot, GoogleDriveHistoryData.decode(wire, slot, device))
        assertFalse(GoogleDriveHistoryData.validRemoval(clear.copy(key = "not-empty")))
        assertFalse(GoogleDriveHistoryData.validRemoval(movieRemoval.copy(key = "https://example.invalid")))
        assertFalse(GoogleDriveHistoryData.validRemoval(movieRemoval.copy(kind = "favorite")))
        assertFalse(GoogleDriveHistoryData.validRemoval(movieRemoval.copy(updatedAtMillis = 0)))
        assertFalse(GoogleDriveHistoryData.validRemoval(movieRemoval.copy(updatedAtMillis = Long.MAX_VALUE)))
        val legacy = GoogleDriveHistoryData.snapshot(slot, device, listOf(film))
        assertEquals(2, legacy.schema)
        assertFalse(GoogleDriveHistoryData.encode(legacy).contains("removals"))
    }
}
