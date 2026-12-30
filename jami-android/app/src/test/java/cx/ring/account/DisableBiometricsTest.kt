package cx.ring.account

import android.app.Application
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import cx.ring.R
import cx.ring.utils.BiometricHelper
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import net.jami.model.Account
import net.jami.services.AccountService
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class DisableBiometricsTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private val fragment = Fragment(android.R.layout.simple_list_item_1)
    private val account = mock(Account::class.java)
    private val accounts = mock(AccountService::class.java)
    private val subscriptions = CompositeDisposable()
    private val activity get() = controller.get()
    private val passwordDialog get() = activity.supportFragmentManager.fragments
        .filterIsInstance<AccountPasswordDialog>().single().requireDialog() as AlertDialog

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        activity.supportFragmentManager.beginTransaction().add(android.R.id.content, fragment).commitNow()
        `when`(account.accountId).thenReturn("account")
        `when`(account.hasPassword()).thenReturn(true)
        // A missing keystore entry exercises the same password fallback as invalidated biometrics.
        BiometricHelper.writeAccountKey(activity, "account", BiometricHelper.BiometricInfo(
            "missing", byteArrayOf(1), byteArrayOf(2)
        ))
    }

    @After
    fun tearDown() {
        subscriptions.dispose()
        controller.pause().stop().destroy()
    }

    @Test
    fun cancellingPasswordKeepsBiometricsEnabled() {
        startRemoval()
        passwordDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertNotNull(BiometricHelper.loadAccountKey(activity, "account"))
        verifyNoInteractions(accounts)
    }

    @Test
    fun incorrectPasswordKeepsBiometricsEnabled() {
        `when`(accounts.getAccountPasswordKey("account", "wrong")).thenReturn(Single.just(byteArrayOf()))
        startRemoval()
        submitPassword("wrong")
        assertNotNull(BiometricHelper.loadAccountKey(activity, "account"))
        verify(accounts).getAccountPasswordKey("account", "wrong")
        verifyNoMoreInteractions(accounts)
    }

    @Test
    fun passwordlessShortcutDoesNotRemoveStoredBiometrics() {
        `when`(account.hasPassword()).thenReturn(false)
        startRemoval()
        assertNotNull(BiometricHelper.loadAccountKey(activity, "account"))
        verifyNoInteractions(accounts)
    }

    @Test
    fun verifiedPasswordRemovesBiometricKeyAndRefreshesAccount() {
        `when`(accounts.getAccountPasswordKey("account", "correct")).thenReturn(Single.just(byteArrayOf(1)))
        startRemoval()
        submitPassword("correct")
        assertNull(BiometricHelper.loadAccountKey(activity, "account"))
        verify(accounts).refreshAccount("account")
    }

    private fun startRemoval() {
        BiometricHelper.disableAccountBiometrics(fragment, account, accounts, subscriptions)
        idle()
    }

    private fun submitPassword(password: String) {
        val dialog = passwordDialog
        dialog.findViewById<EditText>(R.id.password_txt)!!.setText(password)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
