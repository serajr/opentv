/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import app.opentv.R
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Debug-only local TV authorization storage. One key and one encrypted record per
 * local profile. No access token, account password, provider credential or client
 * secret is stored here. The record is excluded from Android app backups.
 *
 * If Android Keystore is unavailable, fail closed; there is no plaintext fallback.
 * Keystore hardware backing depends on the device.
 */
internal object GoogleDriveTvSessionStore {
    class Saved(
        val clientId: String,
        val permissionId: String,
        val label: String,
        val refreshToken: String,
    )

    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val MAX_BYTES = 32_768
    private val header = byteArrayOf(0x4f, 0x54, 0x56, 0x01)
    private val lock = Any()

    private fun alias(profileId: Long) = "otv.gse.debug.tv.v1.profile.$profileId"
    private fun atomicFile(context: Context, profileId: Long) =
        AtomicFile(File(context.noBackupFilesDir, "otv-gse-tv-auth-v1-$profileId.bin"))

    // Bind the ciphertext to this particular local profile and format.
    private fun aad(profileId: Long) = alias(profileId).toByteArray(Charsets.UTF_8)

    private fun storeFailure(): Nothing = throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_secure_store_failed)

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun existingKey(profileId: Long): SecretKey? =
        keyStore().getKey(alias(profileId), null) as? SecretKey

    private fun getOrCreateKey(profileId: Long): SecretKey {
        existingKey(profileId)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                alias(profileId), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun hasRecord(file: AtomicFile): Boolean =
        file.baseFile.exists() ||
            File(file.baseFile.path + ".bak").exists() ||
            File(file.baseFile.path + ".new").exists()

    private fun valid(saved: Saved): Boolean =
        saved.clientId.length in 1..2048 && saved.clientId.endsWith(".apps.googleusercontent.com") &&
            saved.permissionId.length in 1..2048 && saved.permissionId.isNotBlank() &&
            saved.label.length in 1..2048 && saved.label.isNotBlank() &&
            saved.refreshToken.length in 1..8192 && saved.refreshToken.isNotBlank()

    private fun readLocked(context: Context, profileId: Long): Saved? {
        val file = atomicFile(context, profileId)
        val input = try {
            file.openRead()
        } catch (_: FileNotFoundException) {
            // Unreadable existing records are not treated as new, unlinked profiles.
            if (hasRecord(file)) storeFailure()
            return null
        }
        val encrypted = input.use {
            val bytes = ByteArray(MAX_BYTES + 1)
            var offset = 0
            while (offset < bytes.size) {
                val count = it.read(bytes, offset, bytes.size - offset)
                if (count < 0) break
                if (count == 0) storeFailure()
                offset += count
            }
            if (offset > MAX_BYTES) storeFailure()
            bytes.copyOf(offset)
        }
        if (encrypted.size < header.size + IV_BYTES + TAG_BITS / 8 ||
            !encrypted.copyOfRange(0, header.size).contentEquals(header)
        ) storeFailure()

        // Never regenerate a missing key during a read: the old record is unusable.
        val key = existingKey(profileId) ?: storeFailure()
        val ivEnd = header.size + IV_BYTES
        val iv = encrypted.copyOfRange(header.size, ivEnd)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad(profileId))
        val plain = cipher.doFinal(encrypted, ivEnd, encrypted.size - ivEnd)
        try {
            val json = JSONObject(String(plain, Charsets.UTF_8))
            if (json.optInt("version") != 1) storeFailure()
            val saved = Saved(
                json.getString("clientId"), json.getString("permissionId"),
                json.getString("label"), json.getString("refreshToken"),
            )
            if (!valid(saved)) storeFailure()
            return saved
        } finally {
            plain.fill(0)
        }
    }

    private suspend fun <T> secureIo(block: () -> T): T = withContext(Dispatchers.IO) {
        synchronized(lock) {
            try {
                block()
            } catch (failure: GoogleDriveAuthorizationProbe.Failure) {
                throw failure
            } catch (_: Exception) {
                // Keystore, IO and cryptographic diagnostics may contain device details.
                // Do not pass the original exception, key material or token to UI/logs.
                storeFailure()
            }
        }
    }

    suspend fun read(context: Context, profileId: Long): Saved? =
        secureIo { readLocked(context, profileId) }

    suspend fun save(context: Context, profileId: Long, saved: Saved): Unit = secureIo {
        if (!valid(saved)) storeFailure()
        val plain = JSONObject()
            .put("version", 1)
            .put("clientId", saved.clientId)
            .put("permissionId", saved.permissionId)
            .put("label", saved.label)
            .put("refreshToken", saved.refreshToken)
            .toString().toByteArray(Charsets.UTF_8)
        val encrypted = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Keystore generates a fresh random IV for every encryption.
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey(profileId))
            cipher.updateAAD(aad(profileId))
            val iv = cipher.iv
            if (iv.size != IV_BYTES) storeFailure()
            header + iv + cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        if (encrypted.size > MAX_BYTES) storeFailure()

        val file = atomicFile(context, profileId)
        val output = file.startWrite()
        try {
            output.write(encrypted)
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
        // AtomicFile.finishWrite may report errors via logs rather than an exception.
        // Verify the record before telling the user that authorization was persisted.
        val confirmed = readLocked(context, profileId) ?: storeFailure()
        if (confirmed.clientId != saved.clientId || confirmed.permissionId != saved.permissionId ||
            confirmed.label != saved.label || confirmed.refreshToken != saved.refreshToken
        ) storeFailure()
        Unit
    }

    /** Local disconnect only; do not revoke the user's project-wide Google grant. */
    suspend fun forget(context: Context, profileId: Long): Unit = secureIo {
        val ks = keyStore()
        // Delete the per-profile key first so any surviving ciphertext cannot be used.
        if (ks.containsAlias(alias(profileId))) ks.deleteEntry(alias(profileId))
        if (ks.containsAlias(alias(profileId))) storeFailure()
        val file = atomicFile(context, profileId)
        file.delete()
        // Android versions vary in AtomicFile implementation; remove stale journals too.
        for (suffix in listOf(".bak", ".new")) {
            val journal = File(file.baseFile.path + suffix)
            if (journal.exists() && !journal.delete()) storeFailure()
        }
        if (hasRecord(file)) storeFailure()
        Unit
    }
}
