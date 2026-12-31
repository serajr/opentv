/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import app.opentv.core.ServiceLocator
import app.opentv.data.model.PlaybackPosition
import app.opentv.data.model.Series

/** Release variants without Drive retain the native behavior. */
internal object GoogleDriveHistoryChanges {
    suspend fun removeItem(
        context: Context, profileId: Long, movieKeys: List<String>, series: Series?, eventAt: Long,
    ): Boolean {
        val graph = ServiceLocator.get(context.applicationContext)
        if (series != null) graph.playbackPositions.deleteForSeries(profileId, series.sourceId, series.seriesId)
        else movieKeys.forEach { graph.playbackPositions.delete(profileId, it) }
        return true
    }

    suspend fun clearAll(context: Context, profileId: Long, eventAt: Long): Boolean {
        ServiceLocator.get(context.applicationContext).playbackPositions.deleteForProfile(profileId)
        return true
    }

    suspend fun clearConfirmation(context: Context, profileId: Long): String? = null
    suspend fun allowsPosition(context: Context, position: PlaybackPosition): Boolean = true
}
