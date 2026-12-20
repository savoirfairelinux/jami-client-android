package cx.ring.services

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import cx.ring.R
import fi.iki.elonen.NanoHTTPD
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import net.jami.model.Account
import net.jami.model.ContactViewModel
import net.jami.model.Conversation
import net.jami.model.Uri
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.services.AccountService
import net.jami.services.CallService
import net.jami.services.ContactService
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.PreferencesService
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PushPingsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val clock = TestScheduler()
    private val accounts = mock(AccountService::class.java)
    private val preferences = mock(PreferencesService::class.java)
    private val device = mock(DeviceRuntimeService::class.java)
    private val hardware = mock(HardwareService::class.java)
    private lateinit var notifications: NotificationServiceImpl
    private val requests = LinkedBlockingQueue<JSONObject>()
    @Volatile private var status = NanoHTTPD.Response.Status.ACCEPTED
    private val proxy = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            if (session.uri != "/node/pingPush" || session.method != Method.POST)
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            val files = hashMapOf<String, String>()
            session.parseBody(files)
            requests.add(JSONObject(files.getValue("postData")))
            return newFixedLengthResponse(status, "application/json", "{}")
        }
    }

    @Before
    fun setUp() {
        proxy.start()
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
        val account = mock(Account::class.java)
        `when`(account.isDhtProxyEnabled).thenReturn(true)
        `when`(account.dhtProxyUsed).thenReturn("127.0.0.1:${proxy.listeningPort}")
        `when`(accounts.getAccount("account")).thenReturn(account)
        `when`(preferences.isPushAllowed).thenReturn(true)
        `when`(device.pushPlatform).thenReturn("huawei")
        `when`(device.pushToken).thenReturn("test-token" to "")
        notifications = NotificationServiceImpl(
            context, accounts, mock(ContactService::class.java),
            preferences, device, mock(CallService::class.java), hardware
        )
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
        proxy.stop()
    }

    @Test
    fun pingUsesTheActiveProviderAndADistinctIdPerTest() {
        val first = ping()
        assertEquals("huawei", first.getString("platform"))
        assertEquals("account", first.getString("client_id"))
        assertEquals("test-token", first.getString("key"))
        assertNotEquals(first.getString("ping_id"), ping().getString("ping_id"))
    }

    @Test
    fun unifiedPushIncludesTheEndpointTopic() {
        `when`(device.pushPlatform).thenReturn("unifiedpush")
        `when`(device.pushToken).thenReturn("https://push.invalid/test" to "public|auth")
        val request = ping()
        assertEquals("unifiedpush", request.getString("platform"))
        assertEquals("public|auth", request.getString("topic"))
    }

    @Test
    fun onlyTheMatchingPongCanConfirmEachTestOnce() {
        val first = ping().getString("ping_id")
        val second = ping().getString("ping_id")
        val pong = mapOf("to" to "account", "pong" to "true", "ping_id" to second)
        notifications.processPush(pong - "pong")
        notifications.processPush(pong + ("to" to "other"))
        notifications.processPush(pong - "ping_id")
        notifications.processPush(pong + ("ping_id" to "unknown"))
        verify(hardware, never()).pushLogMessage(anyString())
        notifications.processPush(pong)
        notifications.processPush(pong)
        verify(hardware).pushLogMessage(contains(second))
        verify(hardware, never()).pushLogMessage(contains(first))
        notifications.processPush(pong + ("ping_id" to first))
        verify(hardware).pushLogMessage(contains(first))
        verify(hardware, times(2)).pushLogMessage(contains(context.getString(android.R.string.ok)))
    }

    @Test
    fun rejectedAndTimedOutTestsIgnoreLatePongs() {
        val unanswered = ping().getString("ping_id")
        status = NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE
        val rejected = ping().getString("ping_id")
        verify(hardware).pushLogMessage(contains(context.getString(R.string.message_failed)))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        verify(hardware).pushLogMessage(contains(context.getString(R.string.peer_services_error_timeout)))
        for (id in listOf(unanswered, rejected))
            notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        verify(hardware, never()).pushLogMessage(contains(context.getString(android.R.string.ok)))
    }

    @Test
    fun aPongThatWakesTheDeviceAfterTheDeadlineIsNotASuccess() {
        val id = ping().getString("ping_id")
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        verify(hardware).pushLogMessage(contains(context.getString(R.string.peer_services_error_timeout)))
        verify(hardware, never()).pushLogMessage(contains(context.getString(android.R.string.ok)))
    }

    @Test
    fun legacyPongsOnlyRetryServicesForTheirOwnAccount() {
        val pings = PushPings(accounts, preferences, device) { _, _ -> fail("No verified test pong") }
        var retries = 0
        pings.send("account")
        pings.send("account") { retries++ }
        val legacy = mapOf("to" to "account", "pong" to "true")
        pings.receive(legacy + ("to" to "other"), true)
        pings.receive(legacy + ("ping_id" to "unknown"), true)
        assertEquals(0, retries)
        pings.receive(legacy, true)
        pings.receive(legacy, true)
        assertEquals(1, retries)
    }

    @Test
    fun expiredRetriesCannotConsumeALegacyPongAfterSleep() {
        val pings = PushPings(accounts, preferences, device) { _, _ -> fail("Unexpected test result") }
        var retries = 0
        pings.send("account") { fail("Expired service retry") }
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        pings.send("account") { retries++ }
        pings.receive(mapOf("to" to "account", "pong" to "true"), true)
        assertEquals(1, retries)
    }

    @Test
    fun aPongCannotRestartAStoppedTransfer() {
        val serviceContext = object : ContextWrapper(context) {
            var attempts = 0
            override fun startForegroundService(service: Intent): ComponentName? {
                attempts++
                if (attempts == 1) throw ForegroundServiceStartNotAllowedException("Background")
                return service.component
            }
        }
        val contacts = mock(ContactService::class.java)
        val author = mock(ContactViewModel::class.java)
        val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "test"), Conversation.Mode.OneToOne)
        `when`(contacts.getLoadedContact("account", "author")).thenReturn(Single.just(author))
        `when`(contacts.getLoadedConversation(conversation)).thenReturn(Single.error(IllegalStateException("No avatar")))
        val transfer = DataTransfer("file", "account", "author", "file.txt", false, 0, 100, 50)
        transfer.transferStatus = TransferStatus.TRANSFER_ONGOING
        val service = NotificationServiceImpl(
            serviceContext, accounts, contacts, preferences, device, mock(CallService::class.java), hardware
        )
        service.showFileTransferNotification(conversation, transfer)
        assertEquals(1, serviceContext.attempts)
        val id = requests.remove().getString("ping_id")
        service.removeTransferNotification("account", conversation.uri, "file")
        service.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        assertEquals(1, serviceContext.attempts)
    }

    @Test
    fun aDowngradedPongCannotStartAService() {
        val pings = PushPings(accounts, preferences, device) { _, _ -> fail("Unexpected test result") }
        pings.send("account") { fail("Foreground start not allowed") }
        val id = requests.remove().getString("ping_id")
        pings.receive(mapOf("to" to "account", "pong" to "true", "ping_id" to id), false)
    }

    private fun ping(): JSONObject {
        notifications.testPushNotification("account")
        return checkNotNull(requests.poll(2, TimeUnit.SECONDS))
    }
}
