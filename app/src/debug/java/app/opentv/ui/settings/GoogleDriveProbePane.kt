/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.ui.settings

import android.app.Activity
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.opentv.R
import app.opentv.core.KeepScreenAwake
import app.opentv.core.ServiceLocator
import app.opentv.core.isTelevisionDevice
import app.opentv.pairing.QrCodes
import app.opentv.sync.GoogleDriveAuthorizationProbe
import app.opentv.ui.ChoiceChip
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

@Composable
internal fun GoogleDriveModeChip(selected: Boolean, onClick: () -> Unit) {
    ChoiceChip(selected, onClick, stringResource(R.string.gse_mode))
}

@Composable
internal fun googleDriveModeDescription(): String = stringResource(R.string.gse_intro)

@Composable
internal fun GoogleDriveProbePane() {
    val context = LocalContext.current
    val graph = remember(context.applicationContext) { ServiceLocator.get(context.applicationContext) }
    val profileId by graph.settings.activeProfileId.collectAsState()
    val profileFlow = remember(graph) { graph.profiles.observeAll() }
    val profiles by profileFlow.collectAsState(initial = emptyList())
    val name = profiles.firstOrNull { it.id == profileId }?.name
        ?: stringResource(R.string.gse_default_profile)

    // Snapshot the actual ID rather than capturing the delegated Compose state.
    val localProfileId = profileId
    key(localProfileId) {
        ProfileAuthorizationProbe(
            profileName = name,
            isCurrentProfile = { graph.settings.activeProfileId.value == localProfileId },
        )
    }
}

private sealed interface ProbeState {
    data object Idle : ProbeState
    data object Working : ProbeState
    data object Consent : ProbeState
    class TvCode(val prompt: GoogleDriveAuthorizationProbe.DevicePrompt) : ProbeState
    class Verified(val account: GoogleDriveAuthorizationProbe.Account) : ProbeState
    class Failed(
        @StringRes val reason: Int,
        val code: Int? = null,
        val oauthError: String? = null,
    ) : ProbeState
}

private suspend fun requestPhoneAuthorization(context: Context): AuthorizationResult =
    suspendCancellableCoroutine { continuation ->
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(GoogleDriveAuthorizationProbe.SCOPE)))
            .build()
        Identity.getAuthorizationClient(context).authorize(request)
            .addOnCompleteListener { task ->
                if (continuation.isActive) {
                    if (task.isSuccessful) continuation.resume(task.result)
                    else continuation.resumeWithException(
                        task.exception ?: GoogleDriveAuthorizationProbe.Failure(R.string.gse_gms_failed),
                    )
                }
            }
    }

