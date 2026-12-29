/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.util.AtomicFile
import androidx.room.withTransaction
import app.opentv.R
import app.opentv.core.ServiceLocator
import app.opentv.data.model.PlaybackPosition
import app.opentv.data.model.Source
import app.opentv.data.model.SourceKind
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The manual history-only path; deliberately does not call SyncEngine.gather/apply,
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
    )

    // Serializes history operations across pane/activity instances in this process.
    private val mutex = Mutex()
    private const val CHUNK = 250

    suspend fun run(
        context: Context,
        profileId: Long,
        expected: GoogleDriveProfileLinkStore.Link,
        session: GoogleDriveAuthorizationProbe.Session,
        action: Action,
    ): Result = withContext(Dispatchers.IO) {
        mutex.withLock {
            val app = context.applicationContext
            val graph = ServiceLocator.get(app)
            suspend fun check() {
                currentCoroutineContext().ensureActive()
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
                    val result = apply(graph, profileId, remote.entries) { check() }
                    Result(action, remote.entries.size, applied = result.first,
                        skipped = result.second, files = remote.files)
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

    private suspend fun mediaServers(graph: ServiceLocator.Graph): List<Source> =
        graph.sourceRepository.observeAll().first()
            .filter { it.kind.isMediaServer || it.kind == SourceKind.STALKER }

    private fun entry(kind: String, key: String, row: PlaybackPosition) =
        GoogleDriveHistoryData.Entry(kind, key, row.positionMillis, row.durationMillis, row.updatedAtMillis)

    /** Only the linked local profile, only native movie:/ep: rows. Batched catalogue lookups. */
    private suspend fun collect(graph: ServiceLocator.Graph, profileId: Long): LocalHistory {
        val servers = mediaServers(graph)
        val rows = graph.playbackPositions.forProfile(profileId)
        val candidates = rows.mapNotNull(::localPosition)
        val merged = LinkedHashMap<GoogleDriveHistoryData.Key, GoogleDriveHistoryData.Entry>()
        var skipped = 0
        for (kind in listOf("movie", "ep")) {
            for (batch in candidates.filter { it.kind == kind }.chunked(CHUNK)) {
                currentCoroutineContext().ensureActive()
                val ids = batch.map { it.id }.distinct()
                val addresses = if (kind == "movie") graph.database.movies().byIds(ids).associate { it.id to it.streamUrl }
                    else graph.database.episodes().byIds(ids).associate { it.id to it.streamUrl }
                for (item in batch) {
                    val url = addresses[item.id]
                    val portable = url?.let { entry(kind, SyncKeys.key(it, servers), item.row) }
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
    }

    private suspend fun apply(
        graph: ServiceLocator.Graph,
        profileId: Long,
        entries: List<GoogleDriveHistoryData.Entry>,
        guard: suspend () -> Unit,
    ): Pair<Int, Int> {
        if (entries.isEmpty()) return 0 to 0
        val servers = mediaServers(graph)
        val matches = Matches()
        val needed = entries.mapTo(HashSet()) { it.identity }
        // Read only the id/url projections from the needed catalogue tables, not complete records.
        // Hash outside the write transaction; only matching remote keys are retained.
        for (kind in listOf("movie", "ep")) {
            if (entries.none { it.kind == kind }) continue
            val addresses = if (kind == "movie") graph.database.movies().addresses()
                else graph.database.episodes().addresses()
            for (address in addresses) {
                currentCoroutineContext().ensureActive()
                val key = GoogleDriveHistoryData.Key(kind, SyncKeys.key(address.streamUrl, servers))
                if (key in needed) matches.add(key, address.id)
            }
        }
        val candidates = entries.mapNotNull { remote -> matches.id(remote.identity)?.let { remote to it } }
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
            applied to skipped
        }
    }
}
