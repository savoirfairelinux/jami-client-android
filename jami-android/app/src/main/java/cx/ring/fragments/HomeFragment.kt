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
package cx.ring.fragments

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.app.AlertDialog
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.widget.addTextChangedListener
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.recyclerview.widget.RecyclerView
import androidx.transition.AutoTransition
import androidx.transition.ChangeBounds
import androidx.transition.Fade
import androidx.transition.TransitionManager
import androidx.transition.TransitionSet
import com.google.android.material.R as MaterialR
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.AppBarLayout.Behavior.DragCallback
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.motion.MotionUtils
import cx.ring.R
import cx.ring.account.AccountWizardActivity
import cx.ring.adapters.PendingRequestAdapter
import cx.ring.adapters.SmartListAdapter
import cx.ring.client.AccountAdapter
import cx.ring.client.HomeActivity
import cx.ring.client.showCreateContactListDialog
import cx.ring.mvp.BaseSupportFragment
import cx.ring.utils.BitmapUtils
import cx.ring.utils.DeviceUtils
import cx.ring.viewholders.SmartListViewHolder
import cx.ring.views.AvatarDrawable
import cx.ring.views.ConversationFilterChips
import dagger.hilt.android.AndroidEntryPoint
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.subjects.BehaviorSubject
import net.jami.home.HomePresenter
import net.jami.home.HomeView
import net.jami.model.Conversation
import net.jami.services.AccountService
import net.jami.services.ConversationFacade
import net.jami.smartlist.ConversationFilter
import net.jami.smartlist.ConversationItemViewModel
import java.util.concurrent.TimeUnit
import java.text.NumberFormat
import javax.inject.Inject
import com.google.android.material.search.SearchView.TransitionState
import com.google.android.material.shape.MaterialShapeDrawable
import cx.ring.databinding.FragHomeBinding
import cx.ring.utils.ActionHelper.openJamiDonateWebPage
import io.reactivex.rxjava3.disposables.Disposable
import net.jami.model.Uri
import net.jami.services.NotificationService

internal fun beginPendingViewTransition(binding: FragHomeBinding, expanding: Boolean) {
    val root = binding.root
    TransitionManager.endTransitions(root)
    TransitionManager.endTransitions(binding.appBar)
    val context = root.context
    val resize = ChangeBounds().apply {
        duration = MotionUtils.resolveThemeDuration(
            context,
            if (expanding) MaterialR.attr.motionDurationMedium1 else MaterialR.attr.motionDurationShort3,
            if (expanding) 250 else 150
        ).toLong()
    }
    val appear = Fade(Fade.IN).apply {
        duration = MotionUtils.resolveThemeDuration(
            context,
            if (expanding) MaterialR.attr.motionDurationShort3 else MaterialR.attr.motionDurationShort2,
            if (expanding) 150 else 100
        ).toLong()
    }
    val transition = TransitionSet().apply {
        ordering = TransitionSet.ORDERING_SEQUENTIAL
        interpolator = MotionUtils.resolveThemeInterpolator(
            context, MaterialR.attr.motionEasingStandardInterpolator, FastOutSlowInInterpolator()
        )
        // Hide outgoing content before its space is reclaimed by the filters and list.
        addTransition(Fade(Fade.OUT).apply {
            duration = MotionUtils.resolveThemeDuration(context, MaterialR.attr.motionDurationShort1, 50).toLong()
        })
        if (expanding) {
            // Reveal the rows during the expansion's tail instead of pausing on an empty card.
            appear.startDelay = (resize.duration - appear.duration).coerceAtLeast(0L)
            addTransition(TransitionSet().apply {
                ordering = TransitionSet.ORDERING_TOGETHER
                addTransition(resize)
                addTransition(appear)
            })
        } else {
            addTransition(resize)
            addTransition(appear)
        }
        // Keep the shared scene root without capturing conversation rows or search contents.
        listOf(
            binding.appBar,
            binding.appBarContainer,
            binding.searchBar,
            binding.conversationFilterBar.root,
            binding.conversationFilterBar.conversationFilters,
            binding.conversationFilterBar.filterAll,
            binding.conversationFilterBar.filterContacts,
            binding.conversationFilterBar.filterGroups,
            binding.conversationFilterBar.filterFeeds,
            binding.donationCard.donationCard,
            binding.invitationCard.invitationGroup,
            binding.invitationCard.invitationSummary,
            binding.invitationCard.pendingListGroup,
            binding.fragmentContainer,
            binding.newSwarmFab
        ).forEach { addTarget(it) }
    }
    TransitionManager.beginDelayedTransition(root, transition)
}

