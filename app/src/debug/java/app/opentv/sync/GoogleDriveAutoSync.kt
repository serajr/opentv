/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.accounts.Account
import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import app.opentv.R
import app.opentv.core.ServiceLocator
import app.opentv.core.isTelevisionDevice
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * One process-lived, history-only worker. The main/UI thread only posts coalesced signals;
 * a successful native VOD position commit marks a durable per-profile pending upload.
 * No background consent, daemon, periodic polling, or second Android process.
 */
internal object GoogleDriveAutoSync {
    enum class Phase { IDLE, WORKING, SUCCESS, RETRY, ATTENTION, DEFERRED }

    data class Status(
        val slotId: String,
        val phase: Phase = Phase.IDLE,
        val lastSuccessMillis: Long = 0L,
        val read: GoogleDriveHistorySync.Result? = null,
        val write: GoogleDriveHistorySync.Result? = null,
        val reason: Int? = null,
    )

    private val _status = MutableStateFlow<Map<Long, Status>>(emptyMap())
    val status: StateFlow<Map<Long, Status>> = _status.asStateFlow()

    // Read-only UI signal, independent of Phase.WORKING (which also includes uploads,
    // authorization and write verification). Each read has unique object identity.
    internal class ReadActivity(val profileId: Long, val startedAtMillis: Long) {
        fun remainingDelay(nowMillis: Long): Long =
            (1_000L - (nowMillis - startedAtMillis).coerceAtLeast(0L)).coerceAtLeast(0L)

        fun belongsTo(profileId: Long, historyTabVisible: Boolean): Boolean =
            historyTabVisible && this.profileId == profileId
    }

    private val _activeRead = MutableStateFlow<ReadActivity?>(null)
    val activeRead: StateFlow<ReadActivity?> = _activeRead.asStateFlow()

    internal const val READ_INTERVAL_MS = 30_000L
    internal fun retryDelay(failures: Int): Long =
        15_000L * (1L shl (failures - 1).coerceIn(0, 3))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val lock = Any()
    private var initialized = false
    private var foreground = false
    private val vods = HashSet<Any>()
    private class Request {
        var read = false
        var force = false
        var epoch = 0L
        var lastReadAttempt: Long? = null
        var readWakeAt = 0L
        var retryAt = 0L
        var failures = 0
        var blocked = false
    }
    private val requests = HashMap<Long, Request>()
    private fun state(id: Long) = requests.getOrPut(id) { Request() }

    // Only the worker accesses cached sessions. The saved binding and epoch must still match.
    private data class Grant(
        val link: GoogleDriveProfileLinkStore.Link, val epoch: Long,
        val obtained: Long, val session: GoogleDriveAuthorizationProbe.Session,
    )
    private val grants = HashMap<Long, Grant>()
    private class DeferredRead : Exception()
    private class Stale : Exception()

