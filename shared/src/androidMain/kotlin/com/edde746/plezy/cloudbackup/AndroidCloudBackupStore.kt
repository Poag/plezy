package com.edde746.plezy.cloudbackup

// UNBUILT AND UNLINTED: written without an Android SDK on the machine. It uses only java.io and Context.getFilesDir and
// getNoBackupFilesDir; build and lint it (`:app-android:assembleDebug :app-android:lintDebug`) before trusting it.

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * [CloudBackupStore] on Android: the sealed blob is one file in the app's [Context.getFilesDir], which Auto Backup
 * carries (`res/xml/backup_rules.xml` and `data_extraction_rules.xml` exclude only what is device-bound, not this).
 * Google uploads it on its own schedule and puts it back only at install or device setup, so this store can't say
 * whether a copy reached Google, and a restore from another install isn't on demand.
 *
 * The file is written beside itself and renamed over the old one, so a backup running mid-write never sees half a blob.
 * Nothing about the file's content or path reaches a log or an exception.
 */
class AndroidCloudBackupStore internal constructor(private val directory: File) : CloudBackupStore {
    constructor(context: Context) : this(File((context.applicationContext ?: context).filesDir, DIRECTORY))

    private val file get() = File(directory, FILE)

    /** Auto Backup can't be asked whether it is on for this device, so the file is always writable. */
    override suspend fun availability(): CloudAvailability = CloudAvailability.AVAILABLE

    override suspend fun read(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            file.takeIf { it.isFile }?.readBytes()
        } catch (e: IOException) {
            throw CloudBackupStoreException(CloudBackupStoreException.Kind.FAILED, e)
        }
    }

    override suspend fun write(blob: ByteArray) {
        withContext(Dispatchers.IO) {
            try {
                if (!directory.isDirectory && !directory.mkdirs()) throw IOException("no directory")
                val partial = File(directory, "$FILE.partial")
                partial.writeBytes(blob)
                if (!partial.renameTo(file)) {
                    partial.delete()
                    throw IOException("not renamed")
                }
            } catch (e: IOException) {
                throw CloudBackupStoreException(CloudBackupStoreException.Kind.FAILED, e)
            }
        }
    }

    override suspend fun delete() {
        withContext(Dispatchers.IO) {
            try {
                File(directory, "$FILE.partial").delete()
                if (file.exists() && !file.delete()) throw IOException("not deleted")
            } catch (e: IOException) {
                throw CloudBackupStoreException(CloudBackupStoreException.Kind.FAILED, e)
            }
        }
    }

    private companion object {
        const val DIRECTORY = "cloud_backup"
        const val FILE = "blob.bin"
    }
}

/**
 * Whether this start is the first of an install whose data came from a backup. [Context.getNoBackupFilesDir] is never
 * backed up or transferred, so a marker kept there is missing exactly when the database arrived from elsewhere or the
 * app is new; [RestoredInstallCleanup] tells those apart by the form factor the database records.
 */
class AndroidRestoreMarker(context: Context) {
    private val marker = File((context.applicationContext ?: context).noBackupFilesDir, "install_marker")

    /** True once per install: the start that finds no marker, which it then writes. */
    fun consumeFirstStart(): Boolean {
        if (marker.exists()) return false
        return try {
            marker.createNewFile()
            true
        } catch (e: IOException) {
            // Unwritable: treat as no restore, so settings are never dropped on a guess.
            false
        }
    }
}
