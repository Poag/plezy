package com.edde746.plezy.cloudbackup

import com.edde746.plezy.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/** What the cloud backup row shows. No content: enums, a time, and a copy's own metadata. */
data class CloudBackupStatus(
    val enabled: Boolean = false,
    val availability: CloudAvailability = CloudAvailability.AVAILABLE,
    val lastBackupAt: Instant? = null,
    /** What the cloud holds as far as this device's key can tell; null before the first [CloudBackupController.refresh]. */
    val remote: RemoteState? = null,
    /** The last backup attempt's outcome since the app started; null before one. */
    val lastOutcome: BackupOutcome? = null,
    val working: Boolean = false,
)

/**
 * Runs [service] for the app: a backup half a minute after the exported settings stop changing, and one as the app
 * goes to the background (both only while the user has turned the backup on, which [CloudBackupService.backupNow]
 * checks), and the actions the Backup rows call. Backups are one at a time. A background backup never overwrites a
 * newer copy from another device ([BackupOutcome.Conflict]): the row says so and the user decides.
 *
 * Nothing here logs or keeps a PIN, a key or a copy's content.
 */
class CloudBackupController internal constructor(
    val service: CloudBackupService,
    private val scope: CoroutineScope,
    private val activeScope: () -> String?,
    /** Emits when something a backup carries may have changed; its values are ignored. */
    private val changes: Flow<Any?>,
    private val foreground: Flow<Boolean>,
    private val debounceMillis: Long = DEBOUNCE_MILLIS,
) {
    private val mutableStatus = MutableStateFlow(CloudBackupStatus())
    val status: StateFlow<CloudBackupStatus> = mutableStatus.asStateFlow()
    private val mutableOffer = MutableStateFlow<String?>(null)

    /**
     * The id of a cloud copy to offer restoring now ([CloudBackupService.pendingOffer]); null for none. Read at the
     * start and as the app comes to the foreground. The UI asks when a profile is active, never before.
     */
    val offer: StateFlow<String?> = mutableOffer.asStateFlow()
    private val lock = Mutex()
    private var started = false

    @OptIn(FlowPreview::class)
    fun start() {
        if (started) return
        started = true
        scope.launch { refresh() }
        scope.launch { changes.drop(1).debounce(debounceMillis).collect { backup() } }
        scope.launch { foreground.drop(1).filter { !it }.collect { backup() } }
        // Another device may have written while the app was away: read what the cloud holds again.
        scope.launch { foreground.drop(1).filter { it }.collect { refresh() } }
    }

    /** Reads the state again: switch, time, availability and what the cloud holds. */
    suspend fun refresh() {
        lock.withLock { readState() }
    }

    /** The user said no (or yes, and went to Settings): this copy isn't offered again. */
    fun dismissOffer() {
        val id = mutableOffer.value ?: return
        mutableOffer.value = null
        scope.launch { service.dismissOffer(id) }
    }

    private suspend fun readState(working: Boolean = false) {
        mutableOffer.value = try {
            service.pendingOffer()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val remote = try {
            service.peek(null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG) { "reading the cloud backup failed" }
            RemoteState.Unreadable
        }
        mutableStatus.value = mutableStatus.value.copy(
            enabled = service.isEnabled(), availability = service.availability(), lastBackupAt = service.lastBackupAt(),
            remote = remote, working = working,
        )
    }

    /** A backup now, if it is on. [overwrite] is the user's yes to replacing a newer copy from another device. */
    suspend fun backup(overwrite: Boolean = false): BackupOutcome = lock.withLock {
        mutableStatus.value = mutableStatus.value.copy(working = true)
        val outcome = try {
            service.backupNow(activeScope(), overwrite)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG) { "the cloud backup failed" }
            BackupOutcome.Failed(CloudBackupStoreException.Kind.FAILED)
        }
        readState()
        mutableStatus.value = mutableStatus.value.copy(lastOutcome = outcome)
        outcome
    }

    /** Turns it on under [pin] and backs up. False for an unacceptable PIN. */
    suspend fun enable(pin: String): Boolean {
        val accepted = lock.withLock { service.enable(pin).also { readState() } }
        if (accepted) backup()
        return accepted
    }

    suspend fun disable(deleteCloudCopy: Boolean): CloudBackupStoreException.Kind? = lock.withLock {
        service.disable(deleteCloudCopy).also {
            readState()
            mutableStatus.value = mutableStatus.value.copy(lastOutcome = null)
        }
    }

    /** What restoring would change; [pin] null uses this device's key. */
    suspend fun previewRestore(pin: String?): RestoreOutcomeOrPreview = lock.withLock { service.previewRestore(pin, activeScope()) }

    /** Applies the copy: only after the user saw [previewRestore] and said yes. */
    suspend fun restore(pin: String?): RestoreOutcome = lock.withLock { service.restore(pin, activeScope()).also { readState() } }

    companion object {
        const val DEBOUNCE_MILLIS = 30_000L
        private const val TAG = "cloudbackup"
    }
}

/** The startup offer's dialog ([com.edde746.plezy.app.AppSession.cloudRestoreOffer]): its words, for both UIs. */
data object CloudRestoreOffer {
    val title: String get() = com.edde746.plezy.strings.T.settings.cloudBackupOfferTitle
    val message: String get() = com.edde746.plezy.strings.T.settings.cloudBackupOfferMessage
    val review: String get() = com.edde746.plezy.strings.T.settings.cloudBackupOfferReview
    val later: String get() = com.edde746.plezy.strings.T.settings.cloudBackupOfferLater
}
