/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.client

import androidx.core.content.IntentSanitizer
import android.Manifest
import android.app.SearchManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri as AndroidUri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentTransaction
import androidx.fragment.app.commit
import androidx.lifecycle.ViewModelProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cx.ring.BuildConfig
import cx.ring.R
import cx.ring.about.AboutFragment
import cx.ring.account.AccountEditionFragment
import cx.ring.account.AccountWizardActivity
import cx.ring.account.JamiAccountSummaryFragment
import cx.ring.application.JamiApplication
import cx.ring.databinding.ActivityHomeBinding
import cx.ring.fragments.ContactPickerFragment
import cx.ring.fragments.ConversationFragment
import cx.ring.fragments.HomeFragment
import cx.ring.fragments.WelcomeJamiFragment
import cx.ring.service.DRingService
import cx.ring.settings.SettingsFragment
import cx.ring.utils.ContentUri
import cx.ring.utils.ContentUri.isJamiLink
import cx.ring.utils.ContentUri.toJamiLink
import cx.ring.utils.ConversationPath
import cx.ring.utils.DeviceUtils
import cx.ring.utils.ShareIntentHandler
import cx.ring.utils.getUiCustomizationFromConfigJson
import cx.ring.viewmodel.WelcomeJamiViewModel
import cx.ring.views.AvatarDrawable
import cx.ring.views.AvatarFactory.toAdaptiveIcon
import cx.ring.views.twopane.TwoPaneLayout
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.model.Account
import net.jami.model.ConfigKey
import net.jami.model.Contact
import net.jami.model.Conversation
import net.jami.model.Uri
import net.jami.services.AccountService
import net.jami.services.ContactService
import net.jami.services.ConversationFacade
import net.jami.services.NotificationService
import net.jami.smartlist.ConversationItemViewModel
import net.jami.utils.takeFirstWhile
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlin.math.max

@AndroidEntryPoint
class HomeActivity : AppCompatActivity(), ContactPickerFragment.OnContactedPicked {
    private val welcomeJamiViewModel by lazy { ViewModelProvider(this)[WelcomeJamiViewModel::class.java] }
    private var frameContent: Fragment? = null
    private var fConversation: ConversationFragment? = null
    private var fWelcomeJami: WelcomeJamiFragment? = null
    private var mHomeFragment: HomeFragment? = null

    @Inject lateinit
    var mContactService: ContactService

    @Inject lateinit
    var mAccountService: AccountService

    @Inject lateinit
    var mConversationFacade: ConversationFacade

    @Inject lateinit
    var mNotificationService: NotificationService

    @Inject lateinit
    var shareIntentHandler: ShareIntentHandler

    private var mBinding: ActivityHomeBinding? = null
    private var mMigrationDialog: AlertDialog? = null
    private val mDisposable = CompositeDisposable()

    private val conversationBackPressedCallback: OnBackPressedCallback =
        object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (supportFragmentManager.backStackEntryCount == 0) {
                    removeFragment(fConversation)
                    fConversation = null

                    // Hiding the conversation
                    if (mBinding?.panel?.isSlideable == true) { // No space to keep the pane open
                        mBinding?.panel?.closePane()
                    } else showWelcomeFragment()