@AndroidEntryPoint
class HomeFragment : BaseSupportFragment<HomePresenter, HomeView>(), HomeView {

    private var mBinding: FragHomeBinding? = null
    private var mSmartListFragment: SmartListFragment? = null
    private val mDisposable = CompositeDisposable()
    private var searchDisposable: Disposable? = null
    private var pendingIntentDisposable: Disposable? = null
    private var pendingSearchQuery: String? = null
    private var searchAdapter: SmartListAdapter? = null
    private var pendingAdapter: PendingRequestAdapter? = null
    private var pendingRequests = emptyList<Conversation>()
    private var pendingFeeds = false
    private val conversationFilter = BehaviorSubject.createDefault<ConversationFilter>(ConversationFilter.All)
    private var filterChips: ConversationFilterChips? = null
    private var newListDialog: AlertDialog? = null
    private val querySubject = BehaviorSubject.createDefault("")
    private val debouncedQuery = querySubject.debounce { item ->
        if (item.isEmpty()) Observable.empty()
        else Observable.timer(350, TimeUnit.MILLISECONDS)
    }.distinctUntilChanged()

    @Inject
    lateinit var mAccountService: AccountService

    @Inject
    lateinit var mConversationFacade: ConversationFacade

    private val filterBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            // Home stays started behind the conversation pane and settings.
            if (!isVisible || parentFragmentManager.backStackEntryCount > 0 ||
                parentFragmentManager.findFragmentByTag(ConversationFragment.TAG) != null) {
                isEnabled = false
                try {
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                } finally {
                    isEnabled = mBinding != null && conversationFilter.value != ConversationFilter.All
                }
                return
            }
            selectConversationFilter(ConversationFilter.All)
        }
    }

    private val searchBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapseSearchActionView()
        }
    }

    private val conversationBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            collapsePendingView()
        }
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        requireActivity().onBackPressedDispatcher.let {
            it.addCallback(this, filterBackPressedCallback)
            it.addCallback(this, conversationBackPressedCallback)
            it.addCallback(this, searchBackPressedCallback)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(STATE_CONVERSATION_FILTER)?.let { name ->
            val filter = if (name == "ContactList") {
                savedInstanceState.getString(STATE_LIST_FILTER)?.let { ConversationFilter.ContactList(it) }
            } else ConversationFilter.entries.find { it.name == name }
            if (filter != null) conversationFilter.onNext(filter)
            else Log.w(TAG, "Unknown saved conversation filter: $name")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CONVERSATION_FILTER, checkNotNull(conversationFilter.value).name)
        (conversationFilter.value as? ConversationFilter.ContactList)?.let {
            outState.putString(STATE_LIST_FILTER, it.listName)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = FragHomeBinding.inflate(inflater, container, false).apply {

        qrCode.setOnClickListener { goToQRFragment() }
        newSwarm.setOnClickListener { startNewSwarm() }
        newFeed.setOnClickListener { startNewFeed() }

        filterChips = ConversationFilterChips(
            conversationFilterBar.conversationFilters, ::selectConversationFilter, ::createContactList
        ).apply {
            val selected = checkNotNull(conversationFilter.value)
            render(listOfNotNull((selected as? ConversationFilter.ContactList)?.listName), selected, false)
        }

        // SearchBar is composed of:
        // - Account selection (navigation)
        // - Search bar (search for swarms or for new contacts)
        // - Menu (for settings, about jami)
        searchBar.setNavigationOnClickListener { // Account selection
            mDisposable.add(mAccountService.observableAccountList.firstElement().subscribe { accounts ->
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(getString(R.string.account_selection))
                    .setAdapter(
                            AccountAdapter(
                                requireContext(),
                                accounts,
                                mDisposable, mAccountService, mConversationFacade
                            )
                    ) { _, index ->
                        if (index >= accounts.size) // Add account
                            startActivity(Intent(activity, AccountWizardActivity::class.java))
                        else if (mAccountService.currentAccount != accounts[index]) {
                            // Disable account settings menu option when account is loading
                            searchBar.menu.findItem(R.id.menu_account_settings).isEnabled = false
                            mAccountService.currentAccount = accounts[index]
                        }
                    }.show()
            })
        }
        searchView.editText.addTextChangedListener { // Search bar
            querySubject.onNext(it.toString())
        }

        // Inflate Menu and connect it
        searchBar.inflateMenu(R.menu.smartlist_menu)
        searchBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_account_settings -> (activity as? HomeActivity)?.goToAccountSettings()

                R.id.menu_advanced_settings -> (activity as? HomeActivity)?.goToAdvancedSettings()

                R.id.menu_about -> (activity as? HomeActivity)?.goToAbout()

                R.id.menu_donate -> openJamiDonateWebPage(requireContext())
            }
            true
        }

        // Update padding of the list depending on the AppBarLayout height
        appBar.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (fragmentContainer.isVisible) {
                mSmartListFragment?.getRecyclerView()?.setPadding(
                    0,
                    appBar.height - DeviceUtils.getStatusBarHeight(requireContext()),
                    0, 0
                )
            }
        }

        // Make the appBarLayout not going under the status bar.
        appBar.statusBarForeground = MaterialShapeDrawable.createWithElevationOverlay(requireContext())

        // Setup search result list
        searchResult.setHasFixedSize(true)
        searchResult.adapter = SmartListAdapter(null,
                object : SmartListViewHolder.SmartListListeners {
                    override fun onItemClick(item: Conversation) {
                        collapseSearchActionView()
                        (requireActivity() as HomeActivity).startConversation(item.accountId, item.uri)
                    }

                    override fun onItemLongClick(item: Conversation) {}
                },
                mConversationFacade,
                mDisposable
        ).apply { searchAdapter = this }

        searchView.addTransitionListener { _, previousState, newState ->
            // When using the SearchView, we have to :
            // - Manage back press
            // - Manage search results

            if (newState === TransitionState.SHOWN) { // Shown
                // Hide AppBar and SmartList to avoid weird animation
                fragmentContainer.isVisible = false
                appBar.isVisible = false

                searchBackPressedCallback.isEnabled = true
                pendingSearchQuery?.let { query ->
                    pendingSearchQuery = null
                    applySearchQuery(searchView, query)
                }
            } else if (previousState === TransitionState.SHOWN) { // Hiding
                // Make SmartList and appbar visible again
                fragmentContainer.isVisible = true
                appBar.isVisible = true

                searchBackPressedCallback.isEnabled = false
            }

            if (newState === TransitionState.HIDDEN) { // Hidden
                // Hide floating button to avoid weird animation
                newSwarmFab.isVisible = true
                pendingSearchQuery = null

                searchDisposable?.dispose()
                querySubject.onNext("")
                searchAdapter?.update(ConversationFacade.ConversationList())
                searchDisposable = null
            } else if (previousState === TransitionState.HIDDEN) { // Showing
                searchView.toolbar.navigationIcon = AppCompatResources.getDrawable(
                    requireContext(), R.drawable.baseline_arrow_back_24
                )
                newSwarmFab.isVisible = false
                startSearch()
            }
        }

        // Setup floating button.
        newSwarmFab.setOnClickListener { expandSearchActionView() }

        // Setup donation card
        donationCard.donationCard.visibility = View.GONE
        donationCard.donationCard.setOnClickListener {
            openJamiDonateWebPage(requireContext())
        }
        donationCard.donationCardDonateButton.setOnClickListener {
            openJamiDonateWebPage(requireContext())
        }
        donationCard.donationCardNotNowButton.setOnClickListener {
            presenter.setDonationReminderDismissed()
        }

        // Setup invitation card adapter.
        invitationCard.pendingList.adapter = PendingRequestAdapter(mConversationFacade,
                object : SmartListViewHolder.SmartListListeners {
                    override fun onItemClick(item: Conversation) {
                        (requireActivity() as HomeActivity).startConversation(item.accountId, item.uri)
                    }

                    override fun onItemLongClick(item: Conversation) {
                        displayConversationRequestDialog(item)
                    }
                },
                mDisposable
        ).apply { pendingAdapter = this }

        invitationCard.invitationGroup.clipToOutline = true
        invitationCard.invitationSummary.setOnClickListener {
            expandPendingView()
        }

        // Return to search
        invitationCard.pendingToolbar.setNavigationOnClickListener { collapsePendingView() }

        mBinding = this
    }.root

    private fun selectConversationFilter(filter: ConversationFilter) {
        filterBackPressedCallback.isEnabled = filter != ConversationFilter.All
        conversationFilter.onNext(filter)
        filterChips?.select(filter)
        mSmartListFragment?.setConversationFilter(filter)
        mSmartListFragment?.scrollToTop()
    }

    private fun createContactList() {
        val account = mAccountService.currentAccount
        if (account == null || !account.isJami) {
            Log.w(TAG, "Cannot create a contact list without a Jami account")
            Toast.makeText(requireContext(), R.string.generic_error, Toast.LENGTH_SHORT).show()
            return
        }
        newListDialog = showCreateContactListDialog(requireContext()) { listName ->
            ContactPickerFragment.forContactList(
                account.accountId, listName, account.contacts.values.filterNot { it.isBlocked || it.isUser }
            ).show(childFragmentManager, ContactPickerFragment.TAG)
        }
    }

    private fun pendingTitle(isFeed: Boolean): Int =
        if (isFeed) R.string.joinable_feeds else R.string.invitation_card_title

    private fun displayConversationRequestDialog(conversation: Conversation) {
        val request = conversation.request ?: return
        if (request.mode == Conversation.Mode.OneToOne)
            MaterialAlertDialogBuilder(requireContext())
                .setItems(R.array.swarm_request_one_to_one_actions) { _, which ->
                    when (which) {
                        0 -> mConversationFacade.acceptRequest(conversation)
                        1 -> mConversationFacade
                            .discardRequest(conversation.accountId, conversation.uri)
                        2 -> mConversationFacade
                            .blockConversation(conversation.accountId, conversation.uri)
                    }
                }.show()
        else
            MaterialAlertDialogBuilder(requireContext())
                .apply {
                    if (conversation.effectiveMode == Conversation.Mode.Feed) {
                        setTitle(R.string.joinable_feeds)
                        setIcon(R.drawable.ic_feed)
                    }
                }
                .setItems(
                    if (conversation.effectiveMode == Conversation.Mode.Feed) R.array.feed_request_actions
                    else R.array.swarm_request_group_actions
                ) { _, which ->
                    when (which) {
                        0 -> mConversationFacade.acceptRequest(conversation)
                        1 -> mConversationFacade
                            .discardRequest(conversation.accountId, conversation.uri)
                    }
                }.show()
    }

    private fun startSearch() {
        searchDisposable?.dispose()
        searchDisposable = mConversationFacade.getSearchResults(debouncedQuery)
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { searchAdapter?.update(it) }
            .apply { mDisposable.add(this) }
    }

    /**
     * Expand the appBarLayoutBottom to give fixed space between it and fragmentList.
     */
    private fun updateAppBarLayoutBottomPadding(hasInvites: Boolean) {
        mBinding?.appBarContainer?.updatePadding(top = 0, bottom = if (hasInvites)
            resources.getDimensionPixelSize(R.dimen.bottom_sheet_radius) else 0)
        if (hasInvites)
            mSmartListFragment?.scrollToTop()
    }

    private fun expandPendingView() {
        val binding = mBinding ?: return
        if (pendingFeeds) {
            binding.conversationFilterBar.conversationFilters.check(R.id.filter_feeds)
        } else if (conversationFilter.value == ConversationFilter.Feeds || conversationFilter.value is ConversationFilter.ContactList) {
            binding.conversationFilterBar.conversationFilters.check(R.id.filter_all)
        }
        pendingAdapter?.submitList(pendingRequests.toList())
        binding.invitationCard.pendingToolbar.setTitle(pendingTitle(pendingFeeds))

        beginPendingViewTransition(binding, expanding = true)

        // Make the invitation card take all the height.
        binding.appBar.updateLayoutParams {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }

        // Leave room for the category chips above the expanded list.
        binding.invitationCard.invitationGroup.updateLayoutParams<LinearLayout.LayoutParams> {
            height = 0
            weight = 1f
            val margin = resources.getDimensionPixelSize(R.dimen.padding_large)
            setMargins(margin, resources.getDimensionPixelSize(R.dimen.padding_small), margin, margin)
        }

        // Enable invitation pending list scroll (remove side effect with appbar behavior).
        (binding.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior = null

        // Hide everything unneeded.
        binding.donationCard.donationCard.isVisible = false
        binding.searchBar.isVisible = false
        binding.invitationCard.invitationSummary.isVisible = false
        binding.fragmentContainer.isVisible = false
        binding.newSwarmFab.isVisible = false
        binding.conversationFilterBar.filterAll.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterContacts.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterGroups.isVisible = !pendingFeeds
        binding.conversationFilterBar.filterFeeds.isVisible = pendingFeeds
        filterChips?.showListActions(false)

        // Display pending list.
        binding.invitationCard.pendingListGroup.isVisible = true

        // Enable back press.
        conversationBackPressedCallback.isEnabled = true

        val insetsCompat = ViewCompat.getRootWindowInsets(binding.invitationCard.invitationGroup) ?: return
        val insets = insetsCompat.getInsets(WindowInsetsCompat.Type.systemBars())
        binding.appBar.updatePadding(bottom = insets.bottom)
    }

    fun collapsePendingView() {
        val binding = mBinding ?: return

        beginPendingViewTransition(binding, expanding = false)

        binding.appBar.updatePadding(bottom = 0)

        // Make the invitation card wrap content (not take all space available anymore).
        binding.appBar.updateLayoutParams {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }

        binding.invitationCard.invitationGroup.updateLayoutParams<LinearLayout.LayoutParams> {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            weight = 0f
            val margin = resources.getDimensionPixelSize(R.dimen.padding_large)
            setMargins(margin, 0, margin, 0)
        }

        disableAppBarScroll()

        // Show everything needed.
        binding.donationCard.donationCard.isVisible = presenter.donationCardIsVisible
        binding.searchBar.isVisible = true
        binding.invitationCard.invitationSummary.isVisible = true
        binding.newSwarmFab.isVisible = true
        binding.fragmentContainer.isVisible = true
        binding.conversationFilterBar.filterAll.isVisible = true
        binding.conversationFilterBar.filterContacts.isVisible = true
        binding.conversationFilterBar.filterGroups.isVisible = true
        binding.conversationFilterBar.filterFeeds.isVisible = true
        filterChips?.showListActions(true)

        // Hide pending list.
        binding.invitationCard.pendingListGroup.isVisible = false

        // Disable back press.
        conversationBackPressedCallback.isEnabled = false
    }

    // Will hide the floating button when scrolling down and show it when scrolling up.
    private val fabScrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            val canScrollUp = recyclerView.canScrollVertically(-1)
            val isExtended = mBinding!!.newSwarmFab.isExtended
            if (dy > 0 && isExtended) { // Going down
                mBinding!!.newSwarmFab.shrink()
            } else if ((dy < 0 || !canScrollUp) && !isExtended) { // Going up
                mBinding!!.newSwarmFab.extend()
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        filterBackPressedCallback.isEnabled = conversationFilter.value != ConversationFilter.All

        ViewCompat.setOnApplyWindowInsetsListener(mBinding!!.searchView) { v, insets ->
            if (v.paddingTop > 0) {
                // Ensure searchView ignores top insets for proper fullscreen appearance
                v.setPadding(v.paddingLeft, 0, v.paddingRight, v.paddingBottom)
            }
            insets
        }

        val accessibilityManager =
            requireContext().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        adjustLayoutForAccessibility(accessibilityManager.isEnabled )

        accessibilityManager.addAccessibilityStateChangeListener { isEnabled ->
            adjustLayoutForAccessibility(isEnabled)
        }

        mSmartListFragment = mBinding!!.fragmentContainer.getFragment()
        mSmartListFragment?.setConversationFilter(checkNotNull(conversationFilter.value))
        childFragmentManager.setFragmentResultListener(ContactPickerFragment.RESULT_LIST_CONTACTS, viewLifecycleOwner) { _, result ->
            val accountId = checkNotNull(result.getString(ContactPickerFragment.RESULT_ACCOUNT))
            val listName = checkNotNull(result.getString(ContactPickerFragment.RESULT_LIST_NAME))
            val contacts = checkNotNull(result.getStringArrayList(ContactPickerFragment.RESULT_CONTACTS)).map(Uri::fromString)
            mDisposable.add(mAccountService.addContactList(accountId, contacts, listName)
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe({
                    if (mAccountService.currentAccount?.accountId == accountId)
                        selectConversationFilter(ConversationFilter.ContactList(listName))
                }, { error ->
                    Log.e(TAG, "Cannot create contact list", error)
                    Toast.makeText(requireContext(), R.string.contact_lists_save_error, Toast.LENGTH_LONG).show()
                }))
        }

        disableAppBarScroll()

        // Subscribe on fragmentContainer to add scroll listener on the recycler view.
        mSmartListFragment?.viewLifecycleOwnerLiveData?.observe(viewLifecycleOwner) {
            it.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onCreate(owner: LifecycleOwner) {
                    mSmartListFragment?.getRecyclerView()?.addOnScrollListener(fabScrollListener)
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    mSmartListFragment?.getRecyclerView()?.removeOnScrollListener(fabScrollListener)
                }
            })
        }
    }

    override fun onDestroyView() {
        mBinding?.root?.let(TransitionManager::endTransitions)
        super.onDestroyView()
        newListDialog?.dismiss()
        newListDialog = null
        filterChips = null
        mSmartListFragment = null
        pendingAdapter = null
        pendingRequests = emptyList()
        pendingFeeds = false
        pendingSearchQuery = null
        filterBackPressedCallback.isEnabled = false
        conversationBackPressedCallback.isEnabled = false
        searchAdapter = null
        mBinding = null
        mDisposable.clear()
    }

    override fun onStart() {
        super.onStart()
        activity?.intent?.let { handleIntent(it) }

        // Enable account settings menu option when an account is loaded
        mDisposable.add(mAccountService.currentAccountSubject
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe {
                mBinding?.newSwarm?.isVisible = !it.isSip
                mBinding?.newFeed?.isVisible = !it.isSip
                mBinding?.searchBar?.setNavigationContentDescription(
                    if (it.isJami) R.string.identity_choose else R.string.searchbar_navigation_account
                )
                mBinding?.searchBar?.menu?.findItem(R.id.menu_account_settings)?.apply {
                    isEnabled = true
                    setTitle(if (it.isJami) R.string.identity_manage else R.string.menu_item_account_settings)
                }
            }
        )

        mDisposable.add(mAccountService.currentAccountSubject
            .switchMap { account -> account.loaded.andThen(account.contactLists).map { account to it } }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ (account, listNames) ->
                filterChips?.render(listNames, checkNotNull(conversationFilter.value), account.isJami)
            }, { error ->
                Log.e(TAG, "Cannot load contact list filters", error)
                Toast.makeText(requireContext(), R.string.generic_error, Toast.LENGTH_SHORT).show()
            }))

        mDisposable.add(mAccountService
            .currentAccountSubject
            .switchMap { account ->
                Observable.combineLatest(
                    account.getPendingSubject(),
                    conversationFilter.distinctUntilChanged(),
                    account.contactLists
                ) { list, filter, _ ->
                    list.filter {
                        filter.matches(it) &&
                            (filter == ConversationFilter.Feeds || it.effectiveMode != Conversation.Mode.Feed)
                    }
                }
                    .switchMap { requests ->
                        val previews = if (requests.isEmpty()) {
                            Observable.just(emptyList<ConversationItemViewModel>())
                        } else {
                            mConversationFacade.observeConversations(account, requests.take(3), false)
                        }
                        previews.map { Pair(requests, it) }.observeOn(DeviceUtils.uiScheduler)
                    }
            }
            .subscribe { (requests, previews) ->
                setPendingRequests(requests, previews)
            }
        )

        // Subscribe on current account to display avatar on navigation (searchbar)
        mDisposable.add(mAccountService
            .currentAccountSubject
            .switchMap { mAccountService.getObservableAccountProfile(it.accountId) }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { profile ->
                val binding = mBinding ?: return@subscribe
                binding.searchBar.navigationIcon =
                    BitmapUtils.withPadding(
                        AvatarDrawable.build(
                            binding.root.context,
                            profile.first,
                            profile.second,
                            true,
                            profile.first.presenceStatus
                        ),
                        TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_DIP,
                            6f,
                            resources.displayMetrics
                        ).toInt()
                    )
                binding.searchView.toolbar.navigationIcon = AppCompatResources.getDrawable(
                    binding.root.context, R.drawable.baseline_arrow_back_24
                )
            }
        )

        if (mBinding!!.searchView.isShowing)
            startSearch()
    }

    override fun onStop() {
        super.onStop()
        pendingIntentDisposable?.dispose()
        pendingIntentDisposable = null
        mDisposable.clear()
    }

    private fun adjustLayoutForAccessibility(enabled: Boolean) {
        val params = mBinding?.appBarContainer?.layoutParams as? AppBarLayout.LayoutParams ?: return
        val recyclerView = mSmartListFragment?.getRecyclerView() ?: return

        params.scrollFlags = if (enabled) 0 else (
                AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP or
                        AppBarLayout.LayoutParams.SCROLL_FLAG_EXIT_UNTIL_COLLAPSED
                )
        mBinding?.appBarContainer?.layoutParams = params
        recyclerView.clipToPadding = enabled
    }

    private fun setPendingRequests(requests: List<Conversation>, previews: List<ConversationItemViewModel>) {
        val binding = mBinding ?: return
        val isFeed = requests.firstOrNull()?.effectiveMode == Conversation.Mode.Feed
        if (conversationBackPressedCallback.isEnabled && (requests.isEmpty() || pendingFeeds != isFeed)) {
            collapsePendingView()
        }
        pendingRequests = requests
        pendingFeeds = isFeed
        pendingAdapter?.submitList(requests.toList())
        val hasRequests = requests.isNotEmpty()
        binding.invitationCard.apply {
            invitationGroup.isVisible = hasRequests
            invitationReceivedLabel.setText(pendingTitle(isFeed))
            invitationIcon.setImageResource(if (isFeed) R.drawable.ic_feed else R.drawable.new_invitation)
            invitationIcon.imageTintList = if (isFeed) invitationBadge.textColors else null
            invitationBadge.text = NumberFormat.getIntegerInstance().format(requests.size)
            pendingCount.text = invitationBadge.text
            invitationReceivedTxt.text = previews.joinToString(", ") { it.title }
        }
        updateAppBarLayoutBottomPadding(hasRequests)
    }

    fun handleIntent(intent: Intent) {
        if (mBinding == null) return
        when (intent.action) {
            Intent.ACTION_CALL -> {
                expandSearchActionView(intent.dataString.orEmpty())
            }

            Intent.ACTION_DIAL -> {
                expandSearchActionView(intent.dataString.orEmpty())
            }

            Intent.ACTION_SEARCH -> {
                expandSearchActionView(intent.getStringExtra(SearchManager.QUERY).orEmpty())
            }

            NotificationService.NOTIF_TRUST_REQUEST_MULTIPLE -> {
                val accountId = intent.getStringExtra(NotificationService.NOTIF_TRUST_REQUEST_ACCOUNT_ID)
                val targetAccount = if (accountId.isNullOrEmpty()) {
                    mAccountService.currentAccountSubject
                } else {
                    mAccountService.currentAccountSubject.filter { it.accountId == accountId }
                }
                pendingIntentDisposable?.dispose()
                pendingIntentDisposable = targetAccount
                    .switchMap { it.getPendingSubject() }
                    .firstOrError()
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe({ list ->
                        pendingIntentDisposable = null
                        if (intent === activity?.intent) {
                            intent.action = null
                        }
                        val (feeds, invitations) = list.partition { it.effectiveMode == Conversation.Mode.Feed }
                        val isFeed = invitations.isEmpty()
                        mBinding?.conversationFilterBar?.conversationFilters?.check(
                            if (isFeed) R.id.filter_feeds else R.id.filter_all
                        )
                        pendingRequests = if (isFeed) feeds else invitations
                        pendingFeeds = isFeed
                        if (pendingRequests.isNotEmpty()) expandPendingView()
                    }, { error ->
                        pendingIntentDisposable = null
                        Log.e(TAG, "Unable to open pending requests", error)
                    })
                    .also(mDisposable::add)
                return
            }

            else -> return
        }
        if (intent === activity?.intent) {
            intent.action = null
        }
    }

    override fun showDonationReminder(show: Boolean) {
        mBinding?.appBar?.let {
            TransitionManager.beginDelayedTransition(it, AutoTransition())
        }
        mBinding?.donationCard?.donationCard?.isVisible = show
        mBinding?.fragmentContainer?.getFragment<SmartListFragment>()?.scrollToTop()
    }

    private fun goToQRFragment() {
        // Hide keyboard to prevent any glitch.
        val accountUri = mAccountService.currentAccount?.uri ?: return
        (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(requireView().windowToken, 0)

        QRCodeFragment.newInstance(
            QRCodeFragment.MODE_SHARE or QRCodeFragment.MODE_SCAN,
            QRCodeFragment.MODE_SCAN,
            Uri.fromString(accountUri)
        ).show(parentFragmentManager, QRCodeFragment.TAG)

        collapseSearchActionView()
    }

    private fun startNewSwarm() {
        ContactPickerFragment().show(parentFragmentManager, ContactPickerFragment.TAG)
        collapseSearchActionView()
    }

    private fun startNewFeed() {
        val account = mAccountService.currentAccount ?: return
        if (account.isSip || parentFragmentManager.findFragmentByTag(CreateFeedFragment.TAG) != null)
            return
        CreateFeedFragment.newInstance(account.accountId)
            .show(parentFragmentManager, CreateFeedFragment.TAG)
        collapseSearchActionView()
    }

    private fun applySearchQuery(
        searchView: com.google.android.material.search.SearchView,
        query: String,
    ) {
        if (searchView.editText.text?.toString() != query) {
            searchView.setText(query)
        }
        searchView.editText.setSelection(query.length)
        querySubject.onNext(query)
    }

    private fun expandSearchActionView(query: String? = null) {
        val searchView = mBinding?.searchView ?: return
        if (query != null) {
            pendingSearchQuery = query
            applySearchQuery(searchView, query)
        }
        if (searchView.isShowing) {
            if (searchDisposable == null) startSearch()
            pendingSearchQuery = null
        } else {
            searchView.show()
            if (query != null) {
                searchView.post {
                    if (mBinding?.searchView === searchView && pendingSearchQuery == query) {
                        applySearchQuery(searchView, query)
                    }
                }
            }
        }
    }

    fun collapseSearchActionView() {
        mBinding?.searchView?.hide()
    }

    /** Prevent appbar to be collapsed by direct scroll. */
    private fun disableAppBarScroll() {
        (mBinding!!.appBar.layoutParams as CoordinatorLayout.LayoutParams).behavior =
            AppBarLayout.Behavior().apply {
                setDragCallback(object : DragCallback() {
                    override fun canDrag(appBarLayout: AppBarLayout): Boolean = false
                })
            }
    }

    companion object {
        private val TAG = HomeFragment::class.simpleName!!
        private const val STATE_CONVERSATION_FILTER = "conversation_filter"
        private const val STATE_LIST_FILTER = "list_filter"
    }

}