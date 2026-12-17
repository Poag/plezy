package com.edde746.plezy.cloudbackup

/**
 * Where the one cloud backup lives: an opaque, already encrypted blob in the storage of the account signed in on this
 * device (iCloud key-value storage on Apple, a file Google's Auto Backup carries on Android). An implementation moves
 * bytes and knows nothing of their content; it never logs them.
 */
interface CloudBackupStore {
    /** Whether the platform can hold a backup right now, and if not why. */
    suspend fun availability(): CloudAvailability

    /** The stored blob, or null when there is none (or none has arrived on this device yet). */
    suspend fun read(): ByteArray?

    /** Replaces the stored blob. @throws CloudBackupStoreException when it can't be written. */
    suspend fun write(blob: ByteArray)

    /** Removes the stored blob; none stored is not an error. */
    suspend fun delete()
}

enum class CloudAvailability {
    AVAILABLE,

    /** This build or device has no cloud storage (an Amazon or sideloaded Android build, a desktop). */
    UNSUPPORTED,

    /** The account has the storage turned off or isn't signed in (iCloud off, Google backup off). */
    DISABLED_BY_ACCOUNT,
}

/** A store that couldn't read or write. [kind] is all the UI and logs get: no content, key or path. */
class CloudBackupStoreException(val kind: Kind, cause: Throwable? = null) : Exception("Cloud backup store: ${kind.name}", cause) {
    enum class Kind { UNAVAILABLE, QUOTA, FAILED }
}
