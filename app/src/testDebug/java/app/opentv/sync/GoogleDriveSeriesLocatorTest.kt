/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import app.opentv.data.model.Source
import app.opentv.data.model.SourceKind
import org.junit.Assert.*
import org.junit.Test

class GoogleDriveSeriesLocatorTest {
    private val source = Source(id = 1, name = "Local label", kind = SourceKind.XTREAM,
        url = "https://example.invalid:8080", username = "fake-user", password = "fake-password")

    private fun key(source: Source, show: String): String =
        requireNotNull(GoogleDriveSeriesLocator.seriesKey(
            requireNotNull(GoogleDriveSeriesLocator.providerKey(source)), show))

    @Test fun sameProviderSeriesMatchesAcrossLocalIdsAndLabels() {
        val value = key(source, "provider-series-id")
        assertEquals(value, key(source.copy(id = 919, name = "Other label"), "provider-series-id"))
        assertNotEquals(value, key(source, "other-provider-series-id"))
        assertNotEquals(value, key(source.copy(url = "https://other.invalid"), "provider-series-id"))
        assertNotEquals(value, key(source.copy(username = "different-account"), "provider-series-id"))
        assertEquals(value, key(source.copy(password = "different-password"), "provider-series-id"))
        assertTrue(value.matches(Regex("[0-9a-f]{32}")))
        assertFalse(value.contains("fake-user"))
        assertFalse(value.contains("provider-series-id"))
    }

    @Test fun nativeServerAndPortalIdentitiesArePortable() {
        val server = source.copy(kind = SourceKind.JELLYFIN, serverId = "server-id",
            username = null, password = null, authToken = "local-token")
        assertEquals(key(server, "42"), key(server.copy(id = 9,
            url = "https://other-address.invalid", authToken = "other-token"), "42"))
        assertNotEquals(key(server, "42"), key(server.copy(serverId = "other-id"), "42"))
        val portal = source.copy(kind = SourceKind.STALKER, url = "http://example.invalid:80/portal",
            macAddress = "00:1a:79:aa:bb:cc")
        assertEquals(key(portal, "42"), key(portal.copy(id = 8,
            url = "http://example.invalid/stalker_portal", macAddress = "00:1A:79:AA:BB:CC"), "42"))
    }

    @Test fun disabledOrNonVodProvidersCannotBeHydrated() {
        assertTrue(GoogleDriveSeriesLocator.eligible(source))
        assertFalse(GoogleDriveSeriesLocator.eligible(source.copy(enabled = false)))
        assertFalse(GoogleDriveSeriesLocator.eligible(source.copy(syncSeries = false)))
        assertFalse(GoogleDriveSeriesLocator.eligible(source.copy(kind = SourceKind.M3U)))
        assertNull(GoogleDriveSeriesLocator.providerKey(source.copy(kind = SourceKind.M3U)))
    }

    @Test fun onlyRequestedUniqueSeriesTargetsAreResolved() {
        val hint = key(source, "42")
        val target = GoogleDriveSeriesLocator.Target(1, "42")
        val index = GoogleDriveSeriesLocator.Index(setOf(hint))
        index.add(key(source, "43"), GoogleDriveSeriesLocator.Target(1, "43"))
        assertNull(index.get(key(source, "43")))
        index.add(hint, target)
        index.add(hint, target)
        assertEquals(target, index.get(hint))
        index.add(hint, GoogleDriveSeriesLocator.Target(99, "42"))
        index.add(hint, target)
        assertNull(index.get(hint))
    }

    @Test fun requestedHintsSkipCachedAmbiguousLegacyAndMoviesAndDeduplicateShows() {
        fun episode(ch: Char, hint: String?, millis: Long) =
            GoogleDriveHistoryData.Entry("ep", ch.toString().repeat(32), 4, 10, millis, hint)
        val showA = key(source, "42")
        val showB = key(source, "43")
        val cached = episode('a', showA, 90)
        val ambiguous = episode('b', showA, 80)
        val legacy = episode('c', null, 70)
        val missingA = episode('d', showA, 20)
        val missingB = episode('e', showB, 30)
        val sameShow = episode('f', showB, 25)
        val movie = episode('9', null, 99).copy(kind = "movie")
        val matches = GoogleDriveHistorySync.Matches()
        matches.add(cached.identity, 1)
        matches.add(ambiguous.identity, 2)
        matches.add(ambiguous.identity, 3)
        assertEquals(listOf(showB, showA), GoogleDriveSeriesLocator.requested(
            listOf(cached, ambiguous, legacy, missingA, missingB, sameShow, movie), matches::unresolved))
    }
}
