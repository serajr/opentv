/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.util.AtomicFile
import app.opentv.R
import java.io.File
import java.io.FileNotFoundException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Local, non-backup association. No tokens are kept here. TV refresh credentials remain
 * in GoogleDriveTvSessionStore. The selected Google account must be reverified before
 * using any saved association. Never infer a cloud profile from its display name.
 */
internal object GoogleDriveProfileLinkStore {
    data class Link(
        val permissionId: String,
        val accountLabel: String,
        val phoneAccount: String?,
        val slot: GoogleDriveProfileSlots.Slot,
        val enabled: Boolean = false,
    )

    private const val PREFIX = "otv-gse-link-v1-"
    private const val SUFFIX = ".json"
    private val filePattern = Regex("^otv-gse-link-v1-([0-9]+)\\.json(?:\\.bak|\\.new)?$")
    private val lock = Any()
    // A profile retired in this process may not be linked again by a stale coroutine.
    private val retired = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())

    fun isRetired(profileId: Long): Boolean = profileId in retired

    private fun failure(): Nothing =
        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_link_store_failed)

    private fun file(context: Context, id: Long) =
        AtomicFile(File(context.noBackupFilesDir, "$PREFIX$id$SUFFIX"))

    private fun exists(file: AtomicFile): Boolean =
        listOf("", ".bak", ".new").any { File(file.baseFile.path + it).exists() }

    private fun valid(link: Link) = link.permissionId.isNotBlank() && link.permissionId.length <= 2048 &&
        link.accountLabel.isNotBlank() && link.accountLabel.length <= 2048 &&
        (link.phoneAccount == null || link.phoneAccount.isNotBlank() && link.phoneAccount.length <= 2048) &&
        GoogleDriveProfileSlots.validSlot(link.slot)

    private fun readLocked(context: Context, id: Long): Link? {
        val atomic = file(context, id)
        val input = try { atomic.openRead() } catch (_: FileNotFoundException) {
            if (exists(atomic)) failure()
            return null
        }
        val bytes = input.use {
            val data = ByteArray(16_385)
            var n = 0
            while (n < data.size) {
                val count = it.read(data, n, data.size - n)
                if (count < 0) break
                if (count == 0) failure()
                n += count
            }
            if (n > 16_384) failure()
            data.copyOf(n)
        }
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        if (obj.opt("version") != 1 || obj.getLong("profileId") != id) failure()
        val link = Link(
            obj.getString("permissionId"), obj.getString("accountLabel"),
            if (obj.isNull("phoneAccount")) null else obj.getString("phoneAccount"),
            GoogleDriveProfileSlots.Slot(obj.getString("slotId"), obj.getString("fileId"), obj.getString("label")),
            obj.getBoolean("enabled"),
        )
        if (!valid(link)) failure()
        return link
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(lock) {
            try { block() }
            catch (e: GoogleDriveAuthorizationProbe.Failure) { throw e }
            catch (_: Exception) { failure() }
        }
    }

    suspend fun read(context: Context, id: Long): Link? = io {
        if (id in retired) null else readLocked(context, id)
    }

    suspend fun save(context: Context, id: Long, link: Link): Unit = io {
        if (id <= 0L || id in retired || !valid(link)) failure()
        val current = readLocked(context, id)
        // Changing the account or slot requires explicit unlink, never an implicit replacement.
        if (current != null && (current.permissionId != link.permissionId || current.slot != link.slot ||
                current.phoneAccount != link.phoneAccount)) failure()

        // A cloud slot can be linked on many devices, but only to one local profile per device.
        val ids = context.noBackupFilesDir.list()?.mapNotNull {
            filePattern.matchEntire(it)?.groupValues?.get(1)?.toLongOrNull()
        }?.distinct() ?: failure()
        for (other in ids) {
            if (other == id) continue
            val otherLink = readLocked(context, other) ?: continue
            if (otherLink.permissionId == link.permissionId && otherLink.slot.id == link.slot.id) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_already_linked)
            }
        }
        val obj = JSONObject().put("version", 1).put("profileId", id)
            .put("permissionId", link.permissionId).put("accountLabel", link.accountLabel)
            .put("phoneAccount", link.phoneAccount ?: JSONObject.NULL)
            .put("slotId", link.slot.id).put("fileId", link.slot.fileId)
            .put("label", link.slot.label).put("enabled", link.enabled)
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > 16_384) failure()
        val atomic = file(context, id)
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
        if (readLocked(context, id) != link) failure()
    }

    suspend fun forget(context: Context, id: Long, retire: Boolean = false): Unit = io {
        if (retire) retired += id
        val atomic = file(context, id)
        atomic.delete()
        for (suffix in listOf(".bak", ".new")) {
            val journal = File(atomic.baseFile.path + suffix)
            if (journal.exists() && !journal.delete()) failure()
        }
        if (exists(atomic)) failure()
    }
}
