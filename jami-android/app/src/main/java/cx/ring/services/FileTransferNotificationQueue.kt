package cx.ring.services

import android.net.Uri
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.disposables.Disposable
import java.util.concurrent.TimeUnit

internal class FileTransferNotificationQueue(private val worker: Scheduler.Worker) {
    private class Progress(var latest: (() -> Unit)?) {
        var scheduled: Disposable? = null
    }

    private val pending = mutableMapOf<Pair<Uri, String>, Progress>()

    @Synchronized
    fun submit(path: Uri, fileId: String, progressOnly: Boolean, action: () -> Unit) {
        val key = path to fileId
        if (!progressOnly) {
            pending.remove(key)?.scheduled?.dispose()
            worker.schedule(action)
            return
        }

        val progress = pending[key]
        if (progress != null) {
            progress.latest = action
        } else {
            val first = Progress(action)
            pending[key] = first
            schedule(key, first, 0)
        }
    }

    private fun schedule(key: Pair<Uri, String>, progress: Progress, delayMs: Long) {
        progress.scheduled = worker.schedule({
            val action = synchronized(this) {
                if (pending[key] !== progress) return@schedule
                val latest = progress.latest
                if (latest == null) {
                    pending.remove(key)
                    return@schedule
                }
                progress.scheduled = null
                progress.latest = null
                latest
            }
            try {
                action()
            } finally {
                synchronized(this) {
                    if (pending[key] === progress) schedule(key, progress, PROGRESS_INTERVAL_MS)
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 500L
    }
}
