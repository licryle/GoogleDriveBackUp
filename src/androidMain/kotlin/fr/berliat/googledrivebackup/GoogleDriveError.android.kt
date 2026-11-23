package fr.berliat.googledrivebackup

import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.HttpResponseException

import kotlinx.coroutines.CancellationException
import java.io.IOException

/**
 * Maps a platform exception to [GoogleDriveError].
 *
 * Returns `null` only for user cancellation, which callers translate into
 * [GoogleDriveState.NoAccountSelected]. Never reports cancellation as an error.
 */
internal fun Throwable.toGoogleDriveError(source: GoogleDriveError.Source): GoogleDriveError? {
    if (this is CancellationException) return null
    if (this is GoogleDriveError) return this

    return when (this) {
        is ApiException -> toGoogleDriveError(source)
        is GoogleJsonResponseException -> toGoogleDriveError(source)
        is HttpResponseException -> toGoogleDriveError(source)
        is IOException -> GoogleDriveError(
            kind = GoogleDriveError.Kind.TRANSIENT,
            message = message ?: "Google Drive network request failed.",
            source = source,
            original = this
        )
        is SecurityException -> GoogleDriveError(
            kind = GoogleDriveError.Kind.AUTH_REQUIRED,
            message = message ?: "Google Drive permission was denied.",
            source = source,
            original = this
        )
        is IllegalArgumentException -> GoogleDriveError(
            kind = GoogleDriveError.Kind.DEVELOPER,
            message = message ?: "Google Drive rejected an invalid request.",
            source = source,
            original = this
        )
        else -> GoogleDriveError(
            kind = GoogleDriveError.Kind.UNKNOWN,
            message = message ?: "Google Drive returned an unexpected error.",
            source = source,
            original = this
        )
    }
}

/** Same as [toGoogleDriveError] but always returns a typed error. */
internal fun Throwable.toGoogleDriveErrorOrUnknown(source: GoogleDriveError.Source): GoogleDriveError =
    toGoogleDriveError(source) ?: GoogleDriveError(
        kind = GoogleDriveError.Kind.UNKNOWN,
        message = "Google Drive operation was cancelled unexpectedly.",
        source = source,
        original = this
    )

private fun ApiException.toGoogleDriveError(source: GoogleDriveError.Source): GoogleDriveError? {
    val kind = when (statusCode) {
        // Google's sign-in flow also uses its own cancellation code, which is
        // what the authorization activity typically returns when the user
        // dismisses the account picker / consent screen.
        CommonStatusCodes.CANCELED,
        SIGN_IN_CANCELLED -> return null

        CommonStatusCodes.NETWORK_ERROR,
        CommonStatusCodes.TIMEOUT,
        CommonStatusCodes.INTERRUPTED,
        SIGN_IN_CURRENTLY_IN_PROGRESS -> GoogleDriveError.Kind.TRANSIENT

        SIGN_IN_FAILED -> GoogleDriveError.Kind.AUTH_REQUIRED

        CommonStatusCodes.SIGN_IN_REQUIRED,
        CommonStatusCodes.RESOLUTION_REQUIRED,
        CommonStatusCodes.INVALID_ACCOUNT -> GoogleDriveError.Kind.AUTH_REQUIRED

        ConnectionResult.SERVICE_MISSING,
        ConnectionResult.SERVICE_VERSION_UPDATE_REQUIRED,
        ConnectionResult.SERVICE_DISABLED,
        ConnectionResult.SERVICE_INVALID -> GoogleDriveError.Kind.UNAVAILABLE

        CommonStatusCodes.DEVELOPER_ERROR,
        CommonStatusCodes.INTERNAL_ERROR -> GoogleDriveError.Kind.DEVELOPER

        else -> GoogleDriveError.Kind.UNKNOWN
    }

    return GoogleDriveError(
        kind = kind,
        message = statusMessage ?: defaultMessage(kind),
        source = source,
        code = statusCode.toLong(),
        reason = CommonStatusCodes.getStatusCodeString(statusCode),
        original = this
    )
}

private fun GoogleJsonResponseException.toGoogleDriveError(
    source: GoogleDriveError.Source
): GoogleDriveError {
    val apiError = details?.errors?.firstOrNull()
    val kind = classifyHttpStatus(statusCode, apiError?.reason)

    return GoogleDriveError(
        kind = kind,
        message = apiError?.message ?: details?.message ?: statusMessage ?: defaultMessage(kind),
        source = source,
        code = details?.code?.toLong() ?: statusCode.toLong(),
        domain = apiError?.domain,
        httpStatus = statusCode,
        reason = apiError?.reason,
        original = this
    )
}

private fun HttpResponseException.toGoogleDriveError(
    source: GoogleDriveError.Source
): GoogleDriveError {
    val kind = classifyHttpStatus(statusCode, null)
    return GoogleDriveError(
        kind = kind,
        message = statusMessage ?: defaultMessage(kind),
        source = source,
        code = statusCode.toLong(),
        httpStatus = statusCode,
        original = this
    )
}

private fun classifyHttpStatus(statusCode: Int, reason: String?): GoogleDriveError.Kind = when {
    statusCode == 401 -> GoogleDriveError.Kind.AUTH_REQUIRED
    statusCode == 403 && reason != null && reason in RATE_LIMIT_REASONS -> GoogleDriveError.Kind.TRANSIENT
    statusCode == 403 && reason == "insufficientFilePermissions" -> GoogleDriveError.Kind.AUTH_REQUIRED
    statusCode == 408 || statusCode == 429 -> GoogleDriveError.Kind.TRANSIENT
    statusCode in 500..599 -> GoogleDriveError.Kind.TRANSIENT
    statusCode == 400 -> GoogleDriveError.Kind.DEVELOPER
    statusCode in 400..499 -> GoogleDriveError.Kind.UNKNOWN
    else -> GoogleDriveError.Kind.UNKNOWN
}

private fun defaultMessage(kind: GoogleDriveError.Kind): String = when (kind) {
    GoogleDriveError.Kind.AUTH_REQUIRED ->
        "Google authorization is required. Please sign in again."
    GoogleDriveError.Kind.TRANSIENT ->
        "Google Drive is temporarily unavailable. Please try again."
    GoogleDriveError.Kind.UNAVAILABLE ->
        "Google Play services are not available on this device."
    GoogleDriveError.Kind.DEVELOPER ->
        "Google Drive rejected the request due to an application configuration error."
    GoogleDriveError.Kind.UNKNOWN ->
        "Google Drive returned an unexpected error."
}

private val RATE_LIMIT_REASONS = setOf(
    "rateLimitExceeded",
    "userRateLimitExceeded",
    "quotaExceeded",
    "dailyLimitExceeded"
)

// GoogleSignInStatusCodes (kept as literals because the class was removed in
// newer play-services-auth versions):
//   SIGN_IN_FAILED = 12500
//   SIGN_IN_CANCELLED = 12501
//   SIGN_IN_CURRENTLY_IN_PROGRESS = 12502
private const val SIGN_IN_FAILED = 12500
private const val SIGN_IN_CANCELLED = 12501
private const val SIGN_IN_CURRENTLY_IN_PROGRESS = 12502
