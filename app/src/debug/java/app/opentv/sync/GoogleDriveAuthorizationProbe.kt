/*
 * This file is part of OpenTV.
 * Copyright (C) 2026 The OpenTV Contributors
 * Licensed under the GNU General Public License v3.0 or later.
 */
package app.opentv.sync

import android.content.Context
import android.os.SystemClock
import androidx.annotation.StringRes
import app.opentv.R
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Debug-only authorization proof. Requests only drive.file and validates the grant by
 * reading the Drive account identity. A pane-scoped session can run explicit synthetic file tests.
 * No refresh token or access token is persisted, and no history is exported.
 * The limited-input client configuration is provided via ADB into app-private no-backup storage.
 */
internal object GoogleDriveAuthorizationProbe {

    const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    const val TV_CLIENT_FILE = "otv-gse-tv-client.json"

    private const val DEVICE_ENDPOINT = "https://oauth2.googleapis.com/device/code"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    private const val ABOUT_ENDPOINT = "https://www.googleapis.com/drive/v3/about"

    // Deliberately NOT ServiceLocator.httpClient: that client has a media-server auth interceptor.
    // No redirects, logging interceptors, cookies, provider credentials or persistent cache here.
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    // Not data classes: do not accidentally stringify account identifiers, secrets or responses.
    class Account(val label: String, val permissionId: String)
    class Session internal constructor(val account: Account, private val accessToken: String) {
        suspend fun test(action: GoogleDriveFileProbe.Action, tv: Boolean): GoogleDriveFileProbe.Result =
            GoogleDriveFileProbe.run(
                http, accessToken, action,
                if (tv) GoogleDriveFileProbe.Writer.TV else GoogleDriveFileProbe.Writer.ANDROID,
            )
    }

    suspend fun openSession(accessToken: String): Session = Session(verifyAccount(accessToken), accessToken)

    class DevicePrompt(val verificationUrl: String, val userCode: String)
    class Failure(
        @StringRes val reason: Int,
        val code: Int? = null,
        val oauthError: String? = null,
    ) : Exception()

    private class TvClient(val id: String, val secret: String)
    private class Reply(val status: Int, val json: JSONObject) {
        val successful: Boolean get() = status in 200..299
    }

    // Only known OAuth identifiers may reach the UI; never display error_description,
    // arbitrary server strings, request parameters, device codes, or tokens as diagnostics.
    private fun oauthFailure(@StringRes reason: Int, reply: Reply): Failure {
        val error = when (val code = reply.json.optString("error")) {
            "invalid_scope", "invalid_client", "unauthorized_client", "invalid_request",
            "invalid_grant", "unsupported_grant_type", "access_denied", "expired_token",
            "authorization_pending", "slow_down", "server_error", "temporarily_unavailable",
            "org_internal", "admin_policy_enforced", "rate_limit_exceeded", "invalid_token" -> code
            else -> if (code.isBlank()) null else "unknown_oauth_error"
        }
        return Failure(reason, reply.status, error)
    }

    private suspend fun readTvClient(context: Context): TvClient = withContext(Dispatchers.IO) {
        val file = File(context.noBackupFilesDir, TV_CLIENT_FILE)
        if (!file.isFile) throw Failure(R.string.gse_client_missing)
        if (file.length() !in 1L..65536L) throw Failure(R.string.gse_client_invalid)

        // Google's downloaded limited-input client JSON normally contains an "installed" object.
        // Also accept the equivalent flat client_id/client_secret pair for local debug provisioning.
        val root = try { JSONObject(file.readText(Charsets.UTF_8)) }
        catch (_: Exception) { throw Failure(R.string.gse_client_invalid) }
        val config = root.optJSONObject("installed") ?: root
        val id = config.optString("client_id").trim()
        val secret = config.optString("client_secret").trim()
        if (!id.endsWith(".apps.googleusercontent.com") || secret.isEmpty()) {
            throw Failure(R.string.gse_client_invalid)
        }
        TvClient(id, secret)
    }

