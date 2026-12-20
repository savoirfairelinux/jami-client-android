package cx.ring.services

import android.app.Application
import androidx.lifecycle.ProcessLifecycleOwner
import cx.ring.R
import fi.iki.elonen.NanoHTTPD
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import net.jami.model.Account
import net.jami.services.AccountService
import net.jami.services.CallService
import net.jami.services.ContactService
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.PreferencesService
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class PushPingsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val clock = TestScheduler()
    private val accounts = mock(AccountService::class.java)
    private val account = mock(Account::class.java)
    private val preferences = mock(PreferencesService::class.java)
    private val device = mock(DeviceRuntimeService::class.java)
    private val hardware = mock(HardwareService::class.java)
    private lateinit var notifications: NotificationServiceImpl
    private lateinit var client: OkHttpClient
    private val requests = LinkedBlockingQueue<JSONObject>()
    private val paths = LinkedBlockingQueue<String>()
    @Volatile private var status = NanoHTTPD.Response.Status.ACCEPTED
    @Volatile private var responseGate: CountDownLatch? = null
    private val proxy = object : NanoHTTPD("127.0.0.1", 0) {
        override fun serve(session: IHTTPSession): Response {
            paths.add(session.uri)
            if (session.uri != "/node/pingPush" || session.method != Method.POST)
                return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "")
            val files = hashMapOf<String, String>()
            session.parseBody(files)
            requests.add(JSONObject(files.getValue("postData")))
            responseGate?.await(10, TimeUnit.SECONDS)
            return newFixedLengthResponse(status, "application/json", "{}").apply {
                if (status == Response.Status.REDIRECT) addHeader("Location", "/redirected")
            }
        }
    }

    @Before
    fun setUp() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val server = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        proxy.makeSecure(server.sslContext().serverSocketFactory, null)
        client = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        proxy.start()
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setComputationSchedulerHandler { clock }
        `when`(account.isDhtProxyEnabled).thenReturn(true)
        `when`(account.dhtProxyUsed).thenReturn("127.0.0.1:${proxy.listeningPort}")
        `when`(accounts.getAccount("account")).thenReturn(account)
        `when`(preferences.isPushAllowed).thenReturn(true)
        `when`(device.pushPlatform).thenReturn("huawei")
        `when`(device.pushToken).thenReturn("test-token" to "")
        notifications = NotificationServiceImpl(
            context, accounts, mock(ContactService::class.java),
            preferences, device, mock(CallService::class.java), hardware, client
        )
    }

    @After
    fun tearDown() {
        responseGate?.countDown()
        client.dispatcher.cancelAll()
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
        `when`(account.dhtProxyUsed).thenReturn("https://127.0.0.1:${proxy.listeningPort}/")
        `when`(device.pushPlatform).thenReturn("unifiedpush")
        `when`(device.pushToken).thenReturn("https://push.invalid/test" to "public|auth")
        val request = ping()
        assertEquals("unifiedpush", request.getString("platform"))
        assertEquals("public|auth", request.getString("topic"))
    }

    @Test
    fun redirectsCannotResubmitThePing() {
        status = NanoHTTPD.Response.Status.REDIRECT
        ping()
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_failed))
        assertEquals(listOf("/node/pingPush"), paths.toList())
    }

    @Test
    fun expiryCancelsAnOutstandingHttpCall() {
        responseGate = CountDownLatch(1)
        notifications.testPushNotification("account")
        takeRequest()
        val call = client.dispatcher.runningCalls().single()
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        assertTrue(call.isCanceled())
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_timeout))
    }

    @Test
    fun anExplicitHttpProxyNeverReceivesUnifiedPushCredentials() {
        `when`(account.dhtProxyUsed).thenReturn("http://127.0.0.1:${proxy.listeningPort}")
        `when`(device.pushPlatform).thenReturn("unifiedpush")
        `when`(device.pushToken).thenReturn("https://push.invalid/test" to "public|auth")
        notifications.testPushNotification("account")
        assertTrue(requests.isEmpty())
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_failed))
    }

    @Test
    fun resumingAfterDeepSleepExpiresAnUnansweredPingWithoutAnotherPush() {
        val results = LinkedBlockingQueue<Int>()
        val pings = PushPings(accounts, preferences, device, client) { results.add(it) }
        awaitHttp { pings.send("account") }
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        pings.onResume(ProcessLifecycleOwner.get())
        assertEquals(listOf(R.string.push_test_timeout), results.toList())
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        assertEquals(1, results.size)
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
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_received))
        notifications.processPush(pong + ("ping_id" to first))
        verify(hardware, times(2)).pushLogMessage(context.getString(R.string.push_test_received))
    }

    @Test
    fun rejectedAndTimedOutTestsIgnoreLatePongs() {
        val unanswered = ping().getString("ping_id")
        status = NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE
        val rejected = ping().getString("ping_id")
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_failed))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_timeout))
        for (id in listOf(unanswered, rejected))
            notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        verify(hardware, never()).pushLogMessage(context.getString(R.string.push_test_received))
    }

    @Test
    fun aPongThatWakesTheDeviceAfterTheDeadlineIsNotASuccess() {
        val id = ping().getString("ping_id")
        ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(1))
        notifications.processPush(mapOf("to" to "account", "pong" to "true", "ping_id" to id))
        clock.advanceTimeBy(1, TimeUnit.MINUTES)
        verify(hardware).pushLogMessage(context.getString(R.string.push_test_timeout))
        verify(hardware, never()).pushLogMessage(context.getString(R.string.push_test_received))
    }

    @Test
    fun legacyPongsOnlyRetryServicesForTheirOwnAccount() {
        val results = LinkedBlockingQueue<Int>()
        val pings = PushPings(accounts, preferences, device, client) { results.add(it) }
        var retries = 0
        awaitHttp { pings.send("account") }
        awaitHttp { pings.send("account") { retries++ } }
        val legacy = mapOf("to" to "account", "pong" to "true")
        pings.receive(legacy + ("to" to "other"), true)
        pings.receive(legacy + ("ping_id" to "unknown"), true)
        assertEquals(0, retries)
        pings.receive(legacy, true)
        pings.receive(legacy, true)
        assertEquals(1, retries)
        assertTrue(results.isEmpty())
    }

    @Test
    fun aDowngradedPongCannotStartAService() {
        val pings = PushPings(accounts, preferences, device, client) { fail("Unexpected test result") }
        pings.send("account") { fail("Foreground start not allowed") }
        val id = takeRequest().getString("ping_id")
        pings.receive(mapOf("to" to "account", "pong" to "true", "ping_id" to id), false)
    }

    private fun ping(): JSONObject {
        awaitHttp { notifications.testPushNotification("account") }
        return takeRequest()
    }

    private fun awaitHttp(send: () -> Unit) {
        val done = CountDownLatch(1)
        client.dispatcher.idleCallback = Runnable { done.countDown() }
        try {
            send()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            client.dispatcher.idleCallback = null
        }
    }

    private fun takeRequest() = checkNotNull(requests.poll(5, TimeUnit.SECONDS))
}
