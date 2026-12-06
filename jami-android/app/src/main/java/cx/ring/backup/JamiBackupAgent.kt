package cx.ring.backup

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.app.backup.FullRestoreDataInput
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.RequiresApi
import cx.ring.application.JamiApplication
import java.io.File

class JamiBackupAgent : BackupAgent() {
    private var restoreFailed = false
    private var restoredFileCount: Int? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(runtimeLock) {
            isActive = true
            generation++
        }
        PortableSettingsBackup.discardStaged(this)
        AccountDataBackup.discardStaged(this)
    }

    override fun onDestroy() {
        PortableSettingsBackup.discardStaged(this)
        AccountDataBackup.discardStaged(this)
        synchronized(runtimeLock) { isActive = false }
        super.onDestroy()
        JamiApplication.from(this)?.resumeAfterBackup()
    }

    override fun onFullBackup(data: FullBackupDataOutput) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || !isDeviceTransfer(data.transportFlags)) return
        prepareExport()
        val snapshot = File(filesDir, PortableSettingsBackup.RELATIVE_PATH)
        val marker = File(filesDir, AccountDataBackup.MARKER_PATH)
        try {
            check(snapshot.parentFile!!.isDirectory || snapshot.parentFile!!.mkdirs())
            snapshot.writeBytes(PortableSettingsBackup.snapshot(this))
            fullBackupFile(snapshot, data)
            var fileCount = 0
            for (file in AccountDataBackup.transferEntries(this)) {
                fullBackupFile(file, data)
                if (file.isFile) fileCount++
            }
            marker.writeBytes(AccountDataBackup.marker(fileCount))
            fullBackupFile(marker, data)
        } finally {
            snapshot.delete()
            marker.delete()
        }
    }

    override fun onEstimateFullBackupBytes(quotaBytes: Long, transportFlags: Int): Long {
        if (!isDeviceTransfer(transportFlags)) return 0L
        prepareExport()
        var size = PortableSettingsBackup.snapshot(this).size.toLong()
        var fileCount = 0
        for (file in AccountDataBackup.transferFiles(this)) {
            size = Math.addExact(size, file.length())
            fileCount++
        }
        return Math.addExact(size, AccountDataBackup.marker(fileCount).size.toLong())
    }

    private fun prepareExport() {
        requireStoppedDaemon()
        AccountDataBackup.applyPending(this)
        PortableSettingsBackup.applyPending(this)
    }

    private fun requireStoppedDaemon() {
        check(isActive && JamiApplication.from(this)?.isDaemonRunning != true) {
            "Account transfer requires a stopped daemon"
        }
    }

    @RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
    override fun onRestoreFile(data: FullRestoreDataInput) {
        val flags = data.transportFlags
        // Some transports omit flags when restoring, even for a device transfer.
        if (flags != 0 && !isDeviceTransfer(flags)) {
            rejectRestore("Ignoring unsupported restore transport (flags=$flags, source version=${data.appVersionCode})")
            discardRestoreBytes(data.data, data.size)
            return
        }
        super.onRestoreFile(data)
    }

    override fun onRestoreFile(
        data: ParcelFileDescriptor, size: Long, destination: File, type: Int, mode: Long, mtime: Long
    ) {
        if (restoreFailed) {
            discardRestoreBytes(data, size)
            return
        }
        requireStoppedDaemon()
        if (type != TYPE_FILE && type != TYPE_DIRECTORY) return
        val expected = File(filesDir, PortableSettingsBackup.RELATIVE_PATH)
        val marker = File(filesDir, AccountDataBackup.MARKER_PATH)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(data.fileDescriptor)).use { input ->
                when (destination.canonicalFile) {
                    expected.canonicalFile -> {
                        require(type == TYPE_FILE)
                        PortableSettingsBackup.stage(this, input, size)
                    }
                    marker.canonicalFile -> {
                        require(type == TYPE_FILE)
                        require(restoredFileCount == null) { "Duplicate account transfer marker" }
                        restoredFileCount = AccountDataBackup.readMarker(input, size)
                    }
                    else -> {
                        val path = AccountDataBackup.restorePath(this, destination) ?: return
                        if (type == TYPE_DIRECTORY) {
                            require(size == 0L)
                            AccountDataBackup.stageDirectory(this, path)
                        } else {
                            AccountDataBackup.stage(this, path, input, size)
                        }
                    }
                }
            }
        } catch (exception: Exception) {
            rejectRestore("Ignoring invalid device transfer (${exception.javaClass.simpleName})")
        }
    }

    private fun rejectRestore(reason: String) {
        if (restoreFailed) return
        restoreFailed = true
        Log.w(TAG, reason)
        PortableSettingsBackup.discardStaged(this)
        AccountDataBackup.discardStaged(this)
    }

    private fun discardRestoreBytes(data: ParcelFileDescriptor, size: Long) {
        if (size <= 0) return
        // Drain only this entry so the system's restore pipe can continue.
        ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(data.fileDescriptor)).use { input ->
            val buffer = ByteArray(minOf(size, 32 * 1024L).toInt())
            var remaining = size
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count <= 0) {
                    Log.w(TAG, "Truncated ignored restore entry")
                    return
                }
                remaining -= count
            }
        }
    }

    override fun onRestoreFinished() {
        if (restoreFailed) return
        requireStoppedDaemon()
        AccountDataBackup.finishRestore(this, restoredFileCount)
        PortableSettingsBackup.finishRestore(this)
    }

    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput, newState: ParcelFileDescriptor) = Unit

    override fun onRestore(data: BackupDataInput, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit

    companion object {
        private const val TAG = "JamiBackupAgent"
        internal val runtimeLock = Any()
        internal fun isDeviceTransfer(transportFlags: Int): Boolean =
            transportFlags and FLAG_DEVICE_TO_DEVICE_TRANSFER != 0 &&
                transportFlags and FLAG_CROSS_PLATFORM_DATA_TRANSFER_IOS == 0

        @Volatile
        var isActive = false
            private set
        @Volatile
        internal var generation = 0L
            private set

        internal fun canStartRuntime(expectedGeneration: Long): Boolean =
            !isActive && generation == expectedGeneration
    }
}