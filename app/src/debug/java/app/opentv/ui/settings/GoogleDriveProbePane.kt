/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.ui.settings

import android.accounts.Account
import android.accounts.AccountManager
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.opentv.R
import app.opentv.core.KeepScreenAwake
import app.opentv.core.ServiceLocator
import app.opentv.core.isTelevisionDevice
import app.opentv.pairing.QrCodes
import app.opentv.sync.GoogleDriveAuthorizationProbe
import app.opentv.sync.GoogleDriveAutoSync
import app.opentv.sync.GoogleDriveProfileLinkStore
import app.opentv.sync.GoogleDriveProfileSlots
import app.opentv.ui.ChoiceChip
import app.opentv.ui.OnOffSwitch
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
import kotlinx.coroutines.ensureActive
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
    val profile = profiles.firstOrNull { it.id == profileId }
    // Do not authorize or persist against an ID that has not been loaded from the database.
    if (profile == null) {
        Text(stringResource(R.string.gse_profile_loading))
        return
    }
    val localProfileId = profile.id
    key(localProfileId) {
        ProfileAuthorizationProbe(localProfileId, profile.name) {
            graph.settings.activeProfileId.value == localProfileId &&
                !GoogleDriveProfileLinkStore.isRetired(localProfileId)
        }
    }
}

private sealed interface PaneState {
    data object Loading : PaneState
    data object Idle : PaneState
    data object ChoosingAccount : PaneState
    data object Consent : PaneState
    data object Authorizing : PaneState
    data object Restoring : PaneState
    data object Saving : PaneState
    data object CloudWorking : PaneState
    data object LocalWorking : PaneState
    data object NeedsConsent : PaneState
    class TvCode(val prompt: GoogleDriveAuthorizationProbe.DevicePrompt) : PaneState
    class Failed(@StringRes val reason: Int, val code: Int? = null, val oauthError: String? = null) : PaneState
}

private sealed interface Confirmation {
    class Create(val label: String) : Confirmation
    class Bind(val slot: GoogleDriveProfileSlots.Slot) : Confirmation
    data object Unlink : Confirmation
    data object Disconnect : Confirmation
}