    fun startup(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            initialized = true
        }
        val graph = ServiceLocator.get(app)
        scope.launch {
            graph.settings.activeProfileId.collect { id ->
                synchronized(lock) {
                    if (foreground) {
                        state(id).read = true
                        state(id).blocked = false
                        state(id).retryAt = 0L
                    }
                }
                signals.trySend(Unit)
            }
        }
        scope.launch {
            for (ignored in signals) {
                try {
                    runPending(app, graph)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Fail closed, without ever letting a background sync exception crash the app.
                    // A subsequent navigation/network/manual trigger can try again.
                }
            }
        }
    }

    fun foreground(context: Context) {
        startup(context)
        val id = ServiceLocator.get(context.applicationContext).settings.activeProfileId.value
        synchronized(lock) {
            foreground = true
            state(id).apply { read = true; blocked = false; retryAt = 0L }
        }
        signals.trySend(Unit)
    }

    fun background(context: Context) {
        synchronized(lock) { foreground = false }
    }

    fun tab(context: Context) {
        startup(context)
        val id = ServiceLocator.get(context.applicationContext).settings.activeProfileId.value
        synchronized(lock) { if (foreground) state(id).read = true }
        signals.trySend(Unit)
    }

    fun networkAvailable(context: Context) {
        startup(context)
        // No periodic or unconditional pull here. Only resume work already requested.
        val id = ServiceLocator.get(context.applicationContext).settings.activeProfileId.value
        synchronized(lock) {
            val request = state(id)
            if (!request.blocked) request.retryAt = 0L
        }
        signals.trySend(Unit)
    }

    fun vodEntered(context: Context, token: Any) {
        startup(context)
        synchronized(lock) { vods.add(token) }
    }

    fun vodExited(context: Context, token: Any) {
        synchronized(lock) { vods.remove(token) }
        signals.trySend(Unit)
    }

    private fun readingAllowed(): Boolean = synchronized(lock) { vods.isEmpty() && foreground }

    /** Call only AFTER a native movie:/ep: DB commit; never on the periodic playback tick. */
    suspend fun positionCommitted(context: Context, profileId: Long, mediaKey: String) {
        if (!mediaKey.startsWith("movie:") && !mediaKey.startsWith("ep:")) return
        val app = context.applicationContext
        startup(app)
        withContext(Dispatchers.IO) {
            try {
                val link = GoogleDriveProfileLinkStore.read(app, profileId) ?: return@withContext
                if (!link.enabled || GoogleDriveProfileLinkStore.isRetired(profileId)) return@withContext
                // The marker is bound to the slot and a generation; a newer commit during upload
                // never gets cleared by the older upload's readback.
                Pending.write(app, profileId, link.slot.id)
                signals.trySend(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The native position is already safe in Room. Do not break playback.
                val link = try { GoogleDriveProfileLinkStore.read(app, profileId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                if (link?.enabled == true) {
                    val epoch = synchronized(lock) { state(profileId).epoch }
                    update(profileId, epoch, link.slot.id) {
                        it.copy(phase = Phase.ATTENTION, reason = R.string.gse_auto_pending_failed)
                    }
                }
            }
        }
    }

    /** Room already persisted the removal and its pending flag atomically. */
    fun removalCommitted(context: Context, profileId: Long) {
        startup(context)
        signals.trySend(Unit)
    }

    /** Explicit user action: publish then pull, serialized with automatic work. */
    fun syncNow(context: Context, profileId: Long) {
        val app = context.applicationContext
        startup(app)
        scope.launch {
            try {
                val link = GoogleDriveProfileLinkStore.read(app, profileId) ?: return@launch
                if (!link.enabled || ServiceLocator.get(app).settings.activeProfileId.value != profileId) return@launch
                Pending.write(app, profileId, link.slot.id)
                synchronized(lock) {
                    state(profileId).apply {
                        read = true; force = true; blocked = false; retryAt = 0L; failures = 0
                        epoch++ // obtain a fresh grant after an explicit user retry
                    }
                    clearReadFor(profileId)
                }
                signals.trySend(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A failed pending marker cannot be reported as uploaded.
                val link = try { GoogleDriveProfileLinkStore.read(app, profileId) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                if (link?.enabled == true) {
                    val epoch = synchronized(lock) { state(profileId).epoch }
                    update(profileId, epoch, link.slot.id) {
                        it.copy(phase = Phase.ATTENTION, reason = R.string.gse_auto_pending_failed)
                    }
                }
            }
        }
    }

    /** Call after the binding changes, including disable/unlink. No implicit association. */
    suspend fun linkChanged(context: Context, profileId: Long) {
        val app = context.applicationContext
        startup(app)
        synchronized(lock) {
            state(profileId).apply {
                epoch++; read = false; force = false; retryAt = 0L
                failures = 0; blocked = false; lastReadAttempt = null; readWakeAt = 0L
            }
            _status.value = _status.value - profileId
            clearReadFor(profileId)
        }
        withContext(Dispatchers.IO) {
            try {
                val link = GoogleDriveProfileLinkStore.read(app, profileId)
                val removals = ServiceLocator.get(app).database.driveHistoryRemovals()
                if (link == null) removals.forgetProfile(profileId)
                else removals.forgetOtherSlots(profileId, link.slot.id)
                if (link?.enabled != true) Pending.clear(app, profileId)
                else synchronized(lock) {
                    if (foreground && ServiceLocator.get(app).settings.activeProfileId.value == profileId) {
                        state(profileId).read = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { /* no automatic access if the link cannot be verified */ }
        }
        signals.trySend(Unit)
    }

    /** Explicitly restored consent: retry without clearing a pending local commit. */
    fun authorizationRestored(context: Context, profileId: Long) {
        val app = context.applicationContext
        startup(app)
        if (ServiceLocator.get(app).settings.activeProfileId.value != profileId) return
        synchronized(lock) {
            state(profileId).apply {
                epoch++; read = true; force = true; blocked = false; retryAt = 0L; failures = 0
                readWakeAt = 0L
            }
            clearReadFor(profileId)
        }
        signals.trySend(Unit)
    }

    // Called under lock when the binding/request generation is invalidated.
    private fun clearReadFor(profileId: Long) {
        if (_activeRead.value?.profileId == profileId) _activeRead.value = null
    }

    private fun update(id: Long, epoch: Long, slot: String, transform: (Status) -> Status) {
        synchronized(lock) {
            if (state(id).epoch != epoch) return
            val old = _status.value[id]?.takeIf { it.slotId == slot } ?: Status(slot)
            _status.value = _status.value + (id to transform(old))
        }
    }

    private data class Plan(
        val epoch: Long, val read: Boolean, val write: Pending.Marker?, val removalPending: Boolean, val force: Boolean,
    )

    private suspend fun runPending(app: Context, graph: ServiceLocator.Graph) {
        val id = graph.settings.activeProfileId.value
        val link = GoogleDriveProfileLinkStore.read(app, id)
        if (link?.enabled != true) {
            grants.remove(id)
            synchronized(lock) { state(id).apply { read = false; force = false }; _status.value = _status.value - id }
            return
        }
        val dirty = try { Pending.read(app, id)?.takeIf { it.slotId == link.slot.id } }
        catch (_: Exception) {
            val epoch = synchronized(lock) { state(id).epoch }
            update(id, epoch, link.slot.id) { it.copy(phase = Phase.ATTENTION, reason = R.string.gse_auto_pending_failed) }
            return
        }
        val removalPending = graph.database.driveHistoryRemovals().hasPending(id, link.slot.id)
        val now = SystemClock.elapsedRealtime()
        val plan = synchronized(lock) {
            val r = state(id)
            // No cloud reads while any VOD screen owns a playback token. A deferred request
            // remains queued until that player exits; no seek or restart is ever triggered.
            val able = foreground && vods.isEmpty()
            if (r.blocked || now < r.retryAt) return@synchronized null
            val cooled = r.lastReadAttempt?.let { now - it >= READ_INTERVAL_MS } ?: true
            val pull = r.read && able && (r.force || cooled || r.failures > 0)
            if (r.read && able && !pull) {
                // Coalesce rapid navigation into at most one trailing refresh, rather than
                // leaving a just-opened history tab stale until the next user gesture.
                val due = (r.lastReadAttempt ?: now) + READ_INTERVAL_MS
                if (r.readWakeAt != due) {
                    r.readWakeAt = due
                    val epoch = r.epoch
                    scope.launch {
                        delay((due - now).coerceAtLeast(1L) + 10L)
                        synchronized(lock) {
                            val current = state(id)
                            if (current.epoch == epoch && current.readWakeAt == due) {
                                current.readWakeAt = 0L
                            }
                        }
                        signals.trySend(Unit)
                    }
                }
            }
            if (!pull && dirty == null && !removalPending) return@synchronized null
            val p = Plan(r.epoch, pull, dirty, removalPending, r.force)
            if (pull) {
                r.read = false
                r.lastReadAttempt = now
                r.readWakeAt = 0L
                r.force = false
            }
            p
        } ?: return

        val slot = link.slot.id
        suspend fun guard(read: Boolean = false) {
            if (graph.settings.activeProfileId.value != id ||
                synchronized(lock) { state(id).epoch != plan.epoch } ||
                GoogleDriveProfileLinkStore.read(app, id) != link ||
                GoogleDriveProfileLinkStore.isRetired(id)) throw Stale()
            if (read && !readingAllowed()) throw DeferredRead()
        }

        var pullRemaining = plan.read
        update(id, plan.epoch, slot) { it.copy(phase = Phase.WORKING, reason = null) }
        try {
            guard()
            val session = grant(app, id, link, plan.epoch)
            guard()
            if (plan.write != null || plan.removalPending) {
                val result = GoogleDriveHistorySync.run(app, id, link, session,
                    GoogleDriveHistorySync.Action.WRITE, extraGuard = { guard() })
                guard()
                plan.write?.let { Pending.clearIf(app, id, it) }
                update(id, plan.epoch, slot) { it.copy(write = result, lastSuccessMillis = System.currentTimeMillis()) }
            }
            if (plan.read) {
                guard(read = true)
                val activity = ReadActivity(id, SystemClock.elapsedRealtime())
                synchronized(lock) {
                    if (state(id).epoch == plan.epoch && foreground && vods.isEmpty() &&
                        graph.settings.activeProfileId.value == id) {
                        _activeRead.value = activity
                    }
                }
                val result = try {
                    GoogleDriveHistorySync.run(app, id, link, session,
                        GoogleDriveHistorySync.Action.READ, extraGuard = { guard(read = true) })
                } finally {
                    synchronized(lock) {
                        if (_activeRead.value === activity) _activeRead.value = null
                    }
                }
                pullRemaining = false
                update(id, plan.epoch, slot) { it.copy(read = result, lastSuccessMillis = System.currentTimeMillis()) }
            }
            synchronized(lock) {
                if (state(id).epoch == plan.epoch) state(id).apply { retryAt = 0L; failures = 0; blocked = false }
            }
            update(id, plan.epoch, slot) { it.copy(phase = Phase.SUCCESS, reason = null) }
            // An event or generation can have arrived while IO was running.
            signals.trySend(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: DeferredRead) {
            synchronized(lock) {
                if (state(id).epoch == plan.epoch) state(id).apply {
                    read = true; force = true; lastReadAttempt = null
                }
            }
            update(id, plan.epoch, slot) { it.copy(phase = Phase.DEFERRED) }
        } catch (_: Stale) {
            grants.remove(id)
            synchronized(lock) {
                if (state(id).epoch == plan.epoch && pullRemaining) state(id).apply {
                    read = true; lastReadAttempt = null
                }
            }
            update(id, plan.epoch, slot) { it.copy(phase = Phase.IDLE) }
            signals.trySend(Unit)
        } catch (e: Exception) {
            grants.remove(id)
            val failure = e as? GoogleDriveAuthorizationProbe.Failure
            val reason = failure?.reason
            val same = graph.settings.activeProfileId.value == id &&
                synchronized(lock) { state(id).epoch == plan.epoch }
            if (!same || reason == R.string.gse_history_link_changed) {
                update(id, plan.epoch, slot) { it.copy(phase = Phase.IDLE) }
                if (!same) signals.trySend(Unit)
                return
            }
            val attention = reason != null && reason in setOf(
                R.string.gse_refresh_expired, R.string.gse_scope_missing,
                R.string.gse_saved_account_mismatch, R.string.gse_saved_client_changed,
                R.string.gse_gms_unavailable, R.string.gse_auto_reconnect,
                R.string.gse_history_invalid, R.string.gse_history_duplicate,
                R.string.gse_history_too_large, R.string.gse_slot_missing,
                R.string.gse_slot_invalid, R.string.gse_slot_duplicate,
                R.string.gse_secure_store_failed, R.string.gse_link_store_failed,
                R.string.gse_auto_pending_failed,
            )
            val wait = synchronized(lock) {
                val r = state(id)
                if (r.epoch != plan.epoch) return
                if (pullRemaining) { r.read = true; r.force = r.force || plan.force }
                r.failures = (r.failures + 1).coerceAtMost(16)
                r.blocked = attention || (failure?.code == 401 && r.failures > 1)
                val retry = retryDelay(r.failures)
                r.retryAt = SystemClock.elapsedRealtime() + retry
                retry
            }
            val blocked = synchronized(lock) { state(id).blocked }
            update(id, plan.epoch, slot) {
                it.copy(phase = if (blocked) Phase.ATTENTION else Phase.RETRY,
                    reason = reason ?: R.string.gse_auto_retry)
            }
            // In the foreground, bounded backoff. In the background, a new foreground or network
            // signal re-attempts the durable pending write; no endless sleeping background loop.
            if (!blocked && synchronized(lock) { foreground }) {
                scope.launch { delay(wait + 10L); if (synchronized(lock) { foreground }) signals.trySend(Unit) }
            }
        }
    }

    private suspend fun grant(app: Context, id: Long, link: GoogleDriveProfileLinkStore.Link, epoch: Long):
        GoogleDriveAuthorizationProbe.Session {
        val now = SystemClock.elapsedRealtime()
        grants[id]?.let {
            if (it.link == link && it.epoch == epoch && !it.session.needsRefresh() &&
                now - it.obtained < 10 * 60_000L) return it.session
        }
        val session = if (app.isTelevisionDevice()) {
            GoogleDriveAuthorizationProbe.restoreTv(app, id)
                ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_reconnect)
        } else {
            val account = link.phoneAccount
                ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_reconnect)
            val result = withContext(Dispatchers.Main.immediate) { silentPhone(app, account) }
            if (result.hasResolution()) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_reconnect)
            val token = result.accessToken
            if (GoogleDriveAuthorizationProbe.SCOPE !in result.grantedScopes || token.isNullOrBlank()) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_scope_missing)
            }
            GoogleDriveAuthorizationProbe.openSession(token).also {
                if (it.account.email?.equals(account, ignoreCase = true) == false) {
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
                }
            }
        }
        if (session.account.permissionId != link.permissionId) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
        }
        grants[id] = Grant(link, epoch, now, session)
        return session
    }

    private suspend fun silentPhone(context: Context, name: String): AuthorizationResult {
        val availability = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        if (availability != ConnectionResult.SUCCESS) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_gms_unavailable, availability)
        }
        return suspendCancellableCoroutine { continuation ->
            val request = AuthorizationRequest.builder().setAccount(Account(name, "com.google"))
                .setRequestedScopes(listOf(Scope(GoogleDriveAuthorizationProbe.SCOPE))).build()
            Identity.getAuthorizationClient(context).authorize(request).addOnCompleteListener { task ->
                if (continuation.isActive) {
                    if (task.isSuccessful) continuation.resume(task.result)
                    else continuation.resumeWithException(task.exception
                        ?: GoogleDriveAuthorizationProbe.Failure(R.string.gse_gms_failed))
                }
            }
        }
    }

    /** A small no-backup journal, never synchronized to Drive; no URL, title or token. */
    internal object Pending {
        data class Marker(val slotId: String, val generation: String)
        private val fileLock = Any()
        private fun file(context: Context, id: Long) =
            AtomicFile(File(context.noBackupFilesDir, "otv-gse-pending-v1-$id"))
        private fun readLocked(context: Context, id: Long): Marker? {
            val a = file(context, id)
            val input = try { a.openRead() } catch (_: FileNotFoundException) {
                if (exists(a)) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_pending_failed)
                return null
            }
            val text = input.use { stream ->
                val bytes = ByteArray(74)
                var length = 0
                while (length < bytes.size) {
                    val n = stream.read(bytes, length, bytes.size - length)
                    if (n <= 0) break
                    length += n
                }
                String(bytes, 0, length, Charsets.UTF_8)
            }
            val parts = text.split(':')
            return if (parts.size == 2 && parts.all(GoogleDriveHistoryData::validId)) Marker(parts[0], parts[1])
            else throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_pending_failed)
        }
        fun read(context: Context, id: Long): Marker? = synchronized(fileLock) { readLocked(context, id) }
        private fun exists(a: AtomicFile): Boolean =
            listOf("", ".bak", ".new").any { File(a.baseFile.path + it).exists() }

        private fun delete(a: AtomicFile) {
            a.delete()
            for (suffix in listOf(".bak", ".new")) {
                val journal = File(a.baseFile.path + suffix)
                if (journal.exists() && !journal.delete()) {
                    throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_pending_failed)
                }
            }
            if (exists(a)) throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_pending_failed)
        }

        fun write(context: Context, id: Long, slot: String): Unit = synchronized(fileLock) {
            val a = file(context, id)
            val marker = Marker(slot, UUID.randomUUID().toString())
            val output = a.startWrite()
            try {
                output.write("${marker.slotId}:${marker.generation}".toByteArray(Charsets.UTF_8))
                a.finishWrite(output)
            } catch (e: Exception) {
                a.failWrite(output)
                throw e
            }
            if (readLocked(context, id) != marker) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_auto_pending_failed)
            }
        }
        fun clearIf(context: Context, id: Long, marker: Marker): Unit = synchronized(fileLock) {
            if (readLocked(context, id) == marker) delete(file(context, id))
            Unit
        }
        fun clear(context: Context, id: Long): Unit = synchronized(fileLock) { delete(file(context, id)) }
    }
}
