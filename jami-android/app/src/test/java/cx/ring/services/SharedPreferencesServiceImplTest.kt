package cx.ring.services

import android.app.Application
import android.content.Context
import net.jami.model.interaction.DataTransfer
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SharedPreferencesServiceImplTest {
    private lateinit var context: Context
    private lateinit var service: SharedPreferencesServiceImpl

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SharedPreferencesServiceImpl.getAccountPreferences(context, ACCOUNT_ID)
            .edit().clear().commit()
        service = SharedPreferencesServiceImpl(
            context, mock(AccountService::class.java), mock(DeviceRuntimeService::class.java)
        )
    }

    @Test
    fun alwaysAcceptsFilesLargerThanIntMaxValue() {
        setSliderValue(100)

        assertTrue(canAutoAccept(5_000_000_000L))
    }

    @Test
    fun neverSettingRejectsEvenEmptyFiles() {
        setSliderValue(0)

        assertFalse(canAutoAccept(0))
    }

    @Test
    fun finiteLimitsUseTheDisplayedDecimalMegabytes() {
        assertTrue(canAutoAccept(32_000_000))
        assertFalse(canAutoAccept(32_000_001))

        setSliderValue(2)
        assertTrue(canAutoAccept(2_000_000))
        assertFalse(canAutoAccept(2_000_001))
    }

    private fun setSliderValue(value: Int) {
        SharedPreferencesServiceImpl.getAccountPreferences(context, ACCOUNT_ID)
            .edit().putInt("acceptIncomingFilesMaxSize", value).commit()
    }

    private fun canAutoAccept(size: Long) =
        DataTransfer("file-id", ACCOUNT_ID, "peer-uri", "file.bin", false, 0L, size, 0L)
            .canAutoAccept(service.getMaxFileAutoAccept(ACCOUNT_ID))

    companion object {
        private const val ACCOUNT_ID = "account-test"
    }
}