                    loadHomeFragmentIfMissing()
                    // Next back press doesn't have to be handled by this callback.
                    isEnabled = false
                } else {
                    supportFragmentManager.popBackStack()
                }
            }
        }

    private var localNetworkPermissionPromptShown = false
    private var notifPermissionPromptShown = false
    private var pendingAccountId: String? = null
    private var accountSelectionDisposable: Disposable? = null

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            getSharedPreferences(PREFS_LOCAL_NETWORK_PERM, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_LOCAL_NETWORK_PERM_ASKED, true).apply()
            Log.d(TAG, "ACCESS_LOCAL_NETWORK result: $granted")
            checkPostNotificationsPermission()
        }

    private val postNotificationsPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            getSharedPreferences(PREFS_NOTIF_PERM, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_NOTIF_PERM_ASKED, true).apply()
            Log.d(TAG, "POST_NOTIFICATIONS result: $granted")
        }

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        localNetworkPermissionPromptShown =
            savedInstanceState?.getBoolean(STATE_LOCAL_NETWORK_PROMPT_SHOWN) ?: false
        notifPermissionPromptShown =
            savedInstanceState?.getBoolean(STATE_NOTIF_PROMPT_SHOWN) ?: false

        JamiApplication.instance?.startDaemon(this)

        // Switch to TV if appropriate (could happen with buggy launcher)
        if (DeviceUtils.isTv(this)) {
            Log.d(TAG, "Switch to TV")
            val intent = intent
            intent.setClass(this, cx.ring.tv.main.HomeActivity::class.java)
            finish()
            startActivity(intent)
            return
        }

        mBinding = ActivityHomeBinding.inflate(layoutInflater).also { binding ->
            setContentView(binding.root)
            //supportActionBar?.title = ""
            binding.panel.addPanelListener(object : TwoPaneLayout.PanelListener {
                override fun onPanelOpened(panel: View) {
                    conversationBackPressedCallback.isEnabled = true
                }

                override fun onPanelClosed(panel: View) {
                    conversationBackPressedCallback.isEnabled = false
                    removeFragment(fConversation)
                    removeFragment(fWelcomeJami)
                    fConversation = null
                    fWelcomeJami = null
                }

                override fun onSlideableStateChanged(isSlideable: Boolean) {
                    if (!isSlideable) {
                        loadHomeFragmentIfMissing()
                    }
                }
            })

            val originalPaddingLeft = binding.root.paddingLeft
            val originalPaddingRight = binding.root.paddingRight

            ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
                val navInsets = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
                val cutoutInsets = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                val newPaddingLeft = originalPaddingLeft + maxOf(navInsets.left, cutoutInsets.left)
                val newPaddingRight = originalPaddingRight + maxOf(navInsets.right,
                    cutoutInsets.right)

                if (view.paddingLeft != newPaddingLeft || view.paddingRight != newPaddingRight) {
                    view.setPadding(newPaddingLeft, view.paddingTop,
                        newPaddingRight, view.paddingBottom)
                }
                // Consume only left & right insets from navigation bars & display cutout
                // to prevent layout issues in landscape mode
                insets.inset(maxOf(navInsets.left, cutoutInsets.left), 0,
                    maxOf(navInsets.right, cutoutInsets.right), 0)
            }
        }

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val isHomeFragmentRequired = intent?.action != Intent.ACTION_SEND
                && intent?.action != Intent.ACTION_SEND_MULTIPLE
                && intent?.action != Intent.ACTION_VIEW
        if (isHomeFragmentRequired) {
            loadHomeFragmentIfMissing()
        }

        frameContent = supportFragmentManager.findFragmentById(R.id.frame)
        supportFragmentManager.addOnBackStackChangedListener {
            frameContent = supportFragmentManager.findFragmentById(R.id.frame)
        }
        if (frameContent != null) {
            mBinding!!.frame.isVisible = true
        }

        fConversation = supportFragmentManager
            .findFragmentByTag(ConversationFragment::class.java.simpleName)
                as? ConversationFragment?

        if (fConversation != null) {
            Log.w(TAG, "Restore conversation fragment $fConversation")
            conversationBackPressedCallback.isEnabled = true
            mBinding!!.panel.openPane()
        } else {
            Log.w(TAG, "No conversation Restored")
        }
        onBackPressedDispatcher.addCallback(this, conversationBackPressedCallback)
        savedInstanceState?.getString(STATE_PENDING_ACCOUNT_ID)?.let(::selectAccount)
        if (savedInstanceState == null) {
            handleIntent(intent)
        }
        checkLocalNetworkPermission()
    }

    private fun checkLocalNetworkPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN) {
            checkPostNotificationsPermission()
            return
        }
        if (localNetworkPermissionPromptShown) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            checkPostNotificationsPermission()
            return
        }

        val prefs = getSharedPreferences(PREFS_LOCAL_NETWORK_PERM, Context.MODE_PRIVATE)
        val askedOnce = prefs.getBoolean(PREF_LOCAL_NETWORK_PERM_ASKED, false)
        val showRationale = ActivityCompat.shouldShowRequestPermissionRationale(
            this, Manifest.permission.ACCESS_LOCAL_NETWORK
        )

        when {
            !askedOnce && !showRationale -> {
                localNetworkPermissionPromptShown = true
                localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
            showRationale -> {
                localNetworkPermissionPromptShown = true
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.permission_dialog_local_network_title)
                    .setMessage(R.string.permission_dialog_local_network_message)
                    .setNegativeButton(R.string.permission_dialog_later) { _, _ ->
                        checkPostNotificationsPermission()
                    }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                    }
                    .show()
            }
            else -> {
                localNetworkPermissionPromptShown = true
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.permission_dialog_local_network_title)
                    .setMessage(R.string.permission_dialog_local_network_blocked_message)
                    .setNegativeButton(R.string.permission_dialog_later) { _, _ ->
                        checkPostNotificationsPermission()
                    }
                    .setPositiveButton(R.string.permission_dialog_open_settings) { _, _ ->
                        try {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(AndroidUri.fromParts("package", packageName, null)))
                        } catch (e: Exception) {
                            Log.w(TAG, "Cannot open app settings", e)
                        }
                    }
                    .show()
            }
        }
    }

    private fun checkPostNotificationsPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notifPermissionPromptShown) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return

        val prefs: SharedPreferences = getSharedPreferences(PREFS_NOTIF_PERM, Context.MODE_PRIVATE)
        val askedOnce = prefs.getBoolean(PREF_NOTIF_PERM_ASKED, false)
        val showRationale = ActivityCompat.shouldShowRequestPermissionRationale(
            this, Manifest.permission.POST_NOTIFICATIONS
        )

        when {
            !askedOnce && !showRationale -> {
                notifPermissionPromptShown = true
                postNotificationsPermissionLauncher
                    .launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            showRationale -> {
                notifPermissionPromptShown = true
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.permission_dialog_post_notifications_title)
                    .setMessage(R.string.permission_dialog_post_notifications_message)
                    .setNegativeButton(R.string.permission_dialog_later, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        postNotificationsPermissionLauncher
                            .launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    .show()
            }
            else -> {
                notifPermissionPromptShown = true
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.permission_dialog_post_notifications_title)
                    .setMessage(R.string.permission_dialog_post_notifications_blocked_message)
                    .setNegativeButton(R.string.permission_dialog_later, null)
                    .setPositiveButton(R.string.permission_dialog_open_settings) { _, _ ->
                        try {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(AndroidUri.fromParts("package", packageName, null)))
                        } catch (e: Exception) {
                            Log.w(TAG, "Cannot open app settings", e)
                        }
                    }
                    .show()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LOCAL_NETWORK_PROMPT_SHOWN, localNetworkPermissionPromptShown)
        outState.putBoolean(STATE_NOTIF_PROMPT_SHOWN, notifPermissionPromptShown)
        outState.putString(STATE_PENDING_ACCOUNT_ID, pendingAccountId)
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")
        super.onDestroy()
        mMigrationDialog?.apply {
            if (isShowing) dismiss()
            mMigrationDialog = null
        }
        accountSelectionDisposable?.dispose()
        accountSelectionDisposable = null
        frameContent = null
        mHomeFragment = null
        mDisposable.dispose()
        mBinding = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        mBinding!!.panel.doOnNextLayout {
            it as TwoPaneLayout

            if (it.isSlideable) {
                if (fConversation == null) {
                    it.closePane()
                    return@doOnNextLayout
                }
                it.openPane() // Force the pane to be open to show the conversation
            } else {
                if (fConversation == null) {
                    showWelcomeFragment()
                    it.openPane()
                }
            }
        }
    }

    private fun loadHomeFragmentIfMissing() {
        mHomeFragment = supportFragmentManager.findFragmentById(R.id.home_fragment) as? HomeFragment
        if (mHomeFragment == null) {
            mHomeFragment = HomeFragment()
            supportFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.home_fragment, mHomeFragment!!, HomeFragment::class.java.simpleName)
                .commit()
        }
    }

    private fun dispatchToHomeFragment(intent: Intent) {
        val existing = (supportFragmentManager.findFragmentById(R.id.home_fragment) as? HomeFragment)
            ?: mHomeFragment
        if (existing != null && existing.view != null) {
            mHomeFragment = existing
            if (mBinding?.panel?.isSlideable == true) mBinding?.panel?.closePane()
            existing.handleIntent(intent)
            return
        }
        val home = existing ?: HomeFragment()
        mHomeFragment = home
        if (mBinding?.panel?.isSlideable == true) mBinding?.panel?.closePane()
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.home_fragment, home, HomeFragment::class.java.simpleName)
            .runOnCommit { home.handleIntent(intent) }
            .commit()
    }

    private fun shouldKeepConversationForAccount(activeAccountId: String?): Boolean {
        val convAccountId = ConversationPath.fromBundle(fConversation?.arguments)?.accountId ?: return false
        return convAccountId == activeAccountId || (pendingAccountId != null && convAccountId == pendingAccountId)
    }

    private fun selectAccount(accountId: String?) {
        accountSelectionDisposable?.dispose()
        accountSelectionDisposable = null
        if (accountId.isNullOrEmpty() || (pendingAccountId == null && mAccountService.currentAccount?.accountId == accountId)) {
            pendingAccountId = null
            return
        }
        pendingAccountId = accountId
        val account = mAccountService.getAccount(accountId)
        if (account != null) {
            mAccountService.currentAccount = account
            return
        }
        accountSelectionDisposable = mAccountService.getAccountSingle(accountId)
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ loaded ->
                if (mAccountService.currentAccount?.accountId == loaded.accountId) {
                    if (pendingAccountId == accountId) pendingAccountId = null
                } else {
                    mAccountService.currentAccount = loaded
                }
            }, { e ->
                if (pendingAccountId == accountId) {
                    pendingAccountId = null
                    mBinding?.panel?.let { panel ->
                        if (!panel.isSlideable && !shouldKeepConversationForAccount(mAccountService.currentAccount?.accountId)) {
                            showWelcomeFragment()
                        }
                    }
                }
                Log.w(TAG, "Unable to select account $accountId", e)
            })
    }

    private fun handleIntent(intent: Intent) {
        Log.d(TAG, "handleIntent: $intent")
        when (intent.action) {

            NotificationService.NOTIF_TRUST_REQUEST_MULTIPLE -> {
                selectAccount(intent.getStringExtra(NotificationService.NOTIF_TRUST_REQUEST_ACCOUNT_ID))
                dispatchToHomeFragment(intent)
            }

            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val safeIntent = ContentUri.sanitizeShareIntent(this, intent)
                val path = ConversationPath.fromBundle(safeIntent.extras)
                if (path != null) {
                    selectAccount(path.accountId)
                    startConversation(path, shareIntent = safeIntent)
                } else {
                    safeIntent.setClass(applicationContext, ShareActivity::class.java)
                    startActivity(safeIntent)
                }
            }

            Intent.ACTION_VIEW, DRingService.ACTION_CONV_ACCEPT -> {
                val intentUri = intent.data
                if (intentUri.isJamiLink()) {
                    dispatchToHomeFragment(Intent(Intent.ACTION_SEARCH).apply {
                        putExtra(SearchManager.QUERY, intentUri.toJamiLink())
                    })
                } else {
                    val path = ConversationPath.fromUri(intent.data)
                    if (path != null) {
                        selectAccount(path.accountId)
                        startConversation(
                            path,
                            showMap = intent.action == Intent.ACTION_VIEW &&
                                intent.getBooleanExtra(ConversationFragment.EXTRA_SHOW_MAP, false),
                        )
                    }
                }
            }

            Intent.ACTION_SEARCH -> {
                dispatchToHomeFragment(intent)
            }

            ACTION_SHOW_SHARED_SERVICES -> {
                goToAdvancedSettings(openSharedServices = true)
            }
        }
    }

    private fun showMigrationDialog() {
        if (mMigrationDialog != null) {
            return
        }
        mMigrationDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.account_migration_title_dialog)
            .setMessage(R.string.account_migration_message_dialog)
            .setIcon(R.drawable.baseline_warning_24)
            .setPositiveButton(android.R.string.ok) { _: DialogInterface?, _: Int ->
                goToAccountSettings()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private val iconSize by lazy { max(ShortcutManagerCompat.getIconMaxHeight(this), ShortcutManagerCompat.getIconMaxWidth(this)) }
    private val maxShortcuts by lazy { getMaxShareShortcuts() }

    override fun onStart() {
        Log.d(TAG, "onStart")
        super.onStart()

        mDisposable.add(
            mAccountService.observableAccountList
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { accounts: List<Account> ->
                    if (accounts.isEmpty()) {
                        startActivity(Intent(this, AccountWizardActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                        })
                    }
                    for (account in accounts) {
                        if (account.needsMigration()) {
                            showMigrationDialog()
                            break
                        }
                    }
                })
        mDisposable.add(mAccountService
            .currentAccountSubject
            .switchMap { obj -> obj.getConversationsSubject() }
            .debounce(10, TimeUnit.SECONDS, Schedulers.computation())
            .map { conversations -> conversations.takeFirstWhile(maxShortcuts)
                { it.mode.blockingFirst() != Conversation.Mode.Syncing }
            }
            .switchMapSingle { conversations ->
                if (conversations.isEmpty())
                    Single.just(emptyArray<Any>())
                else
                    Single.zip(conversations.mapTo(ArrayList(conversations.size))
                    { c -> mContactService.getLoadedConversation(c)
                        .observeOn(Schedulers.computation())
                        .map { vm ->
                            Pair(vm, AvatarDrawable.Builder()
                                .withViewModel(vm)
                                .withCircleCrop(false)
                                .build(this)
                                .toAdaptiveIcon(iconSize))
                        }
                    }) { obs -> obs }
            }
            .subscribe(this::setShareShortcuts)
            { e -> Log.e(TAG, "Error generating conversation shortcuts", e) })

        // Subscribe on account to display correct welcome fragment
        mDisposable.add(
            mAccountService.currentAccountSubject
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { account ->
                    // Can be null if the account doesn't have a config
                    val uiCustomization = try {
                        getUiCustomizationFromConfigJson(
                            configurationJson = JSONObject(account.config[ConfigKey.UI_CUSTOMIZATION]),
                            managerUri = account.config[ConfigKey.MANAGER_URI],
                        )
                    } catch (e: org.json.JSONException) {
                        null // If the JSON is invalid, we don't display the customization
                    }

                    welcomeJamiViewModel.init(
                        isJamiAccount = account.isJami,
                        uiCustomization = uiCustomization,
                    )

                    val targetAccountId = pendingAccountId
                    if (targetAccountId != null) {
                        if (account.accountId == targetAccountId) {
                            pendingAccountId = null
                        } else {
                            mAccountService.getAccount(targetAccountId)?.let { target ->
                                mAccountService.currentAccount = target
                            }
                        }
                    }
                    if (!shouldKeepConversationForAccount(account.accountId)) {
                        mBinding!!.panel.doOnNextLayout {
                            it as TwoPaneLayout
                            val activeAccountId = mAccountService.currentAccount?.accountId ?: account.accountId
                            if (!it.isSlideable && !shouldKeepConversationForAccount(activeAccountId)) {
                                showWelcomeFragment()
                            }
                        }
                    }
                }
        )
    }

    override fun onStop() {
        Log.d(TAG, "onStop")
        super.onStop()
        mDisposable.clear()
    }

    /**
     * Remove the fragment from the activity.
     * @param fragment the fragment to remove, can be null
     */
    private fun removeFragment(fragment: Fragment?) {
        fragment?.let {
            supportFragmentManager.beginTransaction()
                .remove(it)
                .commit()
        }
    }

    fun showWelcomeFragment() {
        val welcomeJamiFragment = WelcomeJamiFragment()
        supportFragmentManager.commit {
            setReorderingAllowed(true)
            replace(R.id.conversation, welcomeJamiFragment, welcomeJamiFragment::class.java.simpleName)
        }
        fWelcomeJami = welcomeJamiFragment
        fConversation = null
    }

    fun startConversation(conversationId: String) {
        mDisposable.add(mAccountService.currentAccountSubject
            .firstElement()
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { account ->
                startConversation(account.accountId, Uri.fromString(conversationId))
            })
    }

    fun startConversation(accountId: String, conversationId: Uri) {
        startConversation(ConversationPath(accountId, conversationId))
    }

    private fun startConversation(
        path: ConversationPath,
        shareIntent: Intent? = null,
        showMap: Boolean = false,
    ) {
        val existing = fConversation
        if (existing != null && existing.isAdded && ConversationPath.fromBundle(existing.arguments) == path) {
            conversationBackPressedCallback.isEnabled = true
            mBinding?.panel?.openPane()
            if (shareIntent != null) existing.handleShareIntent(shareIntent)
            if (showMap) existing.requestShowMap()
            return
        }
        if (shareIntent != null) {
            shareIntentHandler.handleIntent(path, shareIntent)
        }
        val conversation = ConversationFragment().apply {
            arguments = path.toBundle().apply {
                if (showMap) putBoolean(ConversationFragment.EXTRA_SHOW_MAP, true)
            }
        }
        Log.w(TAG, "startConversation $path old:$fConversation ${supportFragmentManager.backStackEntryCount}")

        // If a conversation is already displayed, we replace it,
        // else we add it
        conversationBackPressedCallback.isEnabled = true
        supportFragmentManager.beginTransaction()
            .replace(R.id.conversation, conversation, ConversationFragment.TAG)
            .setReorderingAllowed(true)
            .commit()
        fConversation = conversation
        mBinding?.panel?.openPane()
    }

    fun goToAdvancedSettings() {
        goToAdvancedSettings(false)
    }

    fun goToAdvancedSettings(openSharedServices: Boolean) {
        (frameContent as? SettingsFragment)?.let {
            if (openSharedServices) it.openSharedServices()
            return
        }
        val fragment = SettingsFragment().apply {
            if (openSharedServices)
                arguments = Bundle().apply { putBoolean(SettingsFragment.ARG_OPEN_SHARED_SERVICES, true) }
        }
        frameContent = fragment
        supportFragmentManager
            .beginTransaction()
            .setReorderingAllowed(true)
            .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
            .replace(R.id.frame, fragment, SettingsFragment.TAG)
            .addToBackStack(SettingsFragment.TAG)
            .commit()
        mBinding!!.frame.isVisible = true
    }

    fun goToAbout() {
        if (frameContent is AboutFragment) {
            return
        }
        val fragment = AboutFragment()
        frameContent = fragment
        mBinding!!.frame.isVisible = true
        supportFragmentManager
            .beginTransaction()
            .setReorderingAllowed(true)
            //.setCustomAnimations(android.R.animator.fade_in, android.R.animator.fade_out, android.R.animator.fade_in, android.R.animator.fade_out)
            .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_OPEN)
            .replace(R.id.frame, fragment, AboutFragment.TAG)
            .addToBackStack(AboutFragment.TAG)
            .commit()
    }

    /** Go to "account settings" parameters. Should be called only if an account is loaded. */
    fun goToAccountSettings() {
        val account = mAccountService.currentAccount
        if (account == null) {
            Log.e(TAG, "No account loaded, cannot open \"Account settings\"")
            return
        }

        if (account.needsMigration()) {
            Log.d(TAG, "launchAccountMigrationActivity: Launch account migration activity")
            val intent = Intent(this, AccountWizardActivity::class.java)
                .setData(
                    android.net.Uri.withAppendedPath(
                        ContentUri.ACCOUNTS_CONTENT_URI, account.accountId
                    )
                )
            startActivityForResult(intent, 1)
        } else {

            if (account.isJami) {   // display JamiAccountSummary

                if (frameContent is JamiAccountSummaryFragment) return

                val fragment = JamiAccountSummaryFragment().apply {
                    arguments = Bundle().apply { putString(AccountEditionFragment.ACCOUNT_ID_KEY, account.accountId) }
                }

                // Place it into the frame
                frameContent = fragment
                supportFragmentManager.beginTransaction()
                        .setReorderingAllowed(true)
                        .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                        .replace(R.id.frame, fragment, JamiAccountSummaryFragment.TAG)
                        .addToBackStack(JamiAccountSummaryFragment.TAG)
                        .commit()

            } else {    //is SIP account --> display SIPView

                // If already on account settings, do nothing
                if (frameContent is AccountEditionFragment) return

                // Create the fragment
                val fragment = AccountEditionFragment()
                fragment.arguments = Bundle().apply {
                    putString(AccountEditionFragment.ACCOUNT_ID_KEY, account.accountId)
                }

                // Place it into the frame
                frameContent = fragment
                supportFragmentManager.beginTransaction()
                        .setReorderingAllowed(true)
                        .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                        .replace(R.id.frame, fragment, AccountEditionFragment.TAG)
                        .addToBackStack(AccountEditionFragment.TAG)
                        .commit()

            }

            mBinding!!.frame.isVisible = true
        }
    }

    private fun getMaxShareShortcuts() =
        ShortcutManagerCompat.getMaxShortcutCountPerActivity(this).takeIf { it > 0 } ?: 4

    private fun setShareShortcuts(conversations: Array<Any>) {
        val shortcutInfoList = conversations.map { c ->
            val conversation = c as Pair<ConversationItemViewModel, IconCompat>
            val title = conversation.first.title
            val path = ConversationPath(conversation.first.accountId, conversation.first.uri)
            val key = path.toKey()
            ShortcutInfoCompat.Builder(this, key)
                .setIsConversation()
                .setShortLabel(title)
                .setPerson(Person.Builder()
                    .setName(title)
                    .setKey(key)
                    .build())
                .setLongLived(true)
                .setIcon(conversation.second)
                .setCategories(setOf(CONVERSATIONS_CATEGORY))
                .setIntent(Intent(Intent.ACTION_SEND, android.net.Uri.EMPTY, this, HomeActivity::class.java)
                        .putExtras(path.toBundle()))
                .build()
        }
        try {
            Log.d(TAG, "Adding shortcuts: " + shortcutInfoList.size)
            ShortcutManagerCompat.removeAllDynamicShortcuts(this)
            ShortcutManagerCompat.addDynamicShortcuts(this, shortcutInfoList)
        } catch (e: Exception) {
            Log.w(TAG, "Error adding shortcuts", e)
        }
    }

    override fun onContactPicked(accountId: String, contacts: Set<Contact>) {
        mDisposable.add(mConversationFacade.createConversation(accountId, contacts)
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ conversation: Conversation ->
                startConversation(conversation.accountId, conversation.uri)
            }, { e ->
                // Without a handler here, a failed creation takes the application down with it.
                Log.e(TAG, "Error creating conversation", e)
                Toast.makeText(this, R.string.conversation_creation_error, Toast.LENGTH_SHORT).show()
            }))
    }

    companion object {
        val TAG: String = HomeActivity::class.simpleName!!
        const val REQUEST_CODE_CALL = 3
        const val REQUEST_CODE_CONVERSATION = 4
        const val REQUEST_PERMISSION_CAMERA = 113
        const val REQUEST_PERMISSION_READ_STORAGE = 114
        const val ACTION_SHOW_SHARED_SERVICES = "cx.ring.action.SHOW_SHARED_SERVICES"
        private const val STATE_PENDING_ACCOUNT_ID = "pending_account_id"
        private const val PREFS_LOCAL_NETWORK_PERM = "local_network_permission"
        private const val PREF_LOCAL_NETWORK_PERM_ASKED = "asked_once"
        private const val STATE_LOCAL_NETWORK_PROMPT_SHOWN = "local_network_permission_prompt_shown"
        private const val PREFS_NOTIF_PERM = "notif_permission"
        private const val PREF_NOTIF_PERM_ASKED = "asked_once"
        private const val STATE_NOTIF_PROMPT_SHOWN = "notif_permission_prompt_shown"
        private const val CONVERSATIONS_CATEGORY = "conversations"
        val shareIntentSanitizer = IntentSanitizer.Builder()
            .allowAction(Intent.ACTION_SEND)
            .allowAction(Intent.ACTION_SEND_MULTIPLE)
            .allowFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .allowComponent(ComponentName(BuildConfig.APPLICATION_ID, HomeActivity::class.java.name))
            .allowComponent(ComponentName(BuildConfig.APPLICATION_ID, ShareActivity::class.java.name))
            .allowData { it.scheme == ContentResolver.SCHEME_CONTENT }
            .allowType { true }
            .allowClipDataText()
            .allowClipDataUri { it.scheme == ContentResolver.SCHEME_CONTENT }
            .allowExtra(Intent.EXTRA_TEXT) {
                it is String || (it is ArrayList<*> && it.all { item -> item is String })
            }
            .allowExtra(Intent.EXTRA_TITLE, String::class.java)
            .allowExtra(Intent.EXTRA_SUBJECT, String::class.java)
            .allowExtra(ConversationPath.KEY_ACCOUNT_ID, String::class.java)
            .allowExtra(ConversationPath.KEY_CONVERSATION_URI, String::class.java)
            .allowExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID, String::class.java)
            .allowExtra(Intent.EXTRA_STREAM) {
                (it is android.net.Uri && it.scheme == ContentResolver.SCHEME_CONTENT) ||
                    (it is ArrayList<*> && it.all { item ->
                        item is android.net.Uri && item.scheme == ContentResolver.SCHEME_CONTENT
                    })
            }
            .build()
    }

}