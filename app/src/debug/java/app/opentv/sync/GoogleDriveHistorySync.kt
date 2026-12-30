/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.util.AtomicFile
import android.os.SystemClock
import androidx.room.withTransaction
import app.opentv.R
import app.opentv.core.ServiceLocator
import app.opentv.data.model.PlaybackPosition
import app.opentv.data.model.Source
import app.opentv.data.model.SourceKind
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The shared history-only path; deliberately does not call SyncEngine.gather/apply,
 * which also transfers curation and recordings and maps profiles by name.
 * Uses the same SyncKeys normalization and Room tables as native sync.
 */
internal object GoogleDriveHistorySync {
    enum class Action { READ, WRITE }
    data class Result(
        val action: Action,
        val positions: Int,
        val applied: Int = 0,
        val skipped: Int = 0,
        val files: Int = 0,
        val changed: Boolean = false,
        val seriesRequested: Int = 0,
    )

    // Serializes history operations across pane/activity instances in this process.
    private val mutex = Mutex()
    private const val CHUNK = 250
    // A large remote history must not trigger an unbounded catalogue download.
    private const val MAX_SERIES_REQUESTS = 8
    private const val SERIES_TIMEOUT_MS = 20_000L
    private const val MAX_RECENT_SERIES_ATTEMPTS = 512
    // Accessed only under the history Mutex. Fairly rotate past repeatedly unavailable shows.
    private val recentSeriesAttempts = LinkedHashMap<Pair<String, String>, Long>()

