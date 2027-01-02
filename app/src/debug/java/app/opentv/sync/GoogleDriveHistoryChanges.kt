/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.widget.Toast
import androidx.room.withTransaction
import app.opentv.R
import app.opentv.core.ServiceLocator
import app.opentv.data.model.DriveHistoryRemoval
import app.opentv.data.model.PlaybackPosition
import app.opentv.data.model.Series
import app.opentv.data.model.Source
import app.opentv.data.model.SourceKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Opaque identities shared by removal, delayed playback commits and cloud import. */
internal class HistoryIdentity(sources: List<Source>) {
    private val servers = sources.filter { it.kind.isMediaServer || it.kind == SourceKind.STALKER }
    private val providers = sources.mapNotNull { source ->
        GoogleDriveSeriesLocator.providerKey(source)?.let { source.id to it }
    }.toMap()
    fun key(url: String): String = SyncKeys.key(url, servers)
    fun seriesKey(sourceId: Long, seriesId: String): String? =
        providers[sourceId]?.let { GoogleDriveSeriesLocator.seriesKey(it, seriesId) }
}

/** Called inside Room transactions; only explicit actions generate pending tombstones. */
internal object GoogleDriveHistoryChanges {
    private const val CHUNK = 250

    fun wire(row: DriveHistoryRemoval) =
        GoogleDriveHistoryData.Removal(row.kind, row.key, row.updatedAtMillis)

    suspend fun merge(
        graph: ServiceLocator.Graph, profileId: Long, slotId: String,
        incoming: List<GoogleDriveHistoryData.Removal>, pending: Boolean,
    ): List<DriveHistoryRemoval> {
        val dao = graph.database.driveHistoryRemovals()
        val existing = dao.forSlot(profileId, slotId)
        val previous = existing.associateBy { wire(it).identity }
        val combined = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Removal>()
        GoogleDriveHistoryData.mergeRemovals(combined, existing.map(::wire))
        if (incoming.any { !GoogleDriveHistoryData.validRemoval(it) }) GoogleDriveHistoryData.invalid()
        GoogleDriveHistoryData.mergeRemovals(combined, incoming)
        val rows = combined.values.map { marker ->
            val old = previous[marker.identity]
            if (old != null && old.updatedAtMillis == marker.updatedAtMillis) old
            else DriveHistoryRemoval(profileId, slotId, marker.kind, marker.key, marker.updatedAtMillis, pending)
        }
        if (pending && rows.count { it.pending } > GoogleDriveHistoryData.MAX_REMOVALS) {
            GoogleDriveHistoryData.tooLarge()
        }
        // Only changed rows are written. A newer clear-all subsumes earlier item tombstones.
        rows.filter { previous[wire(it).identity] != it }.chunked(CHUNK).forEach { dao.upsertAll(it) }
        combined[GoogleDriveHistoryData.Key("all", "")]?.let {
            dao.pruneCovered(profileId, slotId, it.updatedAtMillis)
        }
        return rows
    }

    private suspend fun savedLink(context: Context, profileId: Long): GoogleDriveProfileLinkStore.Link? =
        GoogleDriveProfileLinkStore.read(context, profileId)?.takeIf {
            !GoogleDriveProfileLinkStore.isRetired(profileId)
        }

