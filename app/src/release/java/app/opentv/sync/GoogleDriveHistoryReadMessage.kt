/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import androidx.compose.runtime.Composable

/** The release variant has no experimental Google Drive synchronization. */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun googleDriveHistoryReadMessage(profileId: Long, historyTabVisible: Boolean): String? = null
