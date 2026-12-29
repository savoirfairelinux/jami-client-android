package cx.ring.account

import android.os.Looper
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.children
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.textfield.TextInputLayout
import cx.ring.R
import cx.ring.settings.AccountFragment
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.TestScheduler
import io.reactivex.rxjava3.subjects.PublishSubject
import io.reactivex.rxjava3.subjects.SingleSubject
import net.jami.account.JamiAccountCreationPresenter
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.services.AccountService
import net.jami.services.AccountService.LookupState
import net.jami.services.AccountService.RegisteredName
import net.jami.services.DaemonService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [28, 34])
class AccountCreationTest {
    @get:Rule
    val hilt = HiltAndroidRule(this)

    @Inject lateinit var accounts: AccountService
    @Inject lateinit var daemon: DaemonService

    private lateinit var controller: ActivityController<HostActivity>
    private val clock = TestScheduler()
    private val activity: HostActivity get() = controller.get()

    @Before
    fun setUp() {
        hilt.inject()
        RxJavaPlugins.setComputationSchedulerHandler { clock }
        `when`(accounts.findRegistrationByName(anyString(), anyString(), anyString())).thenAnswer { invocation ->
            val query = invocation.getArgument<String>(2)
            val state = when (query) {
                "ab" -> LookupState.Invalid
                "abc" -> LookupState.Success
                "offline" -> LookupState.NetworkError
                else -> LookupState.NotFound
            }
            Single.just(RegisteredName("", query, query, state = state))
        }
        controller = Robolectric.buildActivity(HostActivity::class.java)
        activity.setTheme(R.style.AppTheme)
        controller.setup()
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        RxJavaPlugins.reset()
        verifyNoInteractions(daemon)
    }

    @Test
    fun shortUsernameShowsError() {
        val view = show(JamiAccountCreationFragment())
        view.findViewById<EditText>(R.id.input_username).setText("ab")
        finishLookup()
        assertUsernameError(view, R.string.invalid_username)
    }

    @Test
    fun takenUsernameShowsError() {
        val view = show(JamiAccountCreationFragment())
        view.findViewById<EditText>(R.id.input_username).setText("abc")
        finishLookup()
        assertUsernameError(view, R.string.username_already_taken)
    }

    @Test
    fun onlyAvailableUsernameEnablesNamedCreation() {
        val view = show(JamiAccountCreationFragment())
        val create = view.findViewById<View>(R.id.create_identity_btn)
        assertFalse(create.isEnabled)
        view.findViewById<EditText>(R.id.input_username).setText("jamitest_available")
        assertFalse(create.isEnabled)
        finishLookup()
        assertTrue(create.isEnabled)
        assertFalse(view.findViewById<TextInputLayout>(R.id.input_username_txt_box).isErrorEnabled)
        assertTrue(view.findViewById<View>(R.id.username_helper).isShown)
    }

    @Test
    fun lookupFailureShowsError() {
        val view = show(JamiAccountCreationFragment())
        view.findViewById<EditText>(R.id.input_username).setText("offline")
        finishLookup()
        assertUsernameError(view, R.string.unknown_error)
    }

    @Test
    fun encryptionGatesBothActionsUntilPasswordsMatch() {
        val view = show(JamiAccountCreationFragment())
        val create = view.findViewById<View>(R.id.create_identity_btn)
        val anonymous = view.findViewById<View>(R.id.anonymous_identity_btn)
        view.findViewById<EditText>(R.id.input_username).setText("jamitest_available")
        finishLookup()
        view.findViewById<CompoundButton>(R.id.encrypt_identity_switch).isChecked = true
        view.findViewById<EditText>(R.id.password).setText("password")
        val confirm = view.findViewById<EditText>(R.id.password_confirm)
        confirm.setText("mismatch")
        assertFalse(create.isEnabled)
        assertFalse(anonymous.isEnabled)
        confirm.setText("password")
        assertTrue(create.isEnabled)
        assertTrue(anonymous.isEnabled)
    }

    @Test
    fun anonymousIdentityIsCreatedBeforeProfileCanBeSaved() {
        val pending = stubAccountCreation()
        val account = newIdentity().apply {
            setRegistrationState(AccountConfig.RegistrationState.ERROR_NETWORK)
        }
        withWizard { wizard ->
            wizard.findViewById<EditText>(R.id.input_username).setText("abc")
            finishLookup()
            wizard.findViewById<View>(R.id.anonymous_identity_btn).performClick()
            assertNull(wizard.findViewById<View>(R.id.display_name))

            pending.onNext(account)
            shadowOf(Looper.getMainLooper()).idle()

            assertNull(wizard.findViewById<View>(R.id.input_username))
            assertNotNull(wizard.findViewById<View>(R.id.display_name))
            assertNull(wizard.findViewById<TextInputLayout>(R.id.display_name_box).placeholderText)

            wizard.findViewById<EditText>(R.id.display_name).setText("Bonjour")
            wizard.findViewById<View>(R.id.finish_identity_btn).performClick()
            clock.triggerActions()
            shadowOf(Looper.getMainLooper()).idle()
            verify(accounts).updateProfile(account.accountId, "Bonjour", "", "")
            assertFalse(ShadowDialog.getLatestDialog().isShowing)
        }
    }

