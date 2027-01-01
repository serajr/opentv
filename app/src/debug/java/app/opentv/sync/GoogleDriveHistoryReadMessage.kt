/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.opentv.R
import kotlinx.coroutines.delay

/**
 * A fallback message for MainScreen's native StatusBar. No StatusBus writes, focus targets,
 * dialogs or overlays. Only actual reads for the selected profile are eligible.
 */
@Composable
internal fun googleDriveHistoryReadMessage(profileId: Long, historyTabVisible: Boolean): String? {
    val reading by GoogleDriveAutoSync.activeRead.collectAsState()
    val relevant = reading?.takeIf { it.belongsTo(profileId, historyTabVisible) }

    // A new read starts with no indicator. Cancel the timer on completion, profile/tab
    // change or unlink. When returning to a VOD tab, use the elapsed time of this same read.
    var show by remember(relevant) { mutableStateOf(false) }
    LaunchedEffect(relevant) {
        if (relevant != null) {
            delay(relevant.remainingDelay(SystemClock.elapsedRealtime()))
            if (GoogleDriveAutoSync.activeRead.value === relevant) show = true
        }
    }

    return if (relevant != null && show) stringResource(R.string.gse_history_updating) else null
}
