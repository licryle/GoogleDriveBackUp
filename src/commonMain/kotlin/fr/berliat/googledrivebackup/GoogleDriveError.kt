package fr.berliat.googledrivebackup

/**
 * Typed error surfaced by [GoogleDriveBackup].
 *
 * The library maps platform-specific failures (Google Play services, Drive REST,
 * GoogleSignIn, NSURLError, ...) into this single type so callers do not need
 * to know which platform produced the failure. Cancellation is *not* represented
 * here: platform mappers return `null` for user cancellation and the caller
 * emits [GoogleDriveState.NoAccountSelected] instead.
 *
 * Deliberately not a `data class`: [state] is a `StateFlow`, which conflates
 * equal values. Two identical failures must still be emitted as two events.
 */
class GoogleDriveError(
    val kind: Kind,
    message: String,
    val source: Source,
    val code: Long? = null,
    val domain: String? = null,
    val httpStatus: Int? = null,
    val reason: String? = null,
    /** Original platform throwable, when one exists (Android). */
    val original: Throwable? = null
) : Exception(message) {

    enum class Kind {
        /** The user needs to sign in / grant the scope again. */
        AUTH_REQUIRED,

        /** Network, rate limit, quota or server-side transient failure. Retry later. */
        TRANSIENT,

        /** Missing / invalid Play services or app configuration. */
        UNAVAILABLE,

        /** An application-side or API contract problem that should alert the developer. */
        DEVELOPER,

        /** Unexpected failure that should alert the developer. */
        UNKNOWN
    }

    enum class Source {
        ANDROID_GMS,
        ANDROID_DRIVE,
        IOS_SIGN_IN,
        IOS_DRIVE
    }

    /** Whether this failure should be reported to the developer's crash reporting. */
    val isReportable: Boolean
        get() = kind == Kind.DEVELOPER || kind == Kind.UNKNOWN

    /**
     * Compact, log-safe description of the platform details. Contains no access
     * tokens or account identifiers.
     */
    fun detailsString(): String = buildString {
        append("kind=").append(kind.name)
        append("; source=").append(source.name)
        code?.let { append("; code=").append(it) }
        domain?.let { append("; domain=").append(it) }
        httpStatus?.let { append("; http=").append(it) }
        reason?.let { append("; reason=").append(it) }
    }

    override fun toString(): String = "GoogleDriveError(${detailsString()}): $message"
}
