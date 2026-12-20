@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package fr.berliat.googledrivebackup

import kotlinx.coroutines.CancellationException

import platform.Foundation.NSError
import platform.Foundation.NSURLErrorCancelled
import platform.Foundation.NSURLErrorCannotConnectToHost
import platform.Foundation.NSURLErrorDNSLookupFailed
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorNetworkConnectionLost
import platform.Foundation.NSURLErrorNotConnectedToInternet
import platform.Foundation.NSURLErrorSecureConnectionFailed
import platform.Foundation.NSURLErrorTimedOut
import platform.Foundation.NSURLErrorUserCancelledAuthentication

import swiftPMImport.fr.berliat.googledrivebackup.googledrivebackup.GTLRErrorObject
import swiftPMImport.fr.berliat.googledrivebackup.googledrivebackup.GTLRErrorObjectErrorItem

/**
 * Maps a GoogleSignIn `NSError` to [GoogleDriveError].
 *
 * Returns `null` for cancellation / "no cached account", which callers translate
 * into [GoogleDriveState.NoAccountSelected]. These are control signals, not errors.
 */
internal fun NSError.toSignInDriveError(): GoogleDriveError? {
    // Values from GIDSignIn.h (NS_ERROR_ENUM(kGIDSignInErrorDomain, GIDSignInErrorCode)).
    val kind = when (code) {
        -5L, // kGIDSignInErrorCodeCanceled
        -4L -> return null // kGIDSignInErrorCodeHasNoAuthInKeychain

        -11L, // kGIDSignInErrorCodeRefreshTokenExpired
        -9L -> GoogleDriveError.Kind.AUTH_REQUIRED // kGIDSignInErrorCodeMismatchWithCurrentUser

        -1L, // kGIDSignInErrorCodeUnknown
        -2L, // kGIDSignInErrorCodeKeychain
        -6L, // kGIDSignInErrorCodeEMM
        -7L, // kGIDSignInErrorCodeAmbiguousClaims
        -8L, // kGIDSignInErrorCodeScopesAlreadyGranted
        -10L -> GoogleDriveError.Kind.DEVELOPER // kGIDSignInErrorCodeJSONSerializationFailure

        else -> GoogleDriveError.Kind.UNKNOWN
    }

    return GoogleDriveError(
        kind = kind,
        message = localizedDescription,
        source = GoogleDriveError.Source.IOS_SIGN_IN,
        code = code,
        domain = domain
    )
}

/**
 * Maps a Drive REST (`GTLR`) / URL loading `NSError` to [GoogleDriveError].
 *
 * Returns `null` only for cancellation.
 */
internal fun NSError.toDriveError(): GoogleDriveError? {
    if (domain == NSURLErrorDomain) {
        return when (code) {
            NSURLErrorCancelled.toLong(),
            NSURLErrorUserCancelledAuthentication.toLong() -> null

            NSURLErrorNotConnectedToInternet.toLong(),
            NSURLErrorNetworkConnectionLost.toLong(),
            NSURLErrorTimedOut.toLong(),
            NSURLErrorCannotConnectToHost.toLong(),
            NSURLErrorDNSLookupFailed.toLong(),
            NSURLErrorSecureConnectionFailed.toLong() -> GoogleDriveError(
                kind = GoogleDriveError.Kind.TRANSIENT,
                message = localizedDescription,
                source = GoogleDriveError.Source.IOS_DRIVE,
                code = code,
                domain = domain
            )

            else -> GoogleDriveError(
                kind = GoogleDriveError.Kind.UNKNOWN,
                message = localizedDescription,
                source = GoogleDriveError.Source.IOS_DRIVE,
                code = code,
                domain = domain
            )
        }
    }

    val structured = GTLRErrorObject.underlyingObjectForError(this)
    val apiError = structured?.errors?.firstOrNull() as? GTLRErrorObjectErrorItem
    val httpStatus = when {
        domain == HTTP_STATUS_DOMAIN -> code.toInt()
        structured != null && domain == GTLR_ERROR_OBJECT_DOMAIN -> structured.code?.intValue
        else -> null
    }
    val kind = classifyHttpStatus(httpStatus, apiError?.reason)

    return GoogleDriveError(
        kind = kind,
        message = apiError?.message
            ?: structured?.message
            ?: localizedDescription,
        source = GoogleDriveError.Source.IOS_DRIVE,
        code = structured?.code?.longValue ?: code,
        domain = apiError?.domain ?: domain,
        httpStatus = httpStatus,
        reason = apiError?.reason
    )
}

/** Same as [toDriveError] but always returns a typed error. */
internal fun Throwable.toDriveErrorOrUnknown(): GoogleDriveError =
    (this as? GoogleDriveError) ?: GoogleDriveError(
        kind = GoogleDriveError.Kind.UNKNOWN,
        message = message ?: "Google Drive returned an unexpected error.",
        source = GoogleDriveError.Source.IOS_DRIVE,
        original = this
    )

/** Cancellation is never an error. */
internal fun Throwable.isDriveCancellation(): Boolean = this is CancellationException

private fun classifyHttpStatus(statusCode: Int?, reason: String?): GoogleDriveError.Kind = when {
    statusCode == null -> GoogleDriveError.Kind.UNKNOWN
    statusCode == 401 -> GoogleDriveError.Kind.AUTH_REQUIRED
    statusCode == 403 && reason != null && reason in RATE_LIMIT_REASONS ->
        GoogleDriveError.Kind.TRANSIENT
    statusCode == 403 && reason == "insufficientFilePermissions" ->
        GoogleDriveError.Kind.AUTH_REQUIRED
    statusCode == 408 || statusCode == 429 -> GoogleDriveError.Kind.TRANSIENT
    statusCode in 500..599 -> GoogleDriveError.Kind.TRANSIENT
    statusCode == 400 -> GoogleDriveError.Kind.DEVELOPER
    statusCode in 400..499 -> GoogleDriveError.Kind.UNKNOWN
    else -> GoogleDriveError.Kind.UNKNOWN
}

private const val HTTP_STATUS_DOMAIN = "com.google.HTTPStatus"
private const val GTLR_ERROR_OBJECT_DOMAIN = "com.google.GTLRErrorObjectDomain"

private val RATE_LIMIT_REASONS = setOf(
    "rateLimitExceeded",
    "userRateLimitExceeded",
    "quotaExceeded",
    "dailyLimitExceeded"
)
