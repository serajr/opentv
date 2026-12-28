/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context

/** No experimental Google Drive credentials exist in the release variant. */
@Suppress("UNUSED_PARAMETER")
internal suspend fun prepareGoogleDriveProfileDeletion(context: Context, profileId: Long): Boolean = true
