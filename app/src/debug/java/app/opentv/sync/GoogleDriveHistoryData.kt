/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import app.opentv.R
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Dedicated Drive wire format. No profile names, local ids, URLs, provider credentials,
 * account identity, titles, favourites, settings or recordings are part of a history file.
 * A slot is an explicit cloud identity, not a locally named profile.
 */
internal object GoogleDriveHistoryData {
    const val KIND = "opentv-gse-history"
    const val SCHEMA = 2
    private const val LEGACY_SCHEMA = 1
    const val MAX_ENTRIES = 20_000
    const val MAX_MERGED = 60_000
    const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_CLOCK_AHEAD = 24L * 60 * 60 * 1000
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val hash = Regex("[0-9a-f]{32}")
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    @Serializable
    data class Entry(
        val kind: String,
        val key: String,
        val positionMillis: Long,
        val durationMillis: Long,
        val updatedAtMillis: Long,
        // Optional opaque lookup hint, introduced in schema 2. Never the playback identity.
        val seriesKey: String? = null,
    ) {
        val identity: Key get() = Key(kind, key)
    }

    data class Key(val kind: String, val key: String)

    @Serializable
    data class Snapshot(
        val kind: String,
        val schema: Int,
        val slotId: String,
        val deviceId: String,
        val positions: List<Entry>,
    )

    fun validId(id: String) = uuid.matches(id)

    fun validEntry(entry: Entry, now: Long = System.currentTimeMillis()): Boolean =
        (entry.kind == "movie" || entry.kind == "ep") && hash.matches(entry.key) &&
            (entry.seriesKey == null || (entry.kind == "ep" && hash.matches(entry.seriesKey))) &&
            entry.durationMillis > 0L &&
            entry.positionMillis in 0L..entry.durationMillis &&
            entry.updatedAtMillis > 0L &&
            entry.updatedAtMillis <= now + MAX_CLOCK_AHEAD

    fun invalid(): Nothing = throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_invalid)
    fun tooLarge(): Nothing = throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_too_large)

    /** Newest event wins, not furthest progress. Only exact timestamp ties use a deterministic
     * tie breaker, independent of the order in which peer files were received. */
    fun newer(incoming: Entry, current: Entry): Boolean =
        when {
            incoming.updatedAtMillis != current.updatedAtMillis ->
                incoming.updatedAtMillis > current.updatedAtMillis
            incoming.positionMillis != current.positionMillis ->
                incoming.positionMillis > current.positionMillis
            else -> incoming.durationMillis > current.durationMillis
        }

    fun mergeInto(
        target: MutableMap<Key, Entry>,
        incoming: Iterable<Entry>,
        limit: Int = MAX_MERGED,
    ) {
        for (entry in incoming) {
            val key = entry.identity
            val previous = target[key]
            if (previous == null) {
                if (target.size >= limit) tooLarge()
                target[key] = entry
            } else {
                // Locator metadata is independent of playback time. Carry a known hint
                // forward even when an older/legacy snapshot wins or has the same event.
                // If aliases provide different hints, pick deterministically; the exact
                // episode hash still has to resolve uniquely after a fetch.
                val winner = if (newer(entry, previous)) entry else previous
                val hint = when {
                    entry.seriesKey == null -> previous.seriesKey
                    previous.seriesKey == null -> entry.seriesKey
                    else -> minOf(entry.seriesKey, previous.seriesKey)
                }
                target[key] = if (winner.seriesKey == hint) winner else winner.copy(seriesKey = hint)
            }
        }
    }

    fun snapshot(slotId: String, deviceId: String, entries: Collection<Entry>): Snapshot {
        if (entries.size > MAX_ENTRIES) tooLarge()
        return Snapshot(KIND, SCHEMA, slotId, deviceId,
            entries.sortedWith(compareBy<Entry> { it.kind }.thenBy { it.key }))
    }

    private fun validate(snapshot: Snapshot, slotId: String, deviceId: String) {
        if (snapshot.kind != KIND || (snapshot.schema != SCHEMA && snapshot.schema != LEGACY_SCHEMA) ||
            !validId(slotId) || !validId(deviceId) ||
            snapshot.slotId != slotId || snapshot.deviceId != deviceId) invalid()
        if (snapshot.positions.size > MAX_ENTRIES) tooLarge()
        val now = System.currentTimeMillis()
        val seen = HashSet<Key>()
        for (entry in snapshot.positions) {
            if (!validEntry(entry, now) || !seen.add(entry.identity) ||
                (snapshot.schema == LEGACY_SCHEMA && entry.seriesKey != null)) invalid()
        }
    }

    fun encode(snapshot: Snapshot): String {
        validate(snapshot, snapshot.slotId, snapshot.deviceId)
        val text = json.encodeToString(Snapshot.serializer(), snapshot)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) tooLarge()
        return text
    }

    fun decode(text: String, slotId: String, deviceId: String): Snapshot {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) tooLarge()
        val snapshot = try { json.decodeFromString(Snapshot.serializer(), text) }
            catch (_: IllegalArgumentException) { invalid() }
        validate(snapshot, slotId, deviceId)
        return snapshot
    }
}
