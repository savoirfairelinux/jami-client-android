package cx.ring.services

import android.app.Application
import android.content.Context
import net.jami.model.interaction.DataTransfer
import net.jami.services.AccountService
import net.jami.services.DeviceRuntimeService
import org.junit.Assert.assertEquals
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
            context,
            mock(AccountService::class.java),
            mock(DeviceRuntimeService::class.java)
        )
    }

    @Test
    fun maxSliderValueMeansUnlimitedAutoAccept() {
        SharedPreferencesServiceImpl.getAccountPreferences(context, ACCOUNT_ID)
            .edit().putInt("acceptIncomingFilesMaxSize", 100).commit()

        val maxSize = service.getMaxFileAutoAccept(ACCOUNT_ID)
        val file150MiB = transferOfSize(150L * 1024 * 1024)
        val file5GiB = transferOfSize(5L * 1024 * 1024 * 1024)

        assertTrue(file150MiB.canAutoAccept(maxSize))
        assertTrue(file5GiB.canAutoAccept(maxSize))
    }

    @Test
    fun zeroSliderValueDisablesAutoAcceptEvenForEmptyFiles() {
        SharedPreferencesServiceImpl.getAccountPreferences(context, ACCOUNT_ID)
            .edit().putInt("acceptIncomingFilesMaxSize", 0).commit()

        val maxSize = service.getMaxFileAutoAccept(ACCOUNT_ID)

        assertEquals(0, maxSize)
        assertFalse(transferOfSize(0L).canAutoAccept(maxSize))
    }

    @Test
    fun defaultMaxFileAutoAcceptMatchesPreferenceXmlDefault() {
        assertEquals(32 * 1024 * 1024, service.getMaxFileAutoAccept(ACCOUNT_ID))
    }

    @Test
    fun manualResumeClearsOnlyTheSelectedPersistentSuppression() {
        service.suppressAutoAccept(ACCOUNT_ID, "file-1")
        service.suppressAutoAccept(ACCOUNT_ID, "file-2")
        service.suppressAutoAccept("other-account", "file-1")

        service.clearAutoAcceptSuppression(ACCOUNT_ID, "file-1")

        val reloaded = SharedPreferencesServiceImpl(context, mock(AccountService::class.java),
            mock(DeviceRuntimeService::class.java))
        assertFalse(reloaded.isAutoAcceptSuppressed(ACCOUNT_ID, "file-1"))
        assertTrue(reloaded.isAutoAcceptSuppressed(ACCOUNT_ID, "file-2"))
        assertTrue(reloaded.isAutoAcceptSuppressed("other-account", "file-1"))
    }

    @Test
    fun suppressAutoAcceptPersistsPerAccountAndFileId() {
        assertFalse(service.isAutoAcceptSuppressed(ACCOUNT_ID, "file-1"))

        service.suppressAutoAccept(ACCOUNT_ID, "file-1")

        assertTrue(service.isAutoAcceptSuppressed(ACCOUNT_ID, "file-1"))
        assertFalse(service.isAutoAcceptSuppressed(ACCOUNT_ID, "file-2"))
        assertFalse(service.isAutoAcceptSuppressed("other-account", "file-1"))
    }

    private fun transferOfSize(size: Long) = DataTransfer(
        "file-id",
        ACCOUNT_ID,
        "peer-uri",
        "file.bin",
        false,
        0L,
        size,
        0L
    )

    companion object {
        private const val ACCOUNT_ID = "account-test"
    }
}
