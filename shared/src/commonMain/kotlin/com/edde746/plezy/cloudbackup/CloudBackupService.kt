package com.edde746.plezy.cloudbackup

import com.edde746.plezy.data.settings.DeviceSettingsRepository
import com.edde746.plezy.model.FormFactor
import com.edde746.plezy.secrets.SecretStore
import com.edde746.plezy.settings.AppSettings
import com.edde746.plezy.settings.export.ImportPreview
import com.edde746.plezy.settings.export.ImportResult
import com.edde746.plezy.settings.export.InvalidExportFileException
import com.edde746.plezy.settings.export.SettingsBackup
import kotlinx.coroutines.CancellationException
import kotlin.time.Instant

/** What the cloud holds, as far as this device can tell. */
sealed interface RemoteState {
    data object None : RemoteState

    /** A copy is there, sealed under a PIN this device doesn't have yet. */
    data object NeedsPin : RemoteState

    data object WrongPin : RemoteState

    /** A copy that isn't one this build can read at all (damaged, or sealed by a newer scheme). */
    data object Unreadable : RemoteState

    data class Readable(val info: RemoteInfo) : RemoteState
}

class RemoteInfo(
    val writtenAt: Instant,
    val formFactor: String,
    val appVersion: String,
    /** Written by this install. */
    val fromThisDevice: Boolean,
    /** Newer than the newest copy this device wrote or restored: someone else wrote it since. */
    val unseen: Boolean,
    val layout: CloudLayout,
)

sealed interface BackupOutcome {
    data class Saved(val at: Instant) : BackupOutcome
    data object NotEnabled : BackupOutcome

    /** A newer copy from another device sits in the cloud; nothing was written. The user decides ([CloudBackupService.backupNow] `overwrite`). */
    data class Conflict(val remote: RemoteInfo) : BackupOutcome
    data class Unavailable(val availability: CloudAvailability) : BackupOutcome

    /** A copy is in the cloud that this device's key can't read (another PIN, or damaged); nothing was written. */
    data object RemoteLocked : BackupOutcome
    data class Failed(val kind: CloudBackupStoreException.Kind) : BackupOutcome
}

/** What restoring would do, from [CloudBackupService.previewRestore]. */
class RestorePreview(val remote: RemoteInfo, val settings: ImportPreview, val keepsDeviceSettings: Boolean)

sealed interface RestoreOutcome {
    data class Restored(val result: ImportResult, val layout: CloudLayout) : RestoreOutcome
    data object NothingToRestore : RestoreOutcome
    data object NeedsPin : RestoreOutcome
    data object WrongPin : RestoreOutcome
    data object Unreadable : RestoreOutcome

    /** The copy is of a newer settings format than this app reads; nothing was applied. */
    data object NewerFormat : RestoreOutcome
    data object NoActiveProfile : RestoreOutcome
    data class Unavailable(val availability: CloudAvailability) : RestoreOutcome
    data class Failed(val kind: CloudBackupStoreException.Kind) : RestoreOutcome
}

/**
 * The cloud backup: seals [SettingsBackup]'s settings file and the sign-in layout into the one blob of [store], and
 * restores it on request. Never writes without the user having turned it on, never restores without a call that says
 * so (the UI asks first and shows [previewRestore]), and never puts content in a log or an error: outcomes are enums.
 *
 * The PIN's key is kept in the [secrets] store of this device only, so a backup needs no PIN prompt; a new device asks
 * for it once, when it restores.
 */