    private suspend fun execute(request: Request): Reply = withContext(Dispatchers.IO) {
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            // Do not expose OAuth error_description, URLs, headers or response bodies to logs/UI.
            val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
            Reply(response.code, json)
        }
    }

    private suspend fun post(url: String, vararg fields: Pair<String, String>): Reply {
        val form = FormBody.Builder()
        fields.forEach { (name, value) -> form.add(name, value) }
        return execute(Request.Builder().url(url).post(form.build()).build())
    }

    /** Both Android authorization and the TV device flow have to pass this same read-only check. */
    private suspend fun verifyAccount(accessToken: String): Account {
        if (accessToken.isBlank()) throw Failure(R.string.gse_scope_missing)
        val url = ABOUT_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("fields", "user(displayName,emailAddress,permissionId)")
            .build()
        val reply = execute(
            Request.Builder().url(url)
                .header("Authorization", "Bearer $accessToken")
                .get().build(),
        )
        if (!reply.successful) throw Failure(R.string.gse_drive_failed, reply.status)

        val user = reply.json.optJSONObject("user")
            ?: throw Failure(R.string.gse_identity_missing)
        val label = user.optString("emailAddress").ifBlank { user.optString("displayName") }
        val permissionId = user.optString("permissionId")
        if (label.isBlank() || permissionId.isBlank()) throw Failure(R.string.gse_identity_missing)
        return Account(label, permissionId)
    }

    /** The UI owns the coroutine. Leaving the pane or cancelling stops future polling requests. */
    suspend fun authorizeTv(
        context: Context,
        onPrompt: (DevicePrompt) -> Unit,
    ): Session {
        val client = readTvClient(context)
        val start = post(DEVICE_ENDPOINT, "client_id" to client.id, "scope" to SCOPE)
        if (!start.successful) throw oauthFailure(R.string.gse_device_request_failed, start)

        val deviceCode = start.json.optString("device_code")
        val userCode = start.json.optString("user_code")
        val verificationUrl = start.json.optString("verification_url")
            .ifBlank { start.json.optString("verification_uri") }
        val expires = start.json.optLong("expires_in", 0L)
        if (deviceCode.isBlank() || userCode.isBlank() || verificationUrl.isBlank() || expires <= 0L) {
            throw Failure(R.string.gse_response_invalid)
        }

        // Use server interval and expiry; impose a conservative one-hour bound on a debug probe.
        var interval = start.json.optLong("interval", 5L).coerceAtLeast(5L)
        val deadline = SystemClock.elapsedRealtime() + expires.coerceAtMost(3600L) * 1000L
        onPrompt(DevicePrompt(verificationUrl, userCode))

        while (true) {
            // Compare before multiplication, so an unexpected large interval cannot overflow.
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L || interval > remaining / 1000L) {
                throw Failure(R.string.gse_code_expired)
            }
            delay(interval * 1000L)
            if (SystemClock.elapsedRealtime() >= deadline) throw Failure(R.string.gse_code_expired)

            val token = post(
                TOKEN_ENDPOINT,
                "client_id" to client.id,
                "client_secret" to client.secret,
                "device_code" to deviceCode,
                "grant_type" to DEVICE_GRANT,
            )
            if (SystemClock.elapsedRealtime() >= deadline) throw Failure(R.string.gse_code_expired)
            if (token.successful) {
                val access = token.json.optString("access_token")
                val scopes = token.json.optString("scope")
                if (scopes.isNotBlank() && SCOPE !in scopes.split(Regex("\\s+"))) {
                    throw Failure(R.string.gse_scope_missing)
                }
                // Deliberately do not extract or persist the refresh token in this first test.
                return openSession(access)
            }

            when (token.json.optString("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5L
                "access_denied" -> throw oauthFailure(R.string.gse_access_denied, token)
                "expired_token" -> throw oauthFailure(R.string.gse_code_expired, token)
                else -> throw oauthFailure(R.string.gse_token_failed, token)
            }
        }
    }
}