private suspend fun requestPhoneAuthorization(context: Context, selectedAccount: String): AuthorizationResult =
    suspendCancellableCoroutine { continuation ->
        val request = AuthorizationRequest.builder()
            .setAccount(Account(selectedAccount, "com.google"))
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

private suspend fun verifyPhoneResult(
    result: AuthorizationResult, selectedAccount: String,
): GoogleDriveAuthorizationProbe.Session {
    val token = result.accessToken
    if (GoogleDriveAuthorizationProbe.SCOPE !in result.grantedScopes || token.isNullOrBlank()) {
        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_scope_missing)
    }
    val session = GoogleDriveAuthorizationProbe.openSession(token)
    // The Drive permission ID remains the authoritative identity for the saved link.
    if (session.account.email?.equals(selectedAccount, ignoreCase = true) == false) {
        throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
    }
    return session
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileAuthorizationProbe(
    profileId: Long,
    profileName: String,
    isCurrentProfile: () -> Boolean,
) {
    val context = LocalContext.current
    val tv = remember(context) { context.isTelevisionDevice() }
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<PaneState>(PaneState.Loading) }
    var operation by remember { mutableStateOf<Job?>(null) }
    var link by remember { mutableStateOf<GoogleDriveProfileLinkStore.Link?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var verifiedLink by remember { mutableStateOf(false) }
    var slots by remember { mutableStateOf<List<GoogleDriveProfileSlots.Slot>?>(null) }
    var session by remember { mutableStateOf<GoogleDriveAuthorizationProbe.Session?>(null) }
    var phoneAccount by remember { mutableStateOf<String?>(null) }
    var pendingPhoneAccount by remember { mutableStateOf<String?>(null) }
    var confirmation by remember { mutableStateOf<Confirmation?>(null) }
    val statuses by GoogleDriveAutoSync.status.collectAsState()
    val autoStatus = statuses[profileId]?.takeIf { it.slotId == link?.slot?.id }

    fun checkCurrent() {
        if (!isCurrentProfile()) throw CancellationException("Profile changed")
    }

    fun update(next: PaneState) {
        if (isCurrentProfile()) state = next
    }

    fun launchWork(initial: PaneState, block: suspend () -> Unit) {
        if (operation?.isActive == true || !isCurrentProfile()) return
        update(initial)
        operation = scope.launch {
            try {
                checkCurrent()
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: GoogleDriveAuthorizationProbe.Failure) {
                ensureActive()
                pendingPhoneAccount = null
                if (failure.code == 401 || failure.reason in setOf(
                        R.string.gse_refresh_expired, R.string.gse_refresh_failed,
                        R.string.gse_saved_account_mismatch, R.string.gse_saved_client_changed,
                        R.string.gse_secure_store_failed, R.string.gse_scope_missing,
                    )
                ) {
                    session = null
                    verifiedLink = false
                    slots = null
                }
                update(PaneState.Failed(failure.reason, failure.code, failure.oauthError))
            } catch (failure: ApiException) {
                ensureActive()
                pendingPhoneAccount = null
                update(PaneState.Failed(R.string.gse_gms_failed, failure.statusCode))
            } catch (_: IOException) {
                ensureActive()
                pendingPhoneAccount = null
                update(PaneState.Failed(R.string.gse_network_failed))
            } catch (_: Exception) {
                ensureActive()
                pendingPhoneAccount = null
                update(PaneState.Failed(R.string.gse_unexpected_failed))
            }
        }
    }

    suspend fun freshSession(): GoogleDriveAuthorizationProbe.Session {
        checkCurrent()
        val old = session ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_scope_missing)
        val grant = if (tv) GoogleDriveAuthorizationProbe.refreshIfNeeded(context, profileId, old) else old
        checkCurrent()
        if (link?.permissionId?.let { it != grant.account.permissionId } == true) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
        }
        session = grant
        return grant
    }

    suspend fun refreshCloud() {
        verifiedLink = false
        slots = null
        update(PaneState.CloudWorking)
        val grant = freshSession()
        val saved = link
        if (saved == null) {
            val available = grant.listSlots()
            checkCurrent()
            slots = available
        } else {
            grant.verifySlot(saved.slot)
            checkCurrent()
            verifiedLink = true
        }
        update(PaneState.Idle)
    }

    suspend fun acceptSession(grant: GoogleDriveAuthorizationProbe.Session, selectedAccount: String? = null) {
        checkCurrent()
        val saved = link
        if (saved != null && (saved.permissionId != grant.account.permissionId ||
                saved.phoneAccount != selectedAccount)) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
        }
        session = grant
        phoneAccount = selectedAccount
        pendingPhoneAccount = null
        refreshCloud()
    }

    val authorizationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val selected = pendingPhoneAccount
        if (state is PaneState.Consent && selected != null && isCurrentProfile()) {
            if (result.resultCode != Activity.RESULT_OK) {
                pendingPhoneAccount = null
                update(PaneState.Failed(R.string.gse_access_denied))
            } else {
                launchWork(PaneState.Authorizing) {
                    val grant = Identity.getAuthorizationClient(context)
                        .getAuthorizationResultFromIntent(result.data)
                    acceptSession(verifyPhoneResult(grant, selected), selected)
                    if (link?.enabled == true) GoogleDriveAutoSync.authorizationRestored(context, profileId)
                }
            }
        }
    }

    fun checkPlayServices() {
        val availability = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
        if (availability != ConnectionResult.SUCCESS) {
            throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_gms_unavailable, availability)
        }
    }

    suspend fun authorizePhone(selected: String, interactive: Boolean) {
        checkPlayServices()
        val result = requestPhoneAuthorization(context, selected)
        checkCurrent()
        if (result.hasResolution()) {
            if (!interactive) {
                // Never open a consent screen merely because the user entered settings.
                update(PaneState.NeedsConsent)
                return
            }
            val pending = result.pendingIntent
                ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_response_invalid)
            pendingPhoneAccount = selected
            update(PaneState.Consent)
            authorizationLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
        } else {
            acceptSession(verifyPhoneResult(result, selected), selected)
            if (interactive && link?.enabled == true) GoogleDriveAutoSync.authorizationRestored(context, profileId)
        }
    }

    val accountPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (state is PaneState.ChoosingAccount && isCurrentProfile()) {
            val name = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            val type = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE)
            if (result.resultCode != Activity.RESULT_OK || name.isNullOrBlank() || type != "com.google") {
                update(PaneState.Failed(R.string.gse_access_denied))
            } else {
                launchWork(PaneState.Authorizing) { authorizePhone(name, interactive = true) }
            }
        }
    }

    // Restore only the selected local profile. TV retains the encrypted 04-T1 authorization.
    // Mobile uses its saved account with Google Play Services; no refresh token is stored.
    LaunchedEffect(profileId) {
        launchWork(PaneState.Loading) {
            link = GoogleDriveProfileLinkStore.read(context, profileId)
            checkCurrent()
            loaded = true
            if (tv) {
                update(PaneState.Restoring)
                val grant = GoogleDriveAuthorizationProbe.restoreTv(context, profileId)
                if (grant == null) update(PaneState.Idle) else acceptSession(grant)
            } else {
                val savedAccount = link?.phoneAccount
                if (savedAccount == null) update(PaneState.Idle) else {
                    update(PaneState.Restoring)
                    authorizePhone(savedAccount, interactive = false)
                }
            }
        }
    }

    val waitingForTv = state is PaneState.TvCode
    val busy = when (state) {
        PaneState.Idle, PaneState.NeedsConsent, is PaneState.Failed -> false
        else -> true
    }
    if (waitingForTv) KeepScreenAwake()

    fun connect() {
        if (busy || !loaded || operation?.isActive == true || !isCurrentProfile()) return
        if (tv) {
            launchWork(PaneState.Restoring) {
                acceptSession(GoogleDriveAuthorizationProbe.connectTv(
                    context, profileId,
                    onPrompt = { update(PaneState.TvCode(it)) },
                    onSaving = { update(PaneState.Saving) },
                    expectedPermissionId = link?.permissionId,
                ))
                if (link?.enabled == true) GoogleDriveAutoSync.authorizationRestored(context, profileId)
            }
        } else {
            val savedAccount = link?.phoneAccount
            if (savedAccount != null) {
                launchWork(PaneState.Authorizing) { authorizePhone(savedAccount, interactive = true) }
            } else {
                try {
                    checkPlayServices()
                    update(PaneState.ChoosingAccount)
                    accountPicker.launch(AccountManager.newChooseAccountIntent(
                        null, null, arrayOf("com.google"), null, null, null, null,
                    ))
                } catch (e: GoogleDriveAuthorizationProbe.Failure) {
                    update(PaneState.Failed(e.reason, e.code, e.oauthError))
                } catch (_: Exception) {
                    update(PaneState.Failed(R.string.gse_gms_failed))
                }
            }
        }
    }

    fun bind(selected: GoogleDriveProfileSlots.Slot?, newLabel: String? = null) {
        if (busy || link != null || slots == null || session == null || !isCurrentProfile()) return
        launchWork(PaneState.CloudWorking) {
            // Any failed creation is uncertain; refresh the list before allowing another create.
            slots = null
            val grant = freshSession()
            val slot = if (newLabel != null) grant.createSlot(newLabel)
                else grant.verifySlot(selected ?: throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_slot_invalid))
            checkCurrent()
            val binding = GoogleDriveProfileLinkStore.Link(
                grant.account.permissionId, grant.account.label, phoneAccount, slot, enabled = true,
            )
            if (!tv && binding.phoneAccount == null) {
                throw GoogleDriveAuthorizationProbe.Failure(R.string.gse_saved_account_mismatch)
            }
            GoogleDriveProfileLinkStore.save(context, profileId, binding)
            checkCurrent()
            link = binding
            verifiedLink = true
            GoogleDriveAutoSync.linkChanged(context, profileId)
            update(PaneState.Idle)
        }
    }

    fun changeEnabled(enabled: Boolean) {
        val previous = link ?: return
        if (busy || !isCurrentProfile() || (enabled && (!verifiedLink || session == null))) return
        launchWork(PaneState.LocalWorking) {
            val updated = previous.copy(enabled = enabled)
            GoogleDriveProfileLinkStore.save(context, profileId, updated)
            checkCurrent()
            link = updated
            GoogleDriveAutoSync.linkChanged(context, profileId, preserveSlotId = updated.slot.id)
            update(PaneState.Idle)
        }
    }

    fun syncNow() {
        val binding = link ?: return
        if (busy || !verifiedLink || session == null || !isCurrentProfile() ||
            autoStatus?.phase == GoogleDriveAutoSync.Phase.WORKING) return
        GoogleDriveAutoSync.syncNow(context.applicationContext, profileId, binding)
    }

    fun unlink(disconnect: Boolean) {
        if (busy || !isCurrentProfile()) return
        launchWork(PaneState.LocalWorking) {
            verifiedLink = false
            slots = null
            if (disconnect) {
                session = null
                phoneAccount = null
            }
            GoogleDriveProfileLinkStore.forget(context, profileId)
            GoogleDriveAutoSync.linkChanged(context, profileId)
            checkCurrent()
            link = null
            loaded = true
            if (disconnect && tv) GoogleDriveAuthorizationProbe.disconnectTv(context, profileId)
            if (!disconnect && session != null) refreshCloud() else update(PaneState.Idle)
        }
    }

    // Cloud IDs stay internal, except when two names are identical and need disambiguation.
    fun slotLabel(slot: GoogleDriveProfileSlots.Slot): String =
        if ((slots?.count { it.label == slot.label } ?: 0) > 1)
            context.getString(R.string.gse_slot_option, slot.label, slot.id.take(8))
        else slot.label

    confirmation?.let { item ->
        val message = when (item) {
            is Confirmation.Create -> stringResource(R.string.gse_confirm_create, item.label, profileName)
            is Confirmation.Bind -> stringResource(R.string.gse_confirm_bind, slotLabel(item.slot), profileName)
            Confirmation.Unlink -> stringResource(R.string.gse_confirm_unlink)
            Confirmation.Disconnect -> stringResource(R.string.gse_confirm_disconnect)
        }
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(R.string.gse_confirm_title)) },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = {
                    confirmation = null
                    when (item) {
                        is Confirmation.Create -> bind(null, item.label)
                        is Confirmation.Bind -> bind(item.slot)
                        Confirmation.Unlink -> unlink(false)
                        Confirmation.Disconnect -> unlink(true)
                    }
                }) { Text(stringResource(R.string.gse_confirm_action)) }
            },
            dismissButton = {
                OutlinedButton(onClick = { confirmation = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }

    val connected = session
    val saved = link
    // ProfileAuthorizationProbe is keyed by the local profile; a new cloud binding
    // also starts with both sections collapsed. No diagnostic state is persisted.
    var detailsExpanded by remember(saved?.slot?.id) { mutableStateOf(false) }
    var manageExpanded by remember(saved?.slot?.id) { mutableStateOf(false) }
    val failure = state as? PaneState.Failed
    val status = autoStatus

    Card(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
        Column(
            Modifier.padding(if (waitingForTv) 16.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (waitingForTv) 8.dp else 12.dp),
        ) {
            Text(stringResource(R.string.gse_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.gse_profile, profileName), style = MaterialTheme.typography.bodyMedium)

            if (waitingForTv) {
                // Keep QR/device authorization and its cancel action unchanged.
                TvAuthorizationInstructions((state as PaneState.TvCode).prompt)
                OutlinedButton(onClick = {
                    if (state !is PaneState.TvCode) return@OutlinedButton
                    operation?.cancel()
                    session = null
                    update(PaneState.Idle)
                }) { Text(stringResource(R.string.common_cancel)) }
            } else {
                if (saved != null) {
                    DriveSettingsField(
                        R.string.gse_settings_account_title,
                        connected?.account?.label ?: saved.accountLabel,
                    )
                    DriveSettingsField(R.string.gse_settings_linked_profile, saved.slot.label)
                    Text(
                        stringResource(if (verifiedLink) R.string.gse_link_verified else R.string.gse_link_not_verified),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (verifiedLink) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(stringResource(R.string.gse_settings_auto_title),
                                style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(if (saved.enabled) R.string.gse_settings_auto_on else R.string.gse_settings_auto_off),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        // The exact native switch used by NasPane. Turning OFF is allowed
                        // even offline. Turning ON still requires the verified link/session.
                        // Keep this native focus target stable during a local save; the
                        // existing busy/operation guards reject repeated input.
                        if (saved.enabled || (verifiedLink && connected != null)) {
                            OnOffSwitch(checked = saved.enabled, onCheckedChange = { enabled ->
                                if (enabled != saved.enabled && !busy && isCurrentProfile() &&
                                    (!enabled || (verifiedLink && connected != null))) {
                                    changeEnabled(enabled)
                                }
                            })
                        } else {
                            // An unverified, already disabled link cannot be re-enabled.
                            // A genuinely disabled control, not an interactive no-op.
                            Switch(checked = false, onCheckedChange = null, enabled = false)
                        }
                    }
                    if (!saved.enabled && (!verifiedLink || connected == null) && !busy) {
                        Text(stringResource(R.string.gse_settings_verify_to_enable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider()
                } else if (connected != null) {
                    Text(stringResource(R.string.gse_verified), color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.titleMedium)
                    DriveSettingsField(R.string.gse_settings_account_title, connected.account.label)
                    Text(stringResource(R.string.gse_select_slot), style = MaterialTheme.typography.bodyMedium)
                    val available = slots
                    if (available != null) {
                        if (available.isEmpty()) Text(stringResource(R.string.gse_no_slots))
                        for (slot in available) {
                            key(slot.id) {
                                OutlinedButton(enabled = !busy, onClick = { confirmation = Confirmation.Bind(slot) }) {
                                    Text(slotLabel(slot))
                                }
                            }
                        }
                    }
                } else if (!busy) {
                    Text(stringResource(if (tv) R.string.gse_tv_persistent_description else R.string.gse_description),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                when (val current = state) {
                    PaneState.Loading -> Text(stringResource(R.string.gse_profile_loading))
                    PaneState.ChoosingAccount -> Text(stringResource(R.string.gse_choose_account))
                    PaneState.Authorizing -> Text(stringResource(R.string.gse_authorizing))
                    PaneState.Restoring -> Text(stringResource(R.string.gse_check_saved))
                    PaneState.Saving -> Text(stringResource(R.string.gse_tv_saving))
                    PaneState.Consent -> Text(stringResource(R.string.gse_consent))
                    PaneState.NeedsConsent -> Text(stringResource(R.string.gse_reconnect_required))
                    PaneState.CloudWorking -> Text(stringResource(R.string.gse_slot_working))
                    PaneState.LocalWorking -> Text(stringResource(R.string.gse_link_working))
                    is PaneState.Failed -> {
                        // The creation warning is useful only before a profile is linked.
                        // All other specific reasons remain visible, including account mismatch.
                        val reason = if (saved != null) linkedPaneFailureMessage(current.reason) else current.reason
                        Text(stringResource(reason), color = MaterialTheme.colorScheme.error)
                    }
                    PaneState.Idle, is PaneState.TvCode -> Unit
                }

                if (saved != null) {
                    val phase = status?.phase
                    val message = when {
                        phase == GoogleDriveAutoSync.Phase.WORKING -> R.string.gse_history_working
                        phase == GoogleDriveAutoSync.Phase.RETRY -> R.string.gse_auto_retry
                        phase == GoogleDriveAutoSync.Phase.ATTENTION -> R.string.gse_auto_attention
                        phase == GoogleDriveAutoSync.Phase.DEFERRED -> R.string.gse_auto_deferred
                        // Do not present an old success as present connectivity while
                        // settings is reporting a failed/pending authorization check.
                        phase == GoogleDriveAutoSync.Phase.SUCCESS && verifiedLink && connected != null &&
                            failure == null && state !is PaneState.NeedsConsent -> R.string.gse_auto_success
                        !saved.enabled -> R.string.gse_settings_sync_off
                        else -> R.string.gse_auto_waiting
                    }
                    val attention = message == R.string.gse_auto_attention || message == R.string.gse_auto_retry
                    val tint = when {
                        message == R.string.gse_auto_attention -> MaterialTheme.colorScheme.error
                        message == R.string.gse_settings_sync_off -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.primary
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (message == R.string.gse_history_working) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(when {
                                message == R.string.gse_auto_success -> Icons.Filled.CheckCircle
                                attention -> Icons.Filled.Warning
                                else -> Icons.Filled.Info
                            }, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
                        }
                        Text(stringResource(message), modifier = Modifier.weight(1f), color = tint,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    if (status != null && status.lastSuccessMillis > 0L) {
                        val date = java.util.Date(status.lastSuccessMillis)
                        val day = android.text.format.DateFormat.getDateFormat(context).format(date)
                        val time = android.text.format.DateFormat.getTimeFormat(context).format(date)
                        Text(stringResource(R.string.gse_auto_last, day, time),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (phase == GoogleDriveAutoSync.Phase.ATTENTION) {
                        status?.reason?.let {
                            val reason = linkedPaneFailureMessage(it)
                            if (reason != message && reason != failure?.let { failed -> linkedPaneFailureMessage(failed.reason) }) {
                                Text(stringResource(reason), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    // Manual sync is independent of the automatic preference.
                    // The verified link/session and the serialized worker remain mandatory.
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy && connected != null && verifiedLink &&
                            phase != GoogleDriveAutoSync.Phase.WORKING,
                        onClick = { syncNow() },
                    ) { Text(stringResource(R.string.gse_auto_now)) }
                }

                // Keep the existing auto recovery behavior. For manual-only work,
                // reconnect is meaningful for authorization issues, not an interrupted tap.
                val reconnectNeeded = status?.phase == GoogleDriveAutoSync.Phase.ATTENTION &&
                    (saved?.enabled == true || status?.reason?.let { reason ->
                        reason in setOf(
                            R.string.gse_auto_reconnect, R.string.gse_refresh_expired,
                            R.string.gse_scope_missing, R.string.gse_saved_account_mismatch,
                            R.string.gse_saved_client_changed, R.string.gse_gms_unavailable,
                            R.string.gse_secure_store_failed,
                        )
                    } == true)
                // Primary recovery and first-time setup actions stay visible.
                if (connected == null || saved == null || (!busy && reconnectNeeded)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (connected == null) {
                            Button(enabled = !busy && loaded, onClick = { connect() }) {
                                Text(stringResource(if (saved != null || state is PaneState.Failed)
                                    R.string.gse_reconnect else R.string.gse_connect))
                            }
                        } else if (saved == null) {
                            val proposed = GoogleDriveProfileSlots.proposedLabel(profileName)
                            Button(enabled = !busy && slots != null && GoogleDriveProfileSlots.validLabel(proposed),
                                onClick = { confirmation = Confirmation.Create(proposed) }) {
                                Text(stringResource(R.string.gse_create_slot))
                            }
                            OutlinedButton(enabled = !busy, onClick = { launchWork(PaneState.CloudWorking) { refreshCloud() } }) {
                                Text(stringResource(R.string.gse_reload_slots))
                            }
                        } else if (!busy && reconnectNeeded) {
                            OutlinedButton(onClick = { connect() }) { Text(stringResource(R.string.gse_reconnect)) }
                        }
                    }
                }

                // Diagnostics are kept verbatim (including removal counts), collapsed
                // by default. Recovery messages are not hidden behind this control.
                if (saved != null || failure?.code != null || failure?.oauthError != null) {
                    HorizontalDivider()
                    DriveSettingsSectionButton(
                        R.string.gse_settings_details, detailsExpanded,
                        management = false, onClick = { detailsExpanded = !detailsExpanded },
                    )
                    if (detailsExpanded) {
                        if (saved != null) {
                            Text(stringResource(R.string.gse_preview_only), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (saved != null && status?.read == null && status?.write == null) {
                            Text(stringResource(R.string.gse_settings_no_results), style = MaterialTheme.typography.bodySmall)
                        }
                        status?.read?.let { result ->
                            Text(if (result.files == 0) stringResource(R.string.gse_history_empty) else
                                stringResource(R.string.gse_history_read_done, result.files, result.positions,
                                    result.applied, result.skipped, result.seriesRequested),
                                style = MaterialTheme.typography.bodySmall)
                            if (result.removals > 0 || result.removed > 0) {
                                Text(stringResource(R.string.gse_removal_read_count, result.removals, result.removed),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        status?.write?.let { result ->
                            Text(stringResource(if (result.changed) R.string.gse_history_write_done
                                else R.string.gse_history_unchanged, result.positions, result.skipped),
                                style = MaterialTheme.typography.bodySmall)
                            if (result.removals > 0) {
                                Text(stringResource(R.string.gse_removal_write_count, result.removals),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        if (status != null && status.phase == GoogleDriveAutoSync.Phase.RETRY) {
                            status.reason?.takeIf { it != R.string.gse_auto_retry }?.let {
                                Text(stringResource(linkedPaneFailureMessage(it)), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        failure?.code?.let { Text(stringResource(R.string.gse_error_code, it),
                            style = MaterialTheme.typography.bodySmall) }
                        failure?.oauthError?.let { Text(stringResource(R.string.gse_oauth_error, it),
                            style = MaterialTheme.typography.bodySmall) }
                    }
                }

                // No unrelated actions for an unlinked, never-connected profile.
                // Check, unlink and disconnect retain their original handlers and dialogs.
                if (saved != null || connected != null || failure != null) {
                    HorizontalDivider()
                    DriveSettingsSectionButton(
                        R.string.gse_settings_manage, manageExpanded,
                        management = true, onClick = { manageExpanded = !manageExpanded },
                    )
                    if (manageExpanded) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (saved != null && connected != null && !verifiedLink) {
                                OutlinedButton(enabled = !busy,
                                    onClick = { launchWork(PaneState.CloudWorking) { refreshCloud() } }) {
                                    Text(stringResource(R.string.gse_verify_link))
                                }
                            }
                            if (saved != null) {
                                OutlinedButton(enabled = !busy, onClick = { confirmation = Confirmation.Unlink }) {
                                    Text(stringResource(R.string.gse_unlink))
                                }
                            }
                            OutlinedButton(enabled = !busy, onClick = { confirmation = Confirmation.Disconnect }) {
                                Text(stringResource(R.string.gse_disconnect))
                            }
                        }
                    }
                }
            }
        }
    }
}

@StringRes
private fun linkedPaneFailureMessage(@StringRes reason: Int): Int = when (reason) {
    R.string.gse_network_failed -> R.string.gse_settings_network_failed_linked
    R.string.gse_unexpected_failed -> R.string.gse_settings_unexpected_failed_linked
    else -> reason
}

@Composable
private fun DriveSettingsField(@StringRes label: Int, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun DriveSettingsSectionButton(
    @StringRes title: Int,
    expanded: Boolean,
    management: Boolean,
    onClick: () -> Unit,
) {
    val expansion = stringResource(if (expanded) R.string.gse_settings_expanded else R.string.gse_settings_collapsed)
    // A native focusable button rather than an ad-hoc clickable row. The header
    // remains composed when expanded/collapsed so D-pad focus can stay on it.
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().semantics { stateDescription = expansion },
    ) {
        Icon(if (management) Icons.Filled.Settings else Icons.Filled.Info,
            contentDescription = null, modifier = Modifier.size(18.dp))
        Text(stringResource(title), modifier = Modifier.weight(1f).padding(horizontal = 8.dp))
        Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            contentDescription = null, modifier = Modifier.size(20.dp))
    }
}

/**
 * A scan opens Google's verification URL only. The user code remains visible separately,
 * exactly as returned by Google. No OAuth tokens, client credentials or device_code are
 * included in the QR. The manual flow remains available even if rendering fails.
 */
@Composable
private fun TvAuthorizationInstructions(prompt: GoogleDriveAuthorizationProbe.DevicePrompt) {
    val qrSize = 164.dp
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
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TvAuthorizationText(prompt, hasQr = true)
                }
                TvAuthorizationQr(qr, Modifier.size(qrSize), qrPadding)
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