    suspend fun clearConfirmation(context: Context, profileId: Long): String? =
        withContext(Dispatchers.IO) {
            // Manual-only profiles also retain tombstones for their next explicit
            // sync. Disclose that propagation is deferred before clearing all.
            try {
                val link = savedLink(context, profileId)
                when {
                    link == null -> null
                    link.enabled -> context.getString(R.string.gse_clear_history_cloud_confirm)
                    else -> context.getString(R.string.gse_clear_history_manual_confirm)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { context.getString(R.string.gse_clear_history_cloud_confirm) }
        }

    suspend fun removeItem(
        context: Context, profileId: Long, movieKeys: List<String>, series: Series?, eventAt: Long,
    ): Boolean = change(context, profileId, movieKeys, series, false, eventAt)

    suspend fun clearAll(context: Context, profileId: Long, eventAt: Long): Boolean =
        change(context, profileId, emptyList(), null, true, eventAt)

    private suspend fun change(
        context: Context, profileId: Long, movieKeys: List<String>, series: Series?,
        all: Boolean, eventAt: Long,
    ): Boolean {
        val app = context.applicationContext
        val graph = ServiceLocator.get(app)
        var partial = false
        var queued = false
        return try {
            withContext(Dispatchers.IO + NonCancellable) {
                graph.database.withTransaction {
                    if (graph.profiles.all().none { it.id == profileId }) return@withTransaction
                    val link = savedLink(app, profileId)
                    if (link != null) {
                        val events = LinkedHashSet<GoogleDriveHistoryData.Removal>()
                        if (all) events += GoogleDriveHistoryData.Removal("all", "", eventAt)
                        else {
                            val identity = HistoryIdentity(graph.database.sources().all())
                            if (series != null) {
                                val group = identity.seriesKey(series.sourceId, series.seriesId)
                                if (group != null) events += GoogleDriveHistoryData.Removal("series", group, eventAt)
                                // For providers without a portable series identity, cover every
                                // locally known episode. For a known group, exact keys also cover
                                // locally watched episodes from legacy snapshots without hints.
                                val ids = graph.database.episodes().storedIds(series.sourceId, series.seriesId).map { it.id }
                                val known = if (group == null) ids else {
                                    val played = graph.playbackPositions.forProfile(profileId).map { it.mediaKey }.toHashSet()
                                    ids.filter { "ep:$it" in played }
                                }
                                for (batch in known.chunked(CHUNK)) {
                                    val episodes = graph.database.episodes().byIds(batch)
                                    if (episodes.size != batch.size) partial = true
                                    for (episode in episodes) events += GoogleDriveHistoryData.Removal(
                                        "ep", identity.key(episode.streamUrl), eventAt)
                                }
                                // Exact entries cannot cover episodes unknown to this catalogue.
                                if (group == null) partial = true
                            } else {
                                val ids = movieKeys.mapNotNull { it.removePrefix("movie:").toLongOrNull() }.distinct()
                                for (batch in ids.chunked(CHUNK)) {
                                    val movies = graph.database.movies().byIds(batch)
                                    if (movies.size != batch.size) partial = true
                                    for (movie in movies) events += GoogleDriveHistoryData.Removal(
                                        "movie", identity.key(movie.streamUrl), eventAt)
                                }
                                if (ids.isEmpty()) partial = true
                            }
                        }
                        if (savedLink(app, profileId) != link) {
                            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_link_changed)
                        }
                        if (events.isNotEmpty()) {
                            merge(graph, profileId, link.slot.id, events.toList(), pending = true)
                            queued = true
                        }
                        // A new playback event after the user's click must not be lost.
                        when {
                            all -> graph.playbackPositions.deleteForProfileThrough(profileId, eventAt)
                            series != null -> graph.playbackPositions.deleteForSeriesThrough(
                                profileId, series.sourceId, series.seriesId, eventAt)
                            else -> movieKeys.distinct().chunked(CHUNK).forEach {
                                graph.playbackPositions.deleteAllThrough(profileId, it, eventAt)
                            }
                        }
                    } else {
                        // Original native behavior when this profile has no Drive link.
                        when {
                            all -> graph.playbackPositions.deleteForProfile(profileId)
                            series != null -> graph.playbackPositions.deleteForSeries(profileId, series.sourceId, series.seriesId)
                            else -> movieKeys.forEach { graph.playbackPositions.delete(profileId, it) }
                        }
                    }
                }
                if (queued) GoogleDriveAutoSync.removalCommitted(app, profileId)
            }
            if (partial) withContext(Dispatchers.Main) {
                Toast.makeText(app, R.string.gse_removal_partial, Toast.LENGTH_LONG).show()
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                Toast.makeText(app, R.string.gse_removal_failed, Toast.LENGTH_LONG).show()
            }
            false
        }
    }

    /** Called before upserting a captured native VOD event, within the same transaction. */
    suspend fun allowsPosition(context: Context, position: PlaybackPosition): Boolean {
        val kind = position.mediaKey.substringBefore(':')
        if (kind != "movie" && kind != "ep") return true
        val link = try { savedLink(context, position.profileId) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return true }
        if (link == null) return true
        val graph = ServiceLocator.get(context.applicationContext)
        val dao = graph.database.driveHistoryRemovals()
        if (!dao.hasAny(position.profileId, link.slot.id)) return true
        val identity = HistoryIdentity(graph.database.sources().all())
        val id = position.mediaKey.substringAfter(':').toLongOrNull()
        val ep = if (kind == "ep" && id != null) graph.database.episodes().byId(id) else null
        val movie = if (kind == "movie" && id != null) graph.database.movies().byId(id) else null
        val key = (ep?.streamUrl ?: movie?.streamUrl)?.let(identity::key)
        val group = ep?.let { identity.seriesKey(it.sourceId, it.seriesId) }
        val cutoff = dao.barrier(position.profileId, link.slot.id, kind, key, group) ?: return true
        return position.updatedAtMillis > cutoff
    }
}