private suspend fun verifyPhoneResult(result: AuthorizationResult): GoogleDriveAuthorizationProbe.Account {
    val token = result.accessToken
    if (GoogleDriveAuthorizationProbe.SCOPE !in result.grantedScopes || token.isNullOrBlank()) {
        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_scope_missing)
    }
    return GoogleDriveAuthorizationProbe.verifyAccount(token)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileAuthorizationProbe(profileName: String, isCurrentProfile: () -> Boolean) {
    val context = LocalContext.current
    val tv = remember(context) { context.isTelevisionDevice() }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<ProbeState>(ProbeState.Idle) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var awaitingConsent by remember { mutableStateOf(false) }

    fun update(next: ProbeState) {
        if (isCurrentProfile()) state = next
    }

    fun launchProbe(block: suspend () -> Unit) {
        operation?.cancel()
        update(ProbeState.Working)
        operation = scope.launch {
            try {
                if (isCurrentProfile()) block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: GoogleDriveAuthorizationProbe.Failure) {
                awaitingConsent = false
                update(ProbeState.Failed(failure.reason, failure.code, failure.oauthError))
            } catch (failure: ApiException) {
                awaitingConsent = false
                update(ProbeState.Failed(R.string.gse_gms_failed, failure.statusCode))
            } catch (_: IOException) {
                awaitingConsent = false
                update(ProbeState.Failed(R.string.gse_network_failed))
            } catch (_: Exception) {
                awaitingConsent = false
                update(ProbeState.Failed(R.string.gse_unexpected_failed))
            }
        }
    }

    val authorizationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        // Ignore a late result from a dismissed probe or another profile.
        if (awaitingConsent && isCurrentProfile()) {
            awaitingConsent = false
            if (result.resultCode != Activity.RESULT_OK) {
                update(ProbeState.Failed(R.string.gse_access_denied))
            } else {
                launchProbe {
                    val grant = Identity.getAuthorizationClient(context)
                        .getAuthorizationResultFromIntent(result.data)
                    update(ProbeState.Verified(verifyPhoneResult(grant)))
                }
            }
        }
    }

    val busy = state is ProbeState.Working || state is ProbeState.Consent || state is ProbeState.TvCode
    if (state is ProbeState.TvCode) KeepScreenAwake()

    Card(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.gse_title), style = MaterialTheme.typography.titleMedium)
            // The user has already read the probe description before requesting a TV code.
            // Give the short-lived code and QR more room, particularly on 720p televisions.
            if (state !is ProbeState.TvCode) {
                Text(
                    stringResource(R.string.gse_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                stringResource(R.string.gse_profile, profileName),
                style = MaterialTheme.typography.titleSmall,
            )

            when (val current = state) {
                ProbeState.Idle -> Unit
                ProbeState.Working -> Text(stringResource(R.string.gse_authorizing))
                ProbeState.Consent -> Text(stringResource(R.string.gse_consent))
                is ProbeState.TvCode -> TvAuthorizationInstructions(current.prompt)
                is ProbeState.Verified -> {
                    Text(
                        stringResource(R.string.gse_verified),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(stringResource(R.string.gse_account, current.account.label))
                    Text(
                        stringResource(R.string.gse_no_history),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is ProbeState.Failed -> {
                    Text(stringResource(current.reason), color = MaterialTheme.colorScheme.error)
                    current.code?.let {
                        Text(
                            stringResource(R.string.gse_error_code, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    current.oauthError?.let {
                        Text(
                            stringResource(R.string.gse_oauth_error, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    enabled = !busy,
                    onClick = {
                        if (!isCurrentProfile()) return@Button
                        launchProbe {
                            if (tv) {
                                val account = GoogleDriveAuthorizationProbe.authorizeTv(context) {
                                    update(ProbeState.TvCode(it))
                                }
                                update(ProbeState.Verified(account))
                            } else {
                                val availability = GoogleApiAvailability.getInstance()
                                    .isGooglePlayServicesAvailable(context)
                                if (availability != ConnectionResult.SUCCESS) {
                                    throw GoogleDriveAuthorizationProbe.Failure(
                                        R.string.gse_gms_unavailable, availability,
                                    )
                                }
                                val result = requestPhoneAuthorization(context)
                                if (!isCurrentProfile()) return@launchProbe
                                if (result.hasResolution()) {
                                    val pending = result.pendingIntent
                                        ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_response_invalid)
                                    awaitingConsent = true
                                    update(ProbeState.Consent)
                                    authorizationLauncher.launch(
                                        IntentSenderRequest.Builder(pending.intentSender).build(),
                                    )
                                } else {
                                    update(ProbeState.Verified(verifyPhoneResult(result)))
                                }
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.gse_connect))
                }
                if (busy && !awaitingConsent) {
                    OutlinedButton(onClick = {
                        operation?.cancel()
                        update(ProbeState.Idle)
                    }) { Text(stringResource(R.string.common_cancel)) }
                } else if (state is ProbeState.Verified || state is ProbeState.Failed) {
                    OutlinedButton(onClick = { update(ProbeState.Idle) }) {
                        Text(stringResource(R.string.gse_clear))
                    }
                }
            }
        }
    }
}

/**
 * A scan opens Google's verification URL only. The user code remains visible separately,
 * exactly as returned by Google. No OAuth tokens, client credentials or device_code are
 * included in the QR. The manual flow remains available even if rendering fails.
 */
@Composable
private fun TvAuthorizationInstructions(prompt: GoogleDriveAuthorizationProbe.DevicePrompt) {
    val qrSize = 208.dp
    val qrPadding = 12.dp
    val qrContentPx = with(LocalDensity.current) { (qrSize - qrPadding - qrPadding).roundToPx() }
    val qr = remember(prompt.verificationUrl, qrContentPx) {
        QrCodes.render(prompt.verificationUrl, qrContentPx.coerceAtLeast(1))?.asImageBitmap()
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (qr != null && maxWidth >= 500.dp) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TvAuthorizationText(prompt, hasQr = true)
                }
                TvAuthorizationQr(qr, Modifier.size(qrSize), qrPadding)
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TvAuthorizationText(prompt, hasQr = qr != null)
                if (qr != null) {
                    TvAuthorizationQr(
                        qr,
                        Modifier.align(Alignment.CenterHorizontally).size(qrSize),
                        qrPadding,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvAuthorizationText(
    prompt: GoogleDriveAuthorizationProbe.DevicePrompt,
    hasQr: Boolean,
) {
    Text(stringResource(if (hasQr) R.string.gse_tv_qr_instructions else R.string.gse_tv_instructions))
    Text(prompt.verificationUrl, color = MaterialTheme.colorScheme.primary)
    Text(
        prompt.userCode,
        style = MaterialTheme.typography.displaySmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
    )
    Text(stringResource(R.string.gse_tv_waiting))
}

@Composable
private fun TvAuthorizationQr(
    bitmap: ImageBitmap,
    modifier: Modifier,
    padding: Dp,
) {
    Image(
        bitmap = bitmap,
        contentDescription = stringResource(R.string.gse_tv_qr_description),
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .padding(padding),
    )
}
