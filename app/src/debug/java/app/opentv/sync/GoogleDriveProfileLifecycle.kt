/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.widget.Toast
import app.opentv.R
import app.opentv.core.isTelevisionDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Cleanup before deleting a local profile; never deletes any cloud object or revokes a grant. */
internal suspend fun prepareGoogleDriveProfileDeletion(context: Context, profileId: Long): Boolean {
    return try {
        GoogleDriveProfileLinkStore.forget(context, profileId, retire = true)
        GoogleDriveAutoSync.linkChanged(context, profileId)
        if (context.isTelevisionDevice()) GoogleDriveAuthorizationProbe.disconnectTv(context, profileId)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        withContext(Dispatchers.Main) {
            Toast.makeText(context, R.string.gse_profile_delete_failed, Toast.LENGTH_LONG).show()
        }
        false
    }
}
