package fr.berliat.googledrivebackup

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.util.Log

import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.FragmentActivity

import java.lang.ref.WeakReference

import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope

import com.google.api.client.googleapis.media.MediaHttpDownloader
import com.google.api.client.googleapis.media.MediaHttpDownloaderProgressListener
import com.google.api.client.googleapis.media.MediaHttpUploader
import com.google.api.client.googleapis.media.MediaHttpUploaderProgressListener
import com.google.api.client.http.InputStreamContent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import com.google.api.services.drive.model.File
import com.google.auth.http.HttpCredentialsAdapter
import com.google.auth.oauth2.AccessToken

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import kotlinx.io.asInputStream
import kotlinx.io.asOutputStream

import java.util.Collections
import java.util.concurrent.CancellationException

// Construct cheaply anywhere (needs only appName); call attachActivity()
// from Activity.onCreate (before STARTED) before login()/logout().
actual class GoogleDriveBackup actual constructor(val appName: String) {
    private lateinit var appContext: Context
    private var activityRef: WeakReference<FragmentActivity>? = null
    private var accountPickerLauncher: ActivityResultLauncher<IntentSenderRequest>? = null

    /**
     * Binds the account-picker launcher. Must be called from Activity.onCreate
     * (before STARTED). Call again after activity recreation.
     */
    fun attachActivity(activity: FragmentActivity) {
        appContext = activity.applicationContext
        activityRef = WeakReference(activity)

        accountPickerLauncher = activity.registerForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            val loginSuccessCallback = loginSuccessCallbackQueue.removeFirstOrNull()
            val data = result.data
            val canceledActivityResult = result.resultCode == Activity.RESULT_CANCELED

            if (data == null) {
                // Nothing to parse. A cancelled result means the user backed out;
                // any other result with no data is a real API contract failure.
                if (canceledActivityResult) {
                    emitNoAccountSelected("no result intent")
                } else {
                    Log.e(TAG, "Authorization result missing although the result was not a cancellation")
                    emitError(
                        GoogleDriveError(
                            kind = GoogleDriveError.Kind.UNKNOWN,
                            message = "Google authorization returned no result.",
                            source = GoogleDriveError.Source.ANDROID_GMS
                        )
                    )
                }
                return@registerForActivityResult
            }

            // User cancellation arrives here as ApiException(CANCELED). Every
            // failure, including cancellation, is classified in one place:
            // handleAuthFailure -> GoogleDriveError mapper.
            val authorizationResult = try {
                Identity.getAuthorizationClient(requireAppContext())
                    .getAuthorizationResultFromIntent(data)
            } catch (e: Exception) {
                Log.d(TAG, "Authorization resolution failed: ${e.message}")
                handleAuthFailure(e, GoogleDriveError.Source.ANDROID_GMS)
                return@registerForActivityResult
            }

            when {
                authorizationResult.hasResolution() -> {
                    emitAuthRequired("Google authorization still requires user interaction.")
                    return@registerForActivityResult
                }

                authorizationResult.accessToken.isNullOrBlank() -> {
                    // A cancelled flow that produced no credentials is the user
                    // backing out, not an authorization failure.
                    if (canceledActivityResult) {
                        emitNoAccountSelected("no credentials in cancelled result")
                    } else {
                        emitAuthRequired("Google authorization returned an empty access token.")
                    }
                    return@registerForActivityResult
                }

                authorizationResult.grantedScopes.none { it == DriveScopes.DRIVE_APPDATA } -> {
                    emitScopeDenied(
                        GoogleDriveError(
                            kind = GoogleDriveError.Kind.AUTH_REQUIRED,
                            message = "The Google Drive app data scope was not granted.",
                            source = GoogleDriveError.Source.ANDROID_GMS
                        )
                    )
                    return@registerForActivityResult
                }
            }

            Log.d(TAG, "Authorization resolved")
            backupScope.launch(Dispatchers.IO) {
                try {
                    generateCredentialsOnLogin(authorizationResult)
                    _state.emit(GoogleDriveState.Ready)

                    withContext(Dispatchers.Main) {
                        loginSuccessCallback?.invoke()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to generate Google credentials", e)
                    emitError(e.toGoogleDriveErrorOrUnknown(GoogleDriveError.Source.ANDROID_GMS))
                }
            }
        }
    }

    // --- Single place for terminal auth states -------------------------------
    // Every path that ends a login attempt funnels through one of these, so
    // "no account selected" cannot be emitted differently in different branches.

    private fun emitNoAccountSelected(reason: String) {
        Log.d(TAG, "No Google account selected: $reason")
        backupScope.launch {
            _state.emit(GoogleDriveState.NoAccountSelected)
        }
    }

    private fun emitError(error: GoogleDriveError) {
        backupScope.launch {
            _state.emit(GoogleDriveState.Error(error))
        }
    }

    private fun emitAuthRequired(message: String) = emitError(
        GoogleDriveError(
            kind = GoogleDriveError.Kind.AUTH_REQUIRED,
            message = message,
            source = GoogleDriveError.Source.ANDROID_GMS
        )
    )

    private fun emitScopeDenied(error: GoogleDriveError) {
        backupScope.launch {
            _state.emit(GoogleDriveState.ScopeDenied(error))
        }
    }

    /**
     * Single classifier for all authorization failures, including cancellation.
     * The [GoogleDriveError] mapper owns the status-code knowledge (CANCELED,
     * SIGN_IN_CANCELLED, ...); a `null` result means cancellation and is routed
     * to [emitNoAccountSelected]. No caller duplicates that knowledge.
     */
    private fun handleAuthFailure(exception: Exception, source: GoogleDriveError.Source) {
        val error = exception.toGoogleDriveError(source)
        when {
            error == null -> emitNoAccountSelected("cancelled: ${exception.message}")
            error.kind == GoogleDriveError.Kind.UNAVAILABLE -> backupScope.launch {
                _state.emit(GoogleDriveState.NoGoogleAPI(error))
            }
            else -> emitError(error)
        }
    }

    private fun requireAppContext(): Context {
        check(::appContext.isInitialized) { "GoogleDriveBackup.attachActivity() must be called before any operation" }
        return appContext
    }

    private fun requireActivity(): FragmentActivity {
        return activityRef?.get()
            ?: error("GoogleDriveBackup.attachActivity() must be called from Activity.onCreate (re-attach after recreation)")
    }

    private fun requireAccountPicker(): ActivityResultLauncher<IntentSenderRequest> {
        return checkNotNull(accountPickerLauncher) {
            "GoogleDriveBackup.attachActivity() must be called from Activity.onCreate before login"
        }
    }

    private val _state = MutableStateFlow<GoogleDriveState>(GoogleDriveState.LoggedOut)
    actual val state: StateFlow<GoogleDriveState> = _state

    private val scopes = Collections.singletonList(Scope(DriveScopes.DRIVE_APPDATA))
    private val authorizationRequest = AuthorizationRequest
        .builder()
        .setRequestedScopes(scopes)
        .build()

    private var _credentials : GoogleCredentials? = null
    actual val credentials : GoogleCredentials?
        get() = _credentials
    private var driveService : Drive? = null

    actual var transferChunkSize = MediaHttpUploader.DEFAULT_CHUNK_SIZE
    actual var jobs : MutableList<Job> = java.util.concurrent.CopyOnWriteArrayList()
    private val backupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)

    // This would ideally be more robust. Here before launching the account picker activity, we
    // store the successfulCallback in a queue and deque on result and on error. With concurrency,
    // callbacks could still be executed in the wrong order, but at least should be all executed.
    private val loginSuccessCallbackQueue: ArrayDeque<(() -> Unit)?> = ArrayDeque()

    actual val deviceAccounts: Array<Account>
        get() = AccountManager.get(requireAppContext()).accounts

    actual fun logout(account: Account, successCallback: (() -> Unit)?) {
        val revReq = RevokeAccessRequest.builder()
            .setAccount(account)
            .setScopes(scopes)
            .build()

        Identity.getAuthorizationClient(requireAppContext())
            .revokeAccess(revReq)
            .addOnSuccessListener {
                Log.d(TAG, "Signed out: cached $account with Scopes $scopes cleared")
                _credentials = null
                driveService = null

                backupScope.launch {
                    _state.emit(GoogleDriveState.LoggedOut)
                }

                successCallback?.invoke()
            }
            .addOnFailureListener { e ->
                Log.e(TAG, "Sign out failed for account $account", e)
                handleAuthFailure(e, GoogleDriveError.Source.ANDROID_GMS)
            }
    }

    actual fun login(onlyFromCache: Boolean, successCallback: (() -> Unit)?) {
        ensureGoogleApiAvailability{
            Identity.getAuthorizationClient(requireAppContext())
                .authorize(authorizationRequest)
                .addOnSuccessListener { authorizationResult ->
                    if (authorizationResult.hasResolution()) {
                        // Need to select which account
                        if (!onlyFromCache) {
                            val pendingIntent = authorizationResult.pendingIntent
                            loginSuccessCallbackQueue.add(successCallback)
                            requireAccountPicker().launch(
                                IntentSenderRequest.Builder(pendingIntent!!.intentSender).build()
                            )
                        } else {
                            emitNoAccountSelected("no cached account")
                        }
                    } else {
                        backupScope.launch(Dispatchers.IO) {
                            // Account was already selected, let's proceed
                            generateCredentialsOnLogin(authorizationResult)

                            _state.emit(GoogleDriveState.Ready)

                            withContext(Dispatchers.Main) {
                                successCallback?.invoke()
                            }
                        }
                    }
                }
                .addOnFailureListener { e ->
                    Log.e(TAG, "Google authorization failed", e)
                    handleAuthFailure(e, GoogleDriveError.Source.ANDROID_GMS)
                }
        }
    }

    private fun ensureGoogleApiAvailability(successCallback: (() -> Unit)) {
        GoogleApiAvailability.getInstance()
            .makeGooglePlayServicesAvailable(requireActivity())
            .addOnSuccessListener {
                successCallback.invoke()
            } // Play services ready
            .addOnFailureListener { e ->
                Log.e(TAG, "Google Play services are not available", e)
                backupScope.launch {
                    _state.emit(
                        GoogleDriveState.NoGoogleAPI(
                            e.toGoogleDriveErrorOrUnknown(GoogleDriveError.Source.ANDROID_GMS)
                        )
                    )
                }
            }
    }

    private fun generateCredentialsOnLogin(auth: AuthorizationResult) {
        _credentials = GoogleCredentials.create(
            AccessToken(
                auth.accessToken,
                null
            )
        )

        Log.i(TAG, "Authorization granted with scopes ${auth.grantedScopes}")

        driveService = Drive.Builder(
            NetHttpTransport(),
            GsonFactory(),
            HttpCredentialsAdapter(_credentials)
        )
            .setApplicationName(appName)
            .build()
    }

    actual fun backup(
        onlyKeepMostRecent: Boolean,
        prepareFiles: (suspend () -> List<GoogleDriveBackupFile.UploadFile>?)?
    ): SharedFlow<BackupEvent> {
        val _events = MutableSharedFlow<BackupEvent>(replay = 1, extraBufferCapacity = 10)
        val events: SharedFlow<BackupEvent> = _events

        if (state.value != GoogleDriveState.Ready) {
            backupScope.launch {
                _events.emit(BackupEvent.Failed(Exception("Not Ready for Backup")))
            }
            return events
        }
        _state.value = GoogleDriveState.Busy

        backupScope.launch(Dispatchers.IO) {
            try {
                val job = coroutineContext[Job]
                if (job == null)
                    throw IllegalStateException("Coroutine Job expected")
                jobs.add(job)
                Log.d(TAG, "Backup started")
                _events.emit(BackupEvent.Started)

                val filesToUpload = try {
                    prepareFiles?.invoke() ?: emptyList()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Preparing backup files failed", e)
                    // Caller-provided preparation failures are app errors, not Google API errors.
                    _events.emit(BackupEvent.Failed(e))
                    return@launch
                }

                if (filesToUpload.isEmpty()) {
                    // Not an API/transport failure: nothing to report as a Google Drive bug.
                    _events.emit(BackupEvent.Failed(Exception("No files to upload")))
                    return@launch
                }

                var bytesTotal = 0L
                filesToUpload.forEach {
                    bytesTotal += it.size ?: 0
                }
                var bytesSent = 0L
                var fileSent = 0

                filesToUpload.forEach { f ->
                    if (!job.isActive) throw CancellationException()
                    val metadata = File().apply {
                        name = f.name
                        parents = listOf("appDataFolder") // Optional, hidden folder
                    }

                    val mediaContent = InputStreamContent(
                        f.mimeType,
                        f.inputSource.asInputStream()
                    )

                    val file = driveService!!.files().create(metadata, mediaContent)
                        .setFields("id, name, parents")

                    // Enable resumable upload
                    val uploader: MediaHttpUploader = file.mediaHttpUploader
                    uploader.setChunkSize(transferChunkSize)
                    uploader.isDirectUploadEnabled = false

                    // Add progress listener
                    uploader.progressListener = MediaHttpUploaderProgressListener { uploader ->
                        if (!job.isActive) throw CancellationException()
                        when (uploader.uploadState) {
                            MediaHttpUploader.UploadState.MEDIA_IN_PROGRESS -> {
                                backupScope.launch {
                                    _events.emit(BackupEvent.Progress(
                                        f.name,
                                        fileSent + 1,
                                        filesToUpload.size,
                                        bytesSent + uploader.numBytesUploaded,
                                        bytesTotal
                                    ))
                                }
                                Log.d(TAG, "Uploaded ${uploader.numBytesUploaded} bytes of ${f.name}")
                            }

                            MediaHttpUploader.UploadState.MEDIA_COMPLETE -> {
                                bytesSent += f.size ?: 0
                                fileSent += 1

                                backupScope.launch {
                                    _events.emit(BackupEvent.Progress(
                                        f.name,
                                        fileSent,
                                        filesToUpload.size,
                                        bytesSent,
                                        bytesTotal
                                    ))
                                }

                                Log.d(TAG, "Upload complete for ${f.name}")
                            }

                            MediaHttpUploader.UploadState.NOT_STARTED ->
                                Log.d(TAG, "Upload not started for ${f.name}")

                            MediaHttpUploader.UploadState.INITIATION_STARTED ->
                                Log.d(TAG, "Upload started for ${f.name}")

                            MediaHttpUploader.UploadState.INITIATION_COMPLETE ->
                                Log.d(TAG, "Upload initiation complete for ${f.name}")
                        }
                    }

                    val uploadedFile = file.execute()
                    if (uploadedFile.id == null) {
                        throw Exception("File wasn't uploaded - ID missing")
                    }
                }

                // We succeeded, delete old ones if asked
                if (onlyKeepMostRecent)
                    deletePreviousBackups()

                _events.emit(BackupEvent.Success)
            } catch (_: CancellationException) {
                Log.d(TAG, "Backup cancelled")
                _events.emit(BackupEvent.Cancelled)
            } catch (e: Exception) {
                Log.d(TAG, "Backup failed ${e.message}")
                _events.emit(
                    BackupEvent.Failed(
                        e.toGoogleDriveError(GoogleDriveError.Source.ANDROID_DRIVE) ?: e
                    )
                )
            } finally {
                _state.emit(GoogleDriveState.Ready)
                jobs.remove(coroutineContext[Job])
            }
        }

        return events
    }

    fun listBackedUpFiles(): List<File> {
        if (driveService == null)
            throw GoogleDriveError(
                kind = GoogleDriveError.Kind.AUTH_REQUIRED,
                message = "No Google Drive credentials. Login first.",
                source = GoogleDriveError.Source.ANDROID_DRIVE
            )

        val serverFiles = driveService!!.files().list()
            .setSpaces("appDataFolder")
            .setFields("files(id, name, mimeType, parents, modifiedTime, size)")
            .execute()

        return serverFiles.files
    }

    actual suspend fun deletePreviousBackups(): Result<Unit>
            = withContext(Dispatchers.IO) {
        if (driveService == null)
            return@withContext Result.failure(
                GoogleDriveError(
                    kind = GoogleDriveError.Kind.AUTH_REQUIRED,
                    message = "No Google Drive credentials. Login first.",
                    source = GoogleDriveError.Source.ANDROID_DRIVE
                )
            )

        try {
            val files = listBackedUpFiles()

            val grouped = files.groupBy { it.name }
            val olderFiles = grouped.flatMap { (_, group) ->
                val maxTime =
                    group.maxOf { it.modifiedTime.value }     // find the most recent modifiedTime
                group.filter { it.modifiedTime.value < maxTime }       // keep only the older ones
            }

            olderFiles.forEach { f ->
                driveService!!.files().delete(f.id).execute()
            }

            Log.d(TAG, "Delete previous backup success")
            return@withContext Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Delete previous backup Failure")
            return@withContext Result.failure(
                e.toGoogleDriveError(GoogleDriveError.Source.ANDROID_DRIVE) ?: e
            )
        }
    }
    
    actual fun cancel() {
        jobs.forEach {
            it.cancel()
        }
        // No clear, the job should do it itself at the end
    }

    actual fun restore(fileWanted: List<GoogleDriveBackupFile.DownloadFile>, onlyMostRecent: Boolean) : SharedFlow<RestoreEvent> {
        val _events = MutableSharedFlow<RestoreEvent>(replay = 1, extraBufferCapacity = 10)
        val events: SharedFlow<RestoreEvent> = _events

        if (state.value != GoogleDriveState.Ready) {
            backupScope.launch {
                _events.emit(RestoreEvent.Failed(Exception("Not Ready for Restore")))
            }
            return events
        }
        _state.value = GoogleDriveState.Busy

        backupScope.launch(Dispatchers.IO) {
            try {
                val job = coroutineContext[Job] ?: throw IllegalStateException("Coroutine Job expected")
                jobs.add(job)
                Log.d(TAG, "Restore started")
                _events.emit(RestoreEvent.Started)

                val filesAvailable = listBackedUpFiles()
                if (filesAvailable.isEmpty()) {
                    _events.emit(RestoreEvent.Empty)
                    return@launch
                }

                // Get the intersection of files wanted and existing files, add metadata
                var files = filesAvailable
                    .filter { f -> ! fileWanted.none { fw -> fw.name == f.name } }
                    .map { f -> GoogleDriveBackupFile.DownloadFile(
                        f.name,
                        fileWanted.find { fw -> f.name == fw.name }!!.outputSink,
                        f.mimeType,
                        (f.get("size") as Long), // f.size returns the array size of 6 elements
                        f.id,
                        Instant.fromEpochMilliseconds(f.modifiedTime.value))
                    }

                if (onlyMostRecent) {
                    files = files
                        .sortedBy { it.modifiedTime }         // oldest → newest
                        .associateBy { it.name }              // only keeps the last (newest) per name
                        .values.toList()
                }

                var bytesTotal = 0L
                files.forEach {
                    bytesTotal += it.size ?: 0
                }
                var bytesReceived = 0L
                var fileReceived = 0

                files.forEach { f ->
                    if (!isActive) throw CancellationException()
                    val file = driveService!!.files().get(f.id)

                    // Enable resumable upload
                    val downloader: MediaHttpDownloader = file.mediaHttpDownloader
                    downloader.isDirectDownloadEnabled = false  // resumable & progress tracking
                    downloader.setChunkSize(transferChunkSize)

                    // Add progress listener
                    downloader.progressListener = MediaHttpDownloaderProgressListener { downloader ->
                        if (!job.isActive) throw CancellationException()
                        when (downloader.downloadState) {
                            MediaHttpDownloader.DownloadState.MEDIA_IN_PROGRESS -> {
                                backupScope.launch {
                                    _events.emit(
                                        RestoreEvent.Progress(
                                            f.name,
                                            fileReceived + 1,
                                            files.size,
                                            bytesReceived + downloader.numBytesDownloaded,
                                            bytesTotal
                                        )
                                    )
                                }
                                Log.d(
                                    TAG,
                                    "Download ${downloader.numBytesDownloaded} bytes of ${f.name}"
                                )
                            }

                            MediaHttpDownloader.DownloadState.MEDIA_COMPLETE -> {
                                bytesReceived += f.size ?: 0
                                fileReceived += 1

                                backupScope.launch {
                                    _events.emit(
                                        RestoreEvent.Progress(
                                            f.name,
                                            fileReceived,
                                            files.size,
                                            bytesReceived,
                                            bytesTotal
                                        )
                                    )
                                }

                                Log.d(TAG, "Download complete for ${f.name}")
                            }

                            MediaHttpDownloader.DownloadState.NOT_STARTED ->
                                Log.d(TAG, "Download not started for ${f.name}")
                        }
                    }

                    f.outputSink.asOutputStream().use { outputStream ->
                        file.executeMediaAndDownloadTo(outputStream)
                    }
                }

                _events.emit(RestoreEvent.Success(files))
            } catch (_: CancellationException) {
                Log.d(TAG, "Restoration cancelled")
                _events.emit(RestoreEvent.Cancelled)
            } catch (e: Exception) {
                Log.d(TAG, "Restore failed ${e.message}")
                _events.emit(
                    RestoreEvent.Failed(
                        e.toGoogleDriveError(GoogleDriveError.Source.ANDROID_DRIVE) ?: e
                    )
                )
            } finally {
                _state.emit(GoogleDriveState.Ready)
                jobs.remove(coroutineContext[Job])
            }
        }

        return events
    }

    companion object {
        private const val TAG = "GoogleDriveBackUp"
    }
}