    suspend fun run(
        context: Context,
        profileId: Long,
        expected: GoogleDriveProfileLinkStore.Link,
        session: GoogleDriveAuthorizationProbe.Session,
        action: Action,
        extraGuard: suspend () -> Unit = {},
    ): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val app = context.applicationContext
            val graph = ServiceLocator.get(app)
            suspend fun check() {
                currentCoroutineContext().ensureActive()
                extraGuard()
                if (!expected.enabled || expected.permissionId != session.account.permissionId ||
                    graph.settings.activeProfileId.value != profileId ||
                    GoogleDriveProfileLinkStore.isRetired(profileId) ||
                    GoogleDriveProfileLinkStore.read(app, profileId) != expected
                ) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_link_changed)
            }

            check()
            if (graph.profiles.all().none { it.id == profileId }) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_link_changed)
            }
            val cloud = session.historyFiles(expected.slot) { check() }
            check()
            when (action) {
                Action.WRITE -> {
                    val device = deviceId(app)
                    val local = collect(graph, profileId)
                    check()
                    val result = cloud.publish(device, local.entries)
                    Result(action, result.entries, skipped = local.skipped, changed = result.changed)
                }
                Action.READ -> {
                    val remote = cloud.readAll()
                    check()
                    val result = apply(graph, profileId, expected.slot.id, remote.entries) { check() }
                    Result(action, remote.entries.size, applied = result.applied,
                        skipped = result.skipped, files = remote.files,
                        seriesRequested = result.seriesRequested)
                }
            }
        }
    }

    /** Not backed up or exported; an installation gets a new identity after a clean install. */
    private fun deviceId(context: Context): String {
        val atomic = AtomicFile(File(context.noBackupFilesDir, "otv-gse-history-device-v1"))
        fun read(): String? {
            val input = try { atomic.openRead() } catch (_: FileNotFoundException) {
                if (listOf("", ".bak", ".new").any { File(atomic.baseFile.path + it).exists() }) {
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_device_failed)
                }
                return null
            }
            val bytes = input.use {
                val buffer = ByteArray(37)
                var count = 0
                while (count < buffer.size) {
                    val n = it.read(buffer, count, buffer.size - count)
                    if (n < 0) break
                    if (n == 0) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_device_failed)
                    count += n
                }
                buffer.copyOf(count)
            }
            val id = String(bytes, Charsets.UTF_8)
            if (!GoogleDriveHistoryData.validId(id)) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_device_failed)
            }
            return id
        }
        try {
            read()?.let { return it }
            val id = UUID.randomUUID().toString()
            val out = atomic.startWrite()
            try {
                out.write(id.toByteArray(Charsets.UTF_8))
                atomic.finishWrite(out)
            } catch (e: Exception) {
                atomic.failWrite(out)
                throw e
            }
            if (read() != id) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_device_failed)
            return id
        } catch (e: GoogleDriveAuthorizationProbe.Failure) {
            throw e
        } catch (_: Exception) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_device_failed)
        }
    }

    private data class LocalPosition(val kind: String, val id: Long, val row: PlaybackPosition)
    private data class LocalHistory(val entries: List<GoogleDriveHistoryData.Entry>, val skipped: Int)

    private fun localPosition(row: PlaybackPosition): LocalPosition? {
        val parts = row.mediaKey.split(":", limit = 2)
        if (parts.size != 2 || (parts[0] != "movie" && parts[0] != "ep")) return null
        val id = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return LocalPosition(parts[0], id, row)
    }

    private fun mediaServers(sources: List<Source>): List<Source> =
        sources.filter { it.kind.isMediaServer || it.kind == SourceKind.STALKER }

    private fun entry(kind: String, key: String, row: PlaybackPosition, seriesKey: String? = null) =
        GoogleDriveHistoryData.Entry(kind, key, row.positionMillis, row.durationMillis,
            row.updatedAtMillis, seriesKey)

    /** Only the linked local profile, only native movie:/ep: rows. Batched catalogue lookups. */
    private suspend fun collect(graph: ServiceLocator.Graph, profileId: Long): LocalHistory {
        val sources = graph.sourceRepository.observeAll().first()
        val servers = mediaServers(sources)
        val providers = sources.mapNotNull { source ->
            GoogleDriveSeriesLocator.providerKey(source)?.let { source.id to it }
        }.toMap()
        val rows = graph.playbackPositions.forProfile(profileId)
        val candidates = rows.mapNotNull(::localPosition)
        val merged = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        var skipped = 0
        for (kind in listOf("movie", "ep")) {
            for (batch in candidates.filter { it.kind == kind }.chunked(CHUNK)) {
                currentCoroutineContext().ensureActive()
                val ids = batch.map { it.id }.distinct()
                val episodes = if (kind == "ep") graph.database.episodes().byIds(ids).associateBy { it.id }
                    else emptyMap()
                val movies = if (kind == "movie") graph.database.movies().byIds(ids).associate { it.id to it.streamUrl }
                    else emptyMap()
                for (item in batch) {
                    val episode = episodes[item.id]
                    val url = if (kind == "ep") episode?.streamUrl else movies[item.id]
                    val hint = episode?.let { ep -> providers[ep.sourceId]?.let { provider ->
                        GoogleDriveSeriesLocator.seriesKey(provider, ep.seriesId)
                    } }
                    val portable = url?.let { entry(kind, SyncKeys.key(it, servers), item.row, hint) }
                    if (portable == null || !GoogleDriveHistoryData.validEntry(portable)) skipped++
                    else GoogleDriveHistoryData.mergeInto(merged, listOf(portable), GoogleDriveHistoryData.MAX_ENTRIES)
                }
            }
        }
        return LocalHistory(merged.values.toList(), skipped)
    }

    /**
     * Resolve the opaque keys locally. Exact kind is part of the identity. A hash that
     * resolves to two different local ids is ambiguous: never import it into a guessed row.
     */
    internal class Matches {
        private val ids = HashMap<GoogleDriveHistoryData.Key, Long>()
        private val ambiguous = HashSet<GoogleDriveHistoryData.Key>()

        fun add(key: GoogleDriveHistoryData.Key, id: Long) {
            if (key in ambiguous) return
            val old = ids[key]
            if (old == null) ids[key] = id
            else if (old != id) {
                ids.remove(key)
                ambiguous += key
            }
        }

        fun id(key: GoogleDriveHistoryData.Key): Long? = ids[key]
        fun unresolved(key: GoogleDriveHistoryData.Key): Boolean = key !in ids && key !in ambiguous
    }

    private data class ApplyResult(val applied: Int, val skipped: Int, val seriesRequested: Int)

    private suspend fun resolve(
        graph: ServiceLocator.Graph,
        kind: String,
        servers: List<Source>,
        needed: Set<GoogleDriveHistoryData.Key>,
    ): Matches {
        val matches = Matches()
        if (needed.isEmpty()) return matches
        val addresses = if (kind == "movie") graph.database.movies().addresses()
            else graph.database.episodes().addresses()
        for (address in addresses) {
            currentCoroutineContext().ensureActive()
            val key = GoogleDriveHistoryData.Key(kind, SyncKeys.key(address.streamUrl, servers))
            if (key in needed) matches.add(key, address.id)
        }
        return matches
    }

    /**
     * Find only missing episodes' parent shows using local provider/series identities.
     * Reuse the same on-demand load as OpenTvViewModels.loadEpisodes. No UI interaction,
     * no remote URL, no full catalogue refresh, no transaction held across network IO.
     */
    private suspend fun hydrate(
        graph: ServiceLocator.Graph,
        slotId: String,
        requested: List<String>,
        sources: List<Source>,
        guard: suspend () -> Unit,
    ): Int {
        if (requested.isEmpty()) return 0
        val index = GoogleDriveSeriesLocator.Index(requested.toHashSet())
        for (source in sources.filter(GoogleDriveSeriesLocator::eligible)) {
            guard()
            val provider = GoogleDriveSeriesLocator.providerKey(source) ?: continue
            // Narrow existing DAO projection: id and provider series id only.
            for (row in graph.database.series().storedIds(source.id)) {
                currentCoroutineContext().ensureActive()
                val hint = GoogleDriveSeriesLocator.seriesKey(provider, row.itemId) ?: continue
                index.add(hint, GoogleDriveSeriesLocator.Target(source.id, row.itemId))
            }
        }
        var attempts = 0
        // Never-attempted hints first, then least-recent attempt. Stable sort preserves
        // newest-history order for equal attempt times.
        val ordered = requested.sortedBy { recentSeriesAttempts[slotId to it] ?: Long.MIN_VALUE }
        for (hint in ordered) {
            if (attempts >= MAX_SERIES_REQUESTS) break
            guard()
            val target = index.get(hint) ?: continue
            val source = graph.sourceRepository.byId(target.sourceId) ?: continue
            if (!GoogleDriveSeriesLocator.eligible(source)) continue
            val provider = GoogleDriveSeriesLocator.providerKey(source) ?: continue
            if (GoogleDriveSeriesLocator.seriesKey(provider, target.seriesId) != hint) continue
            if (graph.database.series().byProviderId(source.id, target.seriesId) == null) continue
            guard()
            attempts++
            val attemptKey = slotId to hint
            recentSeriesAttempts.remove(attemptKey)
            recentSeriesAttempts[attemptKey] = SystemClock.elapsedRealtime()
            while (recentSeriesAttempts.size > MAX_RECENT_SERIES_ATTEMPTS) {
                recentSeriesAttempts.remove(recentSeriesAttempts.keys.first())
            }
            try {
                // Native repository may use cached episodes or retrieve them from the provider.
                // Timeout is cooperative; provider/network timeout still governs blocking IO.
                withTimeoutOrNull(SERIES_TIMEOUT_MS) {
                    graph.catalogRepository.ensureEpisodes(source, target.seriesId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline/failed provider is not a Drive failure. Keep entry in cloud,
                // apply the other resolved entries, and leave it unmatched for next read.
            }
            guard()
        }
        return attempts
    }

    private suspend fun apply(
        graph: ServiceLocator.Graph,
        profileId: Long,
        slotId: String,
        entries: List<GoogleDriveHistoryData.Entry>,
        guard: suspend () -> Unit,
    ): ApplyResult {
        if (entries.isEmpty()) return ApplyResult(0, 0, 0)
        val sources = graph.sourceRepository.observeAll().first()
        val servers = mediaServers(sources)
        val movieKeys = entries.asSequence().filter { it.kind == "movie" }.map { it.identity }.toSet()
        val episodeKeys = entries.asSequence().filter { it.kind == "ep" }.map { it.identity }.toSet()
        val movies = resolve(graph, "movie", servers, movieKeys)
        var episodes = resolve(graph, "ep", servers, episodeKeys)
        guard()
        val requested = GoogleDriveSeriesLocator.requested(entries, episodes::unresolved)
        val attempts = hydrate(graph, slotId, requested, sources, guard)
        // Even after loading a matching show, never infer an episode from its number/title.
        // Re-index exact native stream keys, including ambiguity across all catalogue rows.
        if (attempts > 0) episodes = resolve(graph, "ep", servers, episodeKeys)
        val candidates = entries.mapNotNull { remote ->
            val matches = if (remote.kind == "movie") movies else episodes
            matches.id(remote.identity)?.let { remote to it }
        }
        guard()

        // All remote files have been validated before any local mutation. Recheck each target row
        // and the newest local event inside one transaction, so native writes cannot be lost
        // to a read-then-upsert race. No Room schema migration and no delete.
        return graph.database.withTransaction {
            guard()
            if (graph.profiles.all().none { it.id == profileId }) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_history_link_changed)
            }
            val local = graph.playbackPositions.forProfile(profileId).associateBy { it.mediaKey }
            var applied = 0
            var skipped = entries.size - candidates.size
            for (kind in listOf("movie", "ep")) {
                for (batch in candidates.filter { it.first.kind == kind }.chunked(CHUNK)) {
                    currentCoroutineContext().ensureActive()
                    val ids = batch.map { it.second }.distinct()
                    val addresses = if (kind == "movie") graph.database.movies().byIds(ids).associate { it.id to it.streamUrl }
                        else graph.database.episodes().byIds(ids).associate { it.id to it.streamUrl }
                    val updates = ArrayList<PlaybackPosition>()
                    for ((remote, id) in batch) {
                        val url = addresses[id]
                        if (url == null || SyncKeys.key(url, servers) != remote.key) {
                            skipped++
                            continue
                        }
                        val mediaKey = "$kind:$id"
                        val existing = local[mediaKey]
                        if (existing != null &&
                            !GoogleDriveHistoryData.newer(remote, entry(kind, remote.key, existing))) continue
                        updates += PlaybackPosition(profileId, mediaKey, remote.positionMillis,
                            remote.durationMillis, remote.updatedAtMillis)
                    }
                    if (updates.isNotEmpty()) {
                        guard()
                        graph.playbackPositions.upsertAll(updates)
                        applied += updates.size
                    }
                }
            }
            guard()
            ApplyResult(applied, skipped, attempts)
        }
    }
}