class CloudBackupService internal constructor(
    private val store: CloudBackupStore,
    private val backup: SettingsBackup,
    private val layout: suspend () -> CloudLayout,
    private val settings: DeviceSettingsRepository,
    private val secrets: SecretStore,
    private val appVersion: String,
    private val platform: String,
    private val formFactor: FormFactor,
    private val now: () -> Instant,
    private val newId: () -> String,
    private val iterations: Int = BackupSeal.ITERATIONS,
) {
    suspend fun isEnabled(): Boolean = settings.value(AppSettings.cloudBackupEnabled)

    suspend fun lastBackupAt(): Instant? = settings.value(AppSettings.cloudBackupLastBackupAt)?.let(::parseInstant)

    suspend fun availability(): CloudAvailability = store.availability()

    /**
     * Turns it on: the next backup is sealed under [pin]. A cloud copy that [pin] opens is joined (its key is kept, so
     * every device of the account reads every copy); otherwise the key is new, and writing over a copy that can't be
     * read is the user's call ([backupNow]'s `overwrite`). Doesn't write; call [backupNow].
     * @return false for an unacceptable PIN.
     */
    suspend fun enable(pin: String): Boolean {
        if (!BackupSeal.isAcceptablePin(pin)) return false
        val header = try {
            store.read()?.let(BackupSeal::header)
        } catch (e: CloudBackupStoreException) {
            null
        }
        val joined = header?.let { h -> BackupSeal.deriveKey(pin, h.salt, h.iterations).takeIf { k -> openWith(k) } }
        val key = joined ?: BackupSeal.deriveKey(pin, BackupSeal.newSalt(), iterations)
        secrets.put(KEY_SECRET, key.salt + key.bytes)
        if (settings.value(AppSettings.cloudBackupDeviceId) == null) settings.set(AppSettings.cloudBackupDeviceId, newId())
        settings.set(AppSettings.cloudBackupEnabled, true)
        return true
    }

    /**
     * The id of a cloud copy worth offering to restore at startup: one is there (sealed under any key), the backup is
     * off on this device, the account has the storage, and the user hasn't declined this copy's lineage or turned the
     * backup off while it was the one in the cloud. Null otherwise. The id is the copy's salt, so a newer copy of the
     * same lineage isn't offered again after a "not now"; a copy under a new PIN is.
     */
    suspend fun pendingOffer(): String? {
        if (isEnabled() || store.availability() != CloudAvailability.AVAILABLE) return null
        val id = currentCopyId() ?: return null
        return id.takeIf { it != settings.value(AppSettings.cloudBackupOfferDismissed) }
    }

    /** The user declined the offer of [id]: it isn't made again. */
    suspend fun dismissOffer(id: String) = settings.set(AppSettings.cloudBackupOfferDismissed, id)

    private suspend fun currentCopyId(): String? = try {
        store.read()?.let(BackupSeal::header)?.takeIf { it.version == 1 }?.salt?.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudBackupStoreException) {
        null
    }

    /** Turns it off, and removes the cloud copy when [deleteCloudCopy]. The local key goes either way. */
    suspend fun disable(deleteCloudCopy: Boolean): CloudBackupStoreException.Kind? {
        // A copy this device just stopped backing up to is not news to it: no offer to restore it.
        currentCopyId()?.let { settings.set(AppSettings.cloudBackupOfferDismissed, it) }
        settings.set(AppSettings.cloudBackupEnabled, false)
        secrets.delete(KEY_SECRET)
        settings.set(AppSettings.cloudBackupLastSeenAt, null)
        settings.set(AppSettings.cloudBackupLastBackupAt, null)
        if (!deleteCloudCopy) return null
        return try {
            store.delete()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudBackupStoreException) {
            e.kind
        }
    }

    /**
     * Writes the backup. A copy newer than the last this device saw or wrote, from another device, is a
     * [BackupOutcome.Conflict] unless [overwrite]: whole-backup last writer wins, but only when the user says so.
     */
    suspend fun backupNow(profileScope: String?, overwrite: Boolean = false): BackupOutcome {
        if (!isEnabled()) return BackupOutcome.NotEnabled
        val availability = store.availability()
        if (availability != CloudAvailability.AVAILABLE) return BackupOutcome.Unavailable(availability)
        val key = cachedKey() ?: return BackupOutcome.NotEnabled
        val deviceId = settings.value(AppSettings.cloudBackupDeviceId) ?: return BackupOutcome.NotEnabled
        try {
            if (!overwrite) {
                when (val state = open(null).first) {
                    is RemoteState.Readable ->
                        if (!state.info.fromThisDevice && state.info.unseen) return BackupOutcome.Conflict(state.info)
                    RemoteState.None -> Unit
                    else -> return BackupOutcome.RemoteLocked
                }
            }
            val at = now()
            val file = backup.export(profileScope, appVersion, platform, at)
            val doc = CloudDocument(CloudDocument.CURRENT_SCHEMA, deviceId, formFactor.name, at, appVersion, layout(), file)
            store.write(BackupSeal.seal(doc.encode(), key))
            settings.set(AppSettings.cloudBackupLastBackupAt, at.toString())
            settings.set(AppSettings.cloudBackupLastSeenAt, at.toString())
            return BackupOutcome.Saved(at)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudBackupStoreException) {
            return BackupOutcome.Failed(e.kind)
        }
    }

    private suspend fun openWith(key: BackupSeal.Key): Boolean = try {
        store.read()?.let { BackupSeal.open(it, key) } != null
    } catch (e: CloudBackupStoreException) {
        false
    }

    /** What the cloud holds. With no [pin] the key this device keeps is tried. */
    suspend fun peek(pin: String?): RemoteState = try {
        open(pin).first
    } catch (e: CloudBackupStoreException) {
        RemoteState.Unreadable
    }

    /** What restoring the copy would change, without writing. Null when [peek] isn't [RemoteState.Readable] or the format is newer. */
    suspend fun previewRestore(pin: String?, profileScope: String?): RestoreOutcomeOrPreview {
        val (state, doc) = try {
            open(pin)
        } catch (e: CloudBackupStoreException) {
            return RestoreOutcomeOrPreview.Not(RestoreOutcome.Failed(e.kind))
        }
        if (state !is RemoteState.Readable || doc == null) return RestoreOutcomeOrPreview.Not(state.asOutcome())
        val keep = doc.formFactor != formFactor.name
        return try {
            RestoreOutcomeOrPreview.Ready(RestorePreview(state.info, backup.preview(doc.settings, profileScope, keep), keep))
        } catch (_: InvalidExportFileException) {
            RestoreOutcomeOrPreview.Not(RestoreOutcome.NewerFormat)
        }
    }

    /**
     * Applies the cloud copy, leaving the device settings of another form factor alone. Call only after the user has
     * seen [previewRestore] and agreed; it is never called by itself.
     */
    suspend fun restore(pin: String?, profileScope: String?): RestoreOutcome {
        if (profileScope.isNullOrEmpty()) return RestoreOutcome.NoActiveProfile
        val availability = store.availability()
        if (availability == CloudAvailability.UNSUPPORTED) return RestoreOutcome.Unavailable(availability)
        val (state, doc) = try {
            open(pin)
        } catch (e: CloudBackupStoreException) {
            return RestoreOutcome.Failed(e.kind)
        }
        if (state !is RemoteState.Readable || doc == null) return state.asOutcome()
        val result = try {
            backup.import(doc.settings, profileScope, keepOtherFormFactor = doc.formFactor != formFactor.name)
        } catch (_: InvalidExportFileException) {
            return RestoreOutcome.NewerFormat
        }
        // This device now shares the PIN's key, and has seen this copy.
        pin?.let { adoptKey(it) }
        settings.set(AppSettings.cloudBackupLastSeenAt, doc.writtenAt.toString())
        return RestoreOutcome.Restored(result, doc.layout)
    }

    private suspend fun open(pin: String?): Pair<RemoteState, CloudDocument?> {
        val blob = store.read() ?: return RemoteState.None to null
        val header = BackupSeal.header(blob) ?: return RemoteState.Unreadable to null
        if (header.version != 1) return RemoteState.Unreadable to null
        val cached = cachedKey()
        val key = when {
            pin != null -> BackupSeal.deriveKey(pin, header.salt, header.iterations)
            cached != null && cached.salt.contentEquals(header.salt) -> cached
            else -> return RemoteState.NeedsPin to null
        }
        val plain = BackupSeal.open(blob, key) ?: return (if (pin != null) RemoteState.WrongPin else RemoteState.NeedsPin) to null
        val doc = CloudDocument.decode(plain) ?: return RemoteState.Unreadable to null
        val lastSeen = settings.value(AppSettings.cloudBackupLastSeenAt)?.let(::parseInstant)
        val info = RemoteInfo(
            writtenAt = doc.writtenAt,
            formFactor = doc.formFactor,
            appVersion = doc.appVersion,
            fromThisDevice = doc.deviceId == settings.value(AppSettings.cloudBackupDeviceId),
            unseen = lastSeen == null || doc.writtenAt > lastSeen,
            layout = doc.layout,
        )
        return RemoteState.Readable(info) to doc
    }

    private suspend fun adoptKey(pin: String) {
        val blob = store.read() ?: return
        val header = BackupSeal.header(blob) ?: return
        val key = BackupSeal.deriveKey(pin, header.salt, header.iterations)
        secrets.put(KEY_SECRET, key.salt + key.bytes)
        if (settings.value(AppSettings.cloudBackupDeviceId) == null) settings.set(AppSettings.cloudBackupDeviceId, newId())
    }

    private suspend fun cachedKey(): BackupSeal.Key? {
        val raw = secrets.get(KEY_SECRET) ?: return null
        if (raw.size <= KEY_BYTES) return null
        val saltSize = raw.size - KEY_BYTES
        return BackupSeal.Key(raw.copyOfRange(0, saltSize), iterations, raw.copyOfRange(saltSize, raw.size))
    }

    private fun RemoteState.asOutcome(): RestoreOutcome = when (this) {
        RemoteState.None -> RestoreOutcome.NothingToRestore
        RemoteState.NeedsPin -> RestoreOutcome.NeedsPin
        RemoteState.WrongPin -> RestoreOutcome.WrongPin
        RemoteState.Unreadable -> RestoreOutcome.Unreadable
        is RemoteState.Readable -> RestoreOutcome.Unreadable
    }

    private fun parseInstant(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: IllegalArgumentException) {
        null
    }

    companion object {
        /** The service over [data]'s settings and layout. */
        internal fun create(
            data: com.edde746.plezy.data.LocalData,
            store: CloudBackupStore,
            secrets: SecretStore,
            appVersion: String,
            platform: String,
            formFactor: FormFactor,
            now: () -> Instant,
            newId: () -> String,
        ): CloudBackupService = CloudBackupService(
            store, data.settingsBackup, CloudLayoutReader(data.db, data.profiles)::read, data.deviceSettings, secrets,
            appVersion, platform, formFactor, now, newId,
        )

        private const val KEY_SECRET = "cloud_backup.key"
        private const val KEY_BYTES = 32
    }
}

/** [CloudBackupService.previewRestore]'s answer: the preview, or why there is none. */
sealed interface RestoreOutcomeOrPreview {
    data class Ready(val preview: RestorePreview) : RestoreOutcomeOrPreview
    data class Not(val reason: RestoreOutcome) : RestoreOutcomeOrPreview
}
