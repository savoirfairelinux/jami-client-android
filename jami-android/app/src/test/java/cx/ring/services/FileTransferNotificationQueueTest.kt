package cx.ring.services

import android.net.Uri
import io.reactivex.rxjava3.schedulers.TestScheduler
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import java.util.concurrent.TimeUnit

class FileTransferNotificationQueueTest {
    private val path = mock(Uri::class.java)
    private val scheduler = TestScheduler()
    private val queue = FileTransferNotificationQueue(scheduler.createWorker())
    private val rendered = mutableListOf<String>()

    @Test
    fun progressBurstsRenderOnlyTheLatestUpdatePerFile() {
        repeat(100) { progress("file-a", "a-$it") }
        progress("file-b", "b-0")
        scheduler.triggerActions()
        assertEquals(listOf("a-99", "b-0"), rendered)

        progress("file-a", "a-100")
        progress("file-a", "a-101")
        progress("file-b", "b-1")
        scheduler.advanceTimeBy(499, TimeUnit.MILLISECONDS)
        assertEquals(listOf("a-99", "b-0"), rendered)
        scheduler.advanceTimeBy(1, TimeUnit.MILLISECONDS)
        assertEquals(listOf("a-99", "b-0", "a-101", "b-1"), rendered)
    }

    @Test
    fun stateChangesBypassProgressDelayAndDiscardStaleUpdates() {
        progress("file-a", "progress")
        scheduler.triggerActions()
        progress("file-a", "stale")
        queue.submit(path, "file-a", progressOnly = false) { rendered.add("finished") }
        scheduler.triggerActions()
        assertEquals(listOf("progress", "finished"), rendered)

        queue.submit(path, "file-a", progressOnly = false) { rendered.add("awaiting") }
        progress("file-a", "retry")
        scheduler.triggerActions()
        scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
        assertEquals(listOf("progress", "finished", "awaiting", "retry"), rendered)
    }

    private fun progress(fileId: String, value: String) {
        queue.submit(path, fileId, progressOnly = true) { rendered.add(value) }
    }
}
