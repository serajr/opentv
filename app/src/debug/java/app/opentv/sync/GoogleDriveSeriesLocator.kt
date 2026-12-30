/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import app.opentv.data.model.Source
import app.opentv.data.model.SourceKind
import app.opentv.data.model.StreamKind

/**
 * An opaque hint for finding a show's locally configured provider and catalogue row.
 * It is NOT the episode identity: only the original SyncKeys stream address can
 * authorize applying a playback position. No source id, credential, title, URL,
 * raw provider series id or server token is sent to Drive.
 */
internal object GoogleDriveSeriesLocator {
    private fun framed(vararg fields: String): String =
        fields.joinToString("") { "${it.length}:$it" }

    fun providerKey(source: Source): String? {
        if (!source.kind.hasVod || source.url.isBlank()) return null
        val identity = when (source.kind) {
            SourceKind.XTREAM -> framed(
                source.url.trim().trimEnd('/'),
                // Account label distinguishes accounts; never include the password.
                source.username.orEmpty(),
            )
            SourceKind.STALKER -> framed(
                // Same portal host normalization as SyncKeys.
                source.url.trim().substringAfter("://").substringBefore('/')
                    .lowercase().removeSuffix(":80"),
                source.macAddress.orEmpty().trim().uppercase(),
            )
            SourceKind.JELLYFIN, SourceKind.EMBY, SourceKind.PLEX ->
                if (!source.serverId.isNullOrBlank()) framed("id", source.serverId)
                else framed("url", source.url.trim().trimEnd('/'))
            else -> return null
        }
        return SyncKeys.key(framed("otv-gse-provider-v1", source.kind.name, identity))
    }

    fun seriesKey(providerKey: String, seriesId: String): String? =
        if (seriesId.isBlank()) null
        else SyncKeys.key(framed("otv-gse-series-v1", providerKey, seriesId))

    fun eligible(source: Source): Boolean = source.offers(StreamKind.SERIES)

    data class Target(val sourceId: Long, val seriesId: String)

    /** Retain only requested hints; duplicate local targets cannot be guessed. */
    class Index(private val needed: Set<String>) {
        private val targets = HashMap<String, Target>()
        private val ambiguous = HashSet<String>()

        fun add(key: String, target: Target) {
            if (key !in needed || key in ambiguous) return
            val previous = targets[key]
            if (previous == null) targets[key] = target
            else if (previous != target) {
                targets.remove(key)
                ambiguous += key
            }
        }

        fun get(key: String): Target? = targets[key]
    }

    /** Deduplicate a whole season's requests into one fetch, newest history first. */
    fun requested(entries: List<GoogleDriveHistoryData.Entry>, unresolved: (GoogleDriveHistoryData.Key) -> Boolean): List<String> =
        entries.asSequence()
            .filter { it.kind == "ep" && it.seriesKey != null && unresolved(it.identity) }
            .sortedWith(compareByDescending<GoogleDriveHistoryData.Entry> { it.updatedAtMillis }.thenBy { it.key })
            .mapNotNull { it.seriesKey }
            .distinct()
            .toList()
}
