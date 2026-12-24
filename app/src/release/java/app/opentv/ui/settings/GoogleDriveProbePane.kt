/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.opentv.R

// The experimental Google Drive UI and its Google Play Services dependency are debug-only.
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun GoogleDriveModeChip(selected: Boolean, onClick: () -> Unit) = Unit

@Composable
internal fun googleDriveModeDescription(): String = stringResource(R.string.sync_desc)

@Composable
internal fun GoogleDriveProbePane() = Unit
