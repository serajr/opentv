/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import app.opentv.R
import org.junit.Assert.*
import org.junit.Test

class GoogleDriveHistoryDataTest {
    private val slot = "11111111-1111-4111-8111-111111111111"
    private val device = "22222222-2222-4222-8222-222222222222"
    private val peer = "33333333-3333-4333-8333-333333333333"
    private val timestamp = 1_700_000_000_000L
    private val film = GoogleDriveHistoryData.Entry("movie", "a".repeat(32), 50_000, 100_000, timestamp)

    private fun rejected(reason: Int, action: () -> Unit) {
        try {
            action()
            fail("Expected safe failure")
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            assertEquals(reason, e.reason)
        }
    }

    @Test fun newerRewindWinsAndTimestampTieIsStable() {
        val later = film.copy(positionMillis = 10_000, updatedAtMillis = timestamp + 1)
        val tie = later.copy(positionMillis = 20_000)
        for (order in listOf(listOf(film, later, tie), listOf(tie, film, later))) {
            val result = hashMapOf<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
            GoogleDriveHistoryData.mergeInto(result, order)
            assertEquals(tie, result[film.identity])
        }
        assertTrue(GoogleDriveHistoryData.newer(later, film))
        assertFalse(GoogleDriveHistoryData.newer(film, later))
    }

    @Test fun separateKindsAndPreviouslyUploadedEntriesAreRetained() {
        val episode = film.copy(kind = "ep")
        val result = hashMapOf<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        GoogleDriveHistoryData.mergeInto(result, listOf(film, episode))
        GoogleDriveHistoryData.mergeInto(result, emptyList())
        GoogleDriveHistoryData.mergeInto(result, listOf(film.copy(updatedAtMillis = timestamp - 1)))
        assertEquals(setOf(film, episode), result.values.toSet())
    }

    @Test fun roundTripKeepsWatchTicksAndDoesNotContainRawUrls() {
        val url = "https://example.invalid/movie/fake-user/fake-password/123.mp4"
        val watched = film.copy(key = SyncKeys.key(url), positionMillis = 1, durationMillis = 1)
        val snapshot = GoogleDriveHistoryData.snapshot(slot, device, listOf(watched))
        val wire = GoogleDriveHistoryData.encode(snapshot)
        assertFalse(wire.contains("fake-user"))
        assertFalse(wire.contains("fake-password"))
        assertFalse(wire.contains("https://"))
        assertFalse(wire.contains("profileId"))
        assertFalse(wire.contains("mediaKey"))
        assertEquals(snapshot, GoogleDriveHistoryData.decode(wire, slot, device))
    }

    @Test fun wrongSlotDeviceSchemaExtraFieldsAndBadValuesAreRejected() {
        val wire = GoogleDriveHistoryData.encode(GoogleDriveHistoryData.snapshot(slot, device, listOf(film)))
        rejected(R.string.gse_history_invalid) { GoogleDriveHistoryData.decode(wire, peer, device) }
        rejected(R.string.gse_history_invalid) { GoogleDriveHistoryData.decode(wire, slot, peer) }
        rejected(R.string.gse_history_invalid) { GoogleDriveHistoryData.decode(wire.replace("\"schema\":2", "\"schema\":99"), slot, device) }
        rejected(R.string.gse_history_invalid) { GoogleDriveHistoryData.decode(wire.replaceFirst("{", "{\"url\":\"https://example.invalid\","), slot, device) }
        rejected(R.string.gse_history_invalid) { GoogleDriveHistoryData.decode(wire.replace("50000", "150000"), slot, device) }
        rejected(R.string.gse_history_invalid) {
            GoogleDriveHistoryData.encode(GoogleDriveHistoryData.snapshot(slot, device, listOf(film, film)))
        }
    }

    @Test fun legacyHistoryIsReadableWithoutHintAndNewHistoryRoundTrips() {
        val legacy = """{"kind":"opentv-gse-history","schema":1,"slotId":"$slot","deviceId":"$device","positions":[{"kind":"ep","key":"${film.key}","positionMillis":50000,"durationMillis":100000,"updatedAtMillis":$timestamp}]}"""
        val old = GoogleDriveHistoryData.decode(legacy, slot, device)
        assertEquals(1, old.schema)
        assertNull(old.positions.single().seriesKey)
        val enriched = old.positions.single().copy(seriesKey = "b".repeat(32))
        val snapshot = GoogleDriveHistoryData.snapshot(slot, device, listOf(enriched))
        val wire = GoogleDriveHistoryData.encode(snapshot)
        assertEquals(2, snapshot.schema)
        assertEquals(snapshot, GoogleDriveHistoryData.decode(wire, slot, device))
        rejected(R.string.gse_history_invalid) {
            GoogleDriveHistoryData.decode(wire.replace("\"schema\":2", "\"schema\":1"), slot, device)
        }
    }

    @Test fun hintSurvivesLegacyNewerRewindAndEqualTimestampEnrichment() {
        val legacy = film.copy(kind = "ep")
        val enriched = legacy.copy(seriesKey = "b".repeat(32))
        val rewind = legacy.copy(positionMillis = 5_000, updatedAtMillis = timestamp + 2)
        val expected = rewind.copy(seriesKey = enriched.seriesKey)
        for (order in listOf(listOf(legacy, enriched, rewind), listOf(rewind, legacy, enriched),
            listOf(enriched, rewind, legacy))) {
            val result = hashMapOf<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
            GoogleDriveHistoryData.mergeInto(result, order)
            assertEquals(expected, result[legacy.identity])
        }
        val map = hashMapOf(legacy.identity to legacy)
        GoogleDriveHistoryData.mergeInto(map, listOf(enriched))
        assertEquals(enriched, map[legacy.identity])
    }

    @Test fun rejectsInvalidSeriesHintsAndHintsOnMovies() {
        assertFalse(GoogleDriveHistoryData.validEntry(film.copy(seriesKey = "b".repeat(32))))
        assertFalse(GoogleDriveHistoryData.validEntry(film.copy(kind = "ep", seriesKey = "https://example.invalid")))
        assertTrue(GoogleDriveHistoryData.validEntry(film.copy(kind = "ep", seriesKey = "b".repeat(32))))
    }

    @Test fun overflowFailsInsteadOfTruncatingHistory() {
        val result = hashMapOf<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        rejected(R.string.gse_history_too_large) {
            GoogleDriveHistoryData.mergeInto(result, listOf(film, film.copy(kind = "ep")), limit = 1)
        }
        rejected(R.string.gse_history_too_large) {
            GoogleDriveHistoryData.decode(" ".repeat(GoogleDriveHistoryData.MAX_BYTES + 1), slot, device)
        }
    }

    @Test fun ambiguousRemoteAddressIsNotResolvedToArbitraryLocalId() {
        val matches = GoogleDriveHistorySync.Matches()
        matches.add(film.identity, 10)
        matches.add(film.identity, 10)
        assertEquals(10L, matches.id(film.identity) ?: -1L)
        matches.add(film.identity, 20)
        matches.add(film.identity, 10)
        assertNull(matches.id(film.identity))
        val episode = film.copy(kind = "ep")
        matches.add(episode.identity, 30)
        assertEquals(30L, matches.id(episode.identity) ?: -1L)
    }
}
