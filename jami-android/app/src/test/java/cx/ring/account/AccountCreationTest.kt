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
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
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
    fun availableUsernameIsAccepted() {
        val view = show(JamiAccountCreationFragment())
        view.findViewById<EditText>(R.id.input_username).setText("jamitest_available")
        finishLookup()
        view.findViewById<View>(R.id.create_identity_btn).performClick()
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
    fun usernameIsRequiredUnlessAnonymous() {
        val view = show(JamiAccountCreationFragment())
        val input = view.findViewById<EditText>(R.id.input_username)
        val create = view.findViewById<View>(R.id.create_identity_btn)
        assertTrue(create.isEnabled)
        view.findViewById<EditText>(R.id.display_name).requestFocus()
        create.performClick()
        assertUsernameError(view, R.string.error_field_required)
        assertTrue(input.isFocused)

        input.setText("a")
        assertFalse(view.findViewById<TextInputLayout>(R.id.input_username_txt_box).isErrorEnabled)
        assertTrue(view.findViewById<View>(R.id.username_helper).isShown)
    }

    @Test
    fun anonymousIdentityHidesAndClearsUsername() {
        val view = show(JamiAccountCreationFragment())
        val input = view.findViewById<EditText>(R.id.input_username)
        val anonymous = view.findViewById<CompoundButton>(R.id.anonymous_identity_switch)
        val subtitle = view.findViewById<TextView>(R.id.identity_subtitle)
        assertFalse(anonymous.isChecked)
        assertEquals(activity.getString(R.string.identity_create_subtitle), subtitle.text.toString())
        input.setText("abc")
        finishLookup()

        anonymous.isChecked = true
        assertEquals("", input.text.toString())
        assertFalse(view.findViewById<View>(R.id.username_section).isShown)
        assertEquals(activity.getString(R.string.identity_create_anonymous_subtitle), subtitle.text.toString())
        view.findViewById<View>(R.id.create_identity_btn).performClick()
        assertFalse(view.findViewById<TextInputLayout>(R.id.input_username_txt_box).isErrorEnabled)

        anonymous.isChecked = false
        assertTrue(view.findViewById<View>(R.id.username_section).isShown)
        assertEquals("", input.text.toString())
        assertEquals(activity.getString(R.string.identity_create_subtitle), subtitle.text.toString())
    }

    @Test
    fun editingAvailableUsernameInvalidatesItBeforeLookup() {
        val view = show(JamiAccountCreationFragment())
        val input = view.findViewById<EditText>(R.id.input_username)
        val create = view.findViewById<View>(R.id.create_identity_btn)
        for ((edited, error) in listOf(
            "jamitest_available_edited" to R.string.looking_for_username_availability,
            "" to R.string.error_field_required
        )) {
            input.setText("jamitest_available")
            finishLookup()
            input.setText(edited)
            create.performClick()
            assertUsernameError(view, error)
            assertTrue(input.isFocused)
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