/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context

/** Debug experiment: release has no Drive access, only no-op hooks. */
@Suppress("UNUSED_PARAMETER")
internal object GoogleDriveAutoSync {
    fun startup(context: Context) = Unit
    fun foreground(context: Context) = Unit
    fun background(context: Context) = Unit
    fun tab(context: Context) = Unit
    fun networkAvailable(context: Context) = Unit
    fun vodEntered(context: Context, token: Any) = Unit
    fun vodExited(context: Context, token: Any) = Unit
    suspend fun positionCommitted(context: Context, profileId: Long, mediaKey: String) = Unit
}