    @Test
    fun failedRegistrationContinuesToProfileWithoutCreatingAnotherIdentity() {
        val pending = stubAccountCreation()
        val account = newIdentity()
        val registration = SingleSubject.create<Boolean>()
        val username = "jamitest_available"
        `when`(accounts.registerNameWithResult(account, username, "")).thenReturn(registration)
        withWizard { wizard ->
            wizard.findViewById<EditText>(R.id.input_username).setText(username)
            finishLookup()
            wizard.findViewById<View>(R.id.create_identity_btn).performClick()
            pending.onNext(account)
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(wizard.findViewById<View>(R.id.display_name))

            registration.onSuccess(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(wizard.getString(R.string.identity_username_registration_failed),
                wizard.findViewById<TextView>(R.id.identity_subtitle).text)
            val continueButton = wizard.findViewById<TextView>(R.id.create_identity_btn)
            assertEquals(wizard.getString(R.string.identity_continue_without_username), continueButton.text)
            continueButton.performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertNotNull(wizard.findViewById<View>(R.id.display_name))
            assertNull(wizard.findViewById<TextInputLayout>(R.id.display_name_box).placeholderText)
            verify(accounts).addAccount(anyMap())
        }
    }

    @Test
    fun editingAvailableUsernameInvalidatesItBeforeLookup() {
        val view = show(JamiAccountCreationFragment())
        val input = view.findViewById<EditText>(R.id.input_username)
        val create = view.findViewById<View>(R.id.create_identity_btn)
        for (edited in listOf("jamitest_available_edited", "")) {
            input.setText("jamitest_available")
            finishLookup()
            input.setText(edited)
            assertFalse(create.isEnabled)
        }
    }

    @Test
    fun shortPasswordShowsErrorAndPreventsSubmission() {
        val dialog = passwordDialog { _, _ -> fail("Short password was accepted") }
        dialog.findViewById<EditText>(R.id.new_password_txt)!!.setText("test")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(activity.getString(R.string.error_password_char_count),
            dialog.findViewById<TextInputLayout>(R.id.new_password_txt_box)!!.error.toString())
    }

    @Test
    fun mismatchedPasswordShowsErrorAndPreventsSubmission() {
        val dialog = passwordDialog { _, _ -> fail("Mismatched passwords were accepted") }
        dialog.findViewById<EditText>(R.id.new_password_txt)!!.setText("123456")
        dialog.findViewById<EditText>(R.id.new_password_repeat_txt)!!.setText("12345")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(activity.getString(R.string.error_passwords_not_equals),
            dialog.findViewById<TextInputLayout>(R.id.new_password_repeat_txt_box)!!.error.toString())
    }

    @Test
    fun matchingPasswordIsSubmitted() {
        val passwords = mutableListOf<String>()
        val dialog = passwordDialog { _, password -> passwords.add(password) }
        dialog.findViewById<EditText>(R.id.new_password_txt)!!.setText("123456")
        dialog.findViewById<EditText>(R.id.new_password_repeat_txt)!!.setText("123456")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(listOf("123456"), passwords)
    }

    @Test
    fun leavingWelcomeDismissesItsChoiceSheet() {
        val view = show(HomeAccountCreationFragment())
        view.findViewById<View>(R.id.existing_account_btn).performClick()
        val sheet = ShadowDialog.getLatestDialog()
        assertTrue(sheet.isShowing)
        show(JamiAccountCreationFragment())
        assertFalse(sheet.isShowing)
    }

    @Test
    fun sipSettingsOfferToDeleteAnAccount() {
        assertDeleteWording(
            AccountConfig.ACCOUNT_TYPE_SIP,
            R.string.pref_delete_account_title,
            R.string.pref_delete_account_summary,
            R.string.account_delete_dialog_title
        )
    }

    @Test
    fun jamiSettingsOfferToDeleteAnIdentity() {
        assertDeleteWording(
            AccountConfig.ACCOUNT_TYPE_JAMI,
            R.string.identity_delete,
            R.string.identity_delete_summary,
            R.string.identity_delete_dialog_title
        )
    }

    private fun assertDeleteWording(type: String, rowTitle: Int, rowSummary: Int, dialogTitle: Int) {
        val account = Account(
            "settings-account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to type),
            emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        `when`(accounts.getObservableAccount(account.accountId)).thenReturn(Observable.just(account))
        val view = show(AccountFragment.newInstance(account.accountId))
        val row = view.findViewById<ViewGroup>(R.id.settings_delete_account)
        assertEquals(
            listOf(activity.getString(rowTitle), activity.getString(rowSummary)),
            row.children.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        )
        row.performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(activity.getString(dialogTitle), dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text.toString())
        dialog.dismiss()
    }

    @Test
    fun registrationDialogRejectsShortUsername() {
        val dialog = registrationDialog()
        dialog.findViewById<EditText>(R.id.input_username)!!.setText("ab")
        finishLookup()
        assertEquals(activity.getString(R.string.invalid_username),
            dialog.findViewById<TextInputLayout>(R.id.input_username_txt_box)!!.error.toString())
    }

    @Test
    fun registrationDialogRejectsTakenUsername() {
        val dialog = registrationDialog()
        dialog.findViewById<EditText>(R.id.input_username)!!.setText("abc")
        finishLookup()
        assertEquals(activity.getString(R.string.username_already_taken),
            dialog.findViewById<TextInputLayout>(R.id.input_username_txt_box)!!.error.toString())
    }

    @Test
    fun registrationDialogSubmitsAvailableUsername() {
        val names = mutableListOf<String>()
        val dialog = registrationDialog { names.add(it) }
        dialog.findViewById<EditText>(R.id.input_username)!!.setText("jamitest_available")
        finishLookup()
        assertNull(dialog.findViewById<TextInputLayout>(R.id.input_username_txt_box)!!.error)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals(listOf("jamitest_available"), names)
    }

    private fun passwordDialog(listener: ChangePasswordDialog.PasswordChangedListener): AlertDialog {
        val dialog = ChangePasswordDialog().apply {
            arguments = Bundle().apply {
                putBoolean(AccountEditionFragment.ACCOUNT_HAS_PASSWORD_KEY, false)
            }
            setListener(listener)
        }
        dialog.showNow(activity.supportFragmentManager, "password")
        shadowOf(Looper.getMainLooper()).idle()
        return dialog.requireDialog() as AlertDialog
    }

    private fun stubAccountCreation(): PublishSubject<Account> {
        val pending = PublishSubject.create<Account>()
        `when`(accounts.getAccountTemplate(AccountConfig.ACCOUNT_TYPE_JAMI)).thenReturn(Single.just(hashMapOf()))
        `when`(accounts.getNewAccountName(anyString())).thenReturn("Jami")
        `when`(accounts.addAccount(anyMap())).thenReturn(pending)
        return pending
    }

    private fun newIdentity() = Account(
        "new-account",
        mapOf(
            ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI,
            ConfigKey.ACCOUNT_USERNAME.key to "1".repeat(40)
        ),
        emptyList(),
        mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
    )

    private fun withWizard(test: (AccountWizardActivity) -> Unit) {
        Robolectric.buildActivity(AccountWizardActivity::class.java).use { wizardController ->
            val wizard = wizardController.get()
            wizard.setTheme(R.style.AppTheme)
            wizardController.setup()
            shadowOf(Looper.getMainLooper()).idle()
            wizard.findViewById<View>(R.id.ring_create_btn).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            ViewModelProvider(wizard)[AccountCreationViewModel::class.java].model.isPush = false
            test(wizard)
        }
    }

    private fun show(fragment: Fragment): View {
        activity.supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment).commitNow()
        shadowOf(Looper.getMainLooper()).idle()
        return fragment.requireView()
    }

    private fun registrationDialog(onRegister: (String) -> Unit = {}): AlertDialog {
        val fragment = RegisterNameDialog().apply {
            setListener(object : RegisterNameDialog.RegisterNameDialogListener {
                override fun onRegisterName(name: String) = onRegister(name)
            })
        }
        fragment.showNow(activity.supportFragmentManager, "register-name")
        shadowOf(Looper.getMainLooper()).idle()
        return fragment.requireDialog() as AlertDialog
    }

    private fun assertUsernameError(view: View, error: Int) {
        assertEquals(activity.getString(error),
            view.findViewById<TextInputLayout>(R.id.input_username_txt_box).error.toString())
        assertFalse(view.findViewById<View>(R.id.username_helper).isShown)
    }

    private fun finishLookup() {
        clock.advanceTimeBy(JamiAccountCreationPresenter.TYPING_DELAY, TimeUnit.MILLISECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @AndroidEntryPoint
    class HostActivity : AppCompatActivity()
}