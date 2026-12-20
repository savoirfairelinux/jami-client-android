package cx.ring.application

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.startup.InitializationProvider
import com.huawei.hms.push.HmsMessaging
import com.huawei.hms.push.RemoteMessage
import com.huawei.hms.push.RemoteMessage.PRIORITY_HIGH
import com.huawei.hms.push.RemoteMessage.PRIORITY_NORMAL
import com.huawei.hms.push.RemoteMessage.PRIORITY_UNKNOWN
import com.huawei.hms.push.ups.UPSService
import com.huawei.hms.push.ups.entity.TokenResult
import com.huawei.hms.push.ups.entity.UPSRegisterCallBack
import cx.ring.linkdevice.viewmodel.ImportSideViewModel
import cx.ring.service.PushForegroundService
import cx.ring.services.JamiHmsMessagingService
import cx.ring.services.SharedPreferencesServiceImpl
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import net.jami.services.HardwareService
import net.jami.services.NotificationService
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class HuaweiPushTest {
    private val app = spy(JamiApplicationHuawei())
    private val accounts = mock(AccountService::class.java)
    private val device = mock(DeviceRuntimeService::class.java)
    private val context = RuntimeEnvironment.getApplication()
    private val preferences = SharedPreferencesServiceImpl(context, accounts, device)
    private val service = Robolectric.buildService(JamiHmsMessagingService::class.java).get()

    @Before
    fun setUp() {
        JamiApplication.instance = app
        app.mAccountService = accounts
        app.mPreferencesService = preferences
        app.hardwareService = mock(HardwareService::class.java, CALLS_REAL_METHODS)
        app.mNotificationService = mock(NotificationService::class.java)
        doReturn(true).`when`(app).isRuntimeReady
        doReturn(true).`when`(app).isDaemonRunning
        doReturn(true).`when`(app).prepareRuntime()
        doReturn(true).`when`(app).bootstrapDaemon(false)
        `when`(device.pushPlatform).thenAnswer { app.pushPlatform }
        `when`(device.pushToken).thenAnswer { app.pushToken }
    }

    @After
    fun tearDown() {
        JamiApplication.instance = null
    }

    @Test
    fun registrationRunsOffMainAndCannotOverwriteANewerToken() {
        enablePush()
        val (thread, callback) = requestToken()
        assertNotSame(Looper.getMainLooper().thread, thread)
        service.onNewToken("rotated")
        callback.onResult(TokenResult("stale"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("rotated", app.pushToken?.first)
        verify(accounts).setPushNotificationConfig("rotated", "", "huawei")
        verifyNoMoreInteractions(accounts)
    }

    @Test
    fun failedOrEmptyRegistrationDoesNotClearOrRegisterAToken() {
        enablePush()
        val callback = requestToken().second
        callback.onResult(TokenResult(907122050).apply { token = "invalid" })
        callback.onResult(TokenResult(""))
        service.onNewToken("   ")
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(app.pushToken)
        verifyNoInteractions(accounts)
    }

    @Test
    fun tokenArrivingAfterLinkIsAppliedOnce() {
        val details = linkDevice()
        assertTrue(preferences.settings.enablePushNotifications)
        assertEquals("huawei", details[ConfigKey.PROXY_PUSH_PLATFORM.key])
        assertFalse(details.containsKey(ConfigKey.PROXY_PUSH_TOKEN.key))
        val callback = requestToken().second
        callback.onResult(TokenResult("late"))
        shadowOf(Looper.getMainLooper()).idle()
        verify(accounts).setPushNotificationConfig("late", "", "huawei")
        service.onNewToken("late")
        shadowOf(Looper.getMainLooper()).idle()
        verify(accounts, times(1)).setPushNotificationConfig(anyString(), anyString(), anyString())
    }

    @Test
    fun linkingAndTokenRotationRespectExplicitOptOut() {
        preferences.settings = preferences.settings.copy(enablePushNotifications = false, enablePermanentService = true)
        service.onNewToken("available")
        shadowOf(Looper.getMainLooper()).idle()
        val details = linkDevice()
        service.onNewToken("rotated")
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(preferences.settings.enablePushNotifications)
        assertFalse(details.containsKey(ConfigKey.PROXY_PUSH_TOKEN.key))
        assertEquals("false", details[ConfigKey.PROXY_ENABLED.key])
        verify(accounts, never()).setPushNotificationConfig(anyString(), anyString(), anyString())
    }

    @Test
    fun disablingPushWithdrawsTheTokenInsteadOfRegisteringItAgain() {
        enablePush()
        service.onNewToken("current")
        shadowOf(Looper.getMainLooper()).idle()
        clearInvocations(accounts)
        preferences.settings = preferences.settings.copy(enablePushNotifications = false)
        verify(accounts).setPushNotificationToken("")
        verify(accounts, never()).setPushNotificationConfig(anyString(), anyString(), anyString())
    }

    @Test
    fun downgradedCallKeepsTheWakeLockButDoesNotStartAForegroundService() {
        val data = mapOf("to" to "private-account", "pt" to "videoCall", "ids" to "873244")
        val hardware = app.hardwareService
        doReturn(File(context.cacheDir, "push.log")).`when`(hardware).pushLogFile
        val log = hardware.startPushLogs().test()
        deliver(data, PRIORITY_HIGH, PRIORITY_NORMAL)
        verify(accounts).pushNotificationReceived("", data)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertNull(shadowOf(context).nextStartedService)
        assertEquals(1, hardware.normalPriorityPushCount)
        assertEquals(0, hardware.highPriorityPushCount)
        log.awaitCount(1).assertValue {
            it.contains("HIGH") && it.contains("NORMAL") && !it.contains("private-account") && !it.contains("873244")
        }
        hardware.stopPushLogs()
    }

    @Test
    fun onlyProtectedDeliveriesSuppressHighPriorityRedelivery() {
        val data = mapOf("pt" to "audioCall", "ids" to "37836")
        deliver(data, PRIORITY_HIGH, PRIORITY_NORMAL)
        shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.SECONDS)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        assertNull(shadowOf(context).nextStartedService)
        deliver(data, PRIORITY_HIGH, PRIORITY_HIGH)
        assertEquals(PushForegroundService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
        deliver(data, PRIORITY_HIGH, PRIORITY_HIGH)
        assertNull(shadowOf(context).nextStartedService)
        verify(accounts, times(3)).pushNotificationReceived("", data)
    }

    @Test
    fun stoppingTheLastActivityProtectsCurrentAndSubsequentFetchesWithoutLifecycleDelay() {
        Robolectric.setupContentProvider(InitializationProvider::class.java)
        doReturn(true).`when`(app).bootstrapDaemon(true)
        doAnswer {
            context.registerActivityLifecycleCallbacks(it.getArgument(0))
            null
        }.`when`(app).registerActivityLifecycleCallbacks(any())
        ReflectionHelpers.callInstanceMethod<Void>(app, "setupActivityListener")
        val message = mapOf("pt" to "application/invite")
        Robolectric.buildActivity(Activity::class.java).setup().use { activity ->
            deliver(message, PRIORITY_HIGH, PRIORITY_HIGH)
            assertNull(shadowOf(context).nextStartedService)
            activity.pause().stop()
            assertTrue(ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            assertEquals(PushForegroundService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
            deliver(message, PRIORITY_HIGH, PRIORITY_HIGH)
            assertEquals(PushForegroundService::class.java.name, shadowOf(context).nextStartedService?.component?.className)
            activity.restart().start().resume()
            deliver(message, PRIORITY_HIGH, PRIORITY_HIGH)
            shadowOf(Looper.getMainLooper()).idleFor(11, TimeUnit.SECONDS)
            activity.pause().stop()
            assertNull(shadowOf(context).nextStartedService)
        }
        assertEquals(3, app.hardwareService.highPriorityPushCount)
    }

    @Test
    fun normalPresenceReleasesTheLockButRenewalsRemainActionable() {
        deliver(mapOf("pt" to "presence"), PRIORITY_NORMAL, PRIORITY_NORMAL)
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld)
        deliver(mapOf("timeout" to "key"), PRIORITY_NORMAL, PRIORITY_NORMAL)
        assertTrue(ShadowPowerManager.getLatestWakeLock().isHeld)
        deliver(mapOf("pt" to "audioCall"), PRIORITY_HIGH, PRIORITY_UNKNOWN)
        assertNull(shadowOf(context).nextStartedService)
        assertEquals(2, app.hardwareService.normalPriorityPushCount)
        assertEquals(1, app.hardwareService.unknownPriorityPushCount)
    }

    private fun deliver(data: Map<String, String>, requested: Int, delivered: Int) {
        val body = JSONObject()
            .put("oriUrgency", requested)
            .put("urgency", delivered)
            .put("msgContent", JSONObject().put("data", JSONObject(data).toString()))
        service.onMessageReceived(RemoteMessage(Bundle().apply {
            putByteArray("message_body", body.toString().toByteArray())
        }))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun enablePush() {
        preferences.settings = preferences.settings.copy(enablePushNotifications = true)
        clearInvocations(accounts)
    }

    private fun linkDevice(): Map<String, String> {
        val details = hashMapOf<String, String>()
        val account = mock(Account::class.java)
        `when`(accounts.getAccountTemplate(AccountConfig.ACCOUNT_TYPE_JAMI)).thenReturn(Single.just(details))
        `when`(accounts.addAccount(details)).thenReturn(Observable.just(account))
        `when`(accounts.authResultObservable).thenReturn(Observable.never())
        ImportSideViewModel(accounts, Schedulers.trampoline(), device, preferences)
        return details
    }

    private fun requestToken(): Pair<Thread, UPSRegisterCallBack> {
        val request = CompletableFuture<Pair<Thread, UPSRegisterCallBack>>()
        val messaging = mock(HmsMessaging::class.java)
        fun withHms(task: Runnable) {
            mockStatic(HmsMessaging::class.java) { messaging }.use {
                mockStatic(UPSService::class.java) { call ->
                    request.complete(Thread.currentThread() to call.getArgument<UPSRegisterCallBack>(4))
                    null
                }.use { task.run() }
            }
        }
        // Static SDK mocks are thread-local. Intercept both the caller and the Rx worker.
        val io = Schedulers.io()
        RxJavaPlugins.setIoSchedulerHandler {
            Schedulers.from { task -> io.scheduleDirect { withHms(task) } }
        }
        try {
            withHms { ReflectionHelpers.callInstanceMethod<Void>(app, "onRuntimeReady") }
            return request.get(5, TimeUnit.SECONDS)
        } finally {
            RxJavaPlugins.setIoSchedulerHandler(null)
        }
    }
}
