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
package net.jami.services

import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Maybe
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.processors.PublishProcessor
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.BehaviorSubject
import io.reactivex.rxjava3.subjects.PublishSubject
import io.reactivex.rxjava3.subjects.SingleSubject
import io.reactivex.rxjava3.subjects.Subject
import net.jami.daemon.*
import net.jami.model.*
import net.jami.model.Call.Direction
import net.jami.model.interaction.*
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.services.ConversationFacade.SearchResult
import net.jami.utils.Log
import net.jami.utils.SwigNativeConverter
import net.jami.utils.TimestampUtils
import java.io.File
import java.io.UnsupportedEncodingException
import java.net.URLEncoder
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.collections.ArrayList
import kotlin.collections.HashMap

/**
 * This service handles the accounts
 * - Load and manage the accounts stored in the daemon
 * - Keep a local cache of the accounts
 * - handle the callbacks that are send by the daemon
 */
class AccountService(
    private val mExecutor: ScheduledExecutorService,
    private val mHistoryService: HistoryService,
    private val mDeviceRuntimeService: DeviceRuntimeService,
    private val mVCardService: VCardService,
    private val fileTransferInfoProvider: FileTransferInfoProvider = JamiFileTransferInfoProvider
) {
    private val scheduler = Schedulers.from(mExecutor)
    private val conversationCallbacks = ConversationCallbackDispatcher()
    private class ConversationLoad(
        val conversation: Conversation,
        val subject: SingleSubject<Conversation>
    )
    private val conversationLoadingTasks = HashMap<Long, ConversationLoad>()
    private val pendingTransferDestinations = ConcurrentHashMap<Triple<String, String, String>, File>()
    /**
     * @return the current Account from the local cache
     */
    var currentAccount: Account?
        get() = mAccountList.getOrNull(0)
        set(account) {
            // the account order is changed
            // the current Account is now on the top of the list
            val accounts: List<Account> = mAccountList
            if (account == null || accounts.isEmpty() || accounts[0] === account)
                return
            val orderedAccountIdList: MutableList<String> = ArrayList(accounts.size)
            val selectedID = account.accountId
            orderedAccountIdList.add(selectedID)
            for (a in accounts) {
                if (a.accountId == selectedID)
                    continue
                orderedAccountIdList.add(a.accountId)
            }
            setAccountOrder(orderedAccountIdList)
        }

    private var mAccountList: List<Account> = ArrayList()
    private var mHasSipAccount = false
    private var mHasRingAccount = false
    private val accountsSubject = BehaviorSubject.create<List<Account>>()
    private val observableAccounts: Subject<Account> = PublishSubject.create()

    private val activeCallsSubject: Subject<ConversationActiveCalls> =
        PublishSubject.create()
    val activeCallsObservable: Observable<ConversationActiveCalls> =
        activeCallsSubject

    private val authResultSubject: Subject<AuthResult> = PublishSubject.create()
    val authResultObservable: Observable<AuthResult> = authResultSubject

    // This variable should only be used for testing purposes.
    var customNameServer: String? = null

    data class ConversationActiveCalls(
        val accountId: String,
        val conversationUri: Uri,
        val activeCalls: List<Conversation.ActiveCall>
    )

    val currentAccountSubject: Observable<Account> = accountsSubject
        .filter { l -> l.isNotEmpty() }
        .map { l -> l[0] }
        .distinctUntilChanged()

    data class Message(
        val accountId: String,
        val messageId: String?,
        val callId: String?,
        val author: String,
        val messages: Map<String, String>
    )

    class Location(
        val account: String,
        val callId: String?,
        val peer: Uri,
        var date: Long) {
        enum class Type {
            Position, Stop
        }

        lateinit var type: Type
        var latitude = 0.0
        var longitude = 0.0

        override fun toString(): String = "Location{$type $latitude $longitude $date account:$account callId:$callId peer:$peer}"

        companion object {
            /**
             * A location message, as peers send it in an "application/geo" payload,
             * or null if it is not one.
             */
            fun parse(account: String, callId: String?, peer: Uri, json: String,
                      now: Long = System.currentTimeMillis()): Location? {
                val obj = JsonParser.parseString(json).asJsonObject
                val type = obj["type"]?.asString
                // Jami for desktop sends its Stop without a time: date it on reception.
                val date = obj["time"]?.asLong ?: now
                return when {
                    type.equals(Type.Stop.toString(), ignoreCase = true) ->
                        Location(account, callId, peer, date).apply { this.type = Type.Stop }
                    (type == null || type.equals(Type.Position.toString(), ignoreCase = true))
                            && obj.has("lat") && obj.has("long") ->
                        Location(account, callId, peer, date).apply {
                            this.type = Type.Position
                            latitude = obj["lat"].asDouble
                            longitude = obj["long"].asDouble
                        }
                    else -> null
                }
            }
        }
    }

    private val incomingMessageSubject: Subject<Message> = PublishSubject.create()
    private val incomingSwarmMessageSubject: Subject<Interaction> = PublishSubject.create()
    val incomingMessages: Observable<Pair<Account, TextMessage>> = incomingMessageSubject
        .concatMapMaybe { msg -> getAccountSingle(msg.accountId)
          .flatMapMaybe { a: Account ->
            val message = msg.messages[CallService.MIME_TEXT_PLAIN]
            if (a.isSip && message != null) {
                return@flatMapMaybe mHistoryService
                    .incomingMessage(msg.accountId, msg.messageId, msg.author, message)
                    .map { Pair(a, it) }
                    .toMaybe()
            }
            Maybe.empty()
        }}
        .share()
    val locationUpdates: Observable<Location> = incomingMessageSubject
        .flatMapMaybe { msg: Message ->
            try {
                val loc = msg.messages[CallService.MIME_GEOLOCATION] ?: return@flatMapMaybe Maybe.empty<Location>()
                Location.parse(msg.accountId, msg.callId, Uri.fromId(msg.author), loc)
                    ?.let { Maybe.just(it) } ?: Maybe.empty()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to receive geolocation", e)
                Maybe.empty()
            }
        }
        .share()
    private val messageSubject: Subject<Interaction> = PublishSubject.create()
    private val dataTransfersProcessor = PublishProcessor.create<DataTransfer>().toSerialized()
    val dataTransfers: Flowable<DataTransfer>
        get() = dataTransfersProcessor
    private val incomingRequestsSubject: Subject<TrustRequest> = PublishSubject.create()

    enum class LookupState(state: Int) {
        Success(0),
        Invalid(1),
        NotFound(2),
        NetworkError(3);
        companion object {
            fun fromInt(state: Int) = entries[state]
        }
    }
    data class RegisteredName(
        val accountId: String,
        val query: String,
        val name: String,
        val address: String? = null,
        val state: LookupState = LookupState.Success
    )

    data class ConversationSearchResult(val results: List<Interaction>)
    private val conversationSearches: MutableMap<Long, Subject<ConversationSearchResult>> = ConcurrentHashMap()
    private val loadingTasks: MutableMap<Long, SingleSubject<List<Interaction>>> = ConcurrentHashMap()

    class UserSearchResult(val accountId: String, val query: String, val state: Int = 0, val results: List<Contact> = emptyList())

    private val registeredNameSubject: Subject<RegisteredName> = PublishSubject.create()
    private val searchResultSubject: Subject<UserSearchResult> = PublishSubject.create()

    private data class DeviceRevocationResult (
        val accountId: String,
        val deviceId: String,
        val code: Int
    )

    private data class MigrationResult (
        val accountId: String,
        val state: String
    )

    private val mDeviceRevocationSubject: Subject<DeviceRevocationResult> = PublishSubject.create()
    private val mMigrationSubject: Subject<MigrationResult> = PublishSubject.create()
    private val registeredNames: Observable<RegisteredName>
        get() = registeredNameSubject
    private val searchResults: Observable<UserSearchResult>
        get() = searchResultSubject
    val incomingSwarmMessages: Observable<TextMessage>
        get() = incomingSwarmMessageSubject
            .filter { i: Interaction -> i is TextMessage }
            .map { i: Interaction -> i as TextMessage }
    val messageStateChanges: Observable<Interaction>
        get() = messageSubject
    val incomingRequests: Observable<TrustRequest>
        get() = incomingRequestsSubject

    /**
     * @return true if at least one of the loaded accounts is a SIP one
     */
    fun hasSipAccount(): Boolean = mHasSipAccount

    /**
     * @return true if at least one of the loaded accounts is a Jami one
     */
    fun hasJamiAccount(): Boolean = mHasRingAccount

    /**
     * Loads the accounts from the daemon and then builds the local cache (also sends ACCOUNTS_CHANGED event)
     *
     * @param isConnected sets the initial connection state of the accounts
     */
    fun loadAccountsFromDaemon(isConnected: Boolean) {
        refreshAccountsCacheFromDaemon()
        // Called on the daemon executor during bootstrap. Do not enqueue activation behind
        // pushes already waiting for bootstrap to finish.
        setAccountsActiveOnExecutor(isConnected)
    }

    private fun refreshAccountsCacheFromDaemon() {
        val curList: List<Account> = mAccountList
        val toLoad: MutableList<Account> = ArrayList()
        val newAccounts: List<Account> = JamiService.getAccountList().map { id ->
            curList.find { it.accountId == id } ?: Account(id, JamiService.getAccountDetails(id), JamiService.getCredentials(id), JamiService.getVolatileAccountDetails(id)).apply {
                toLoad.add(this)
            }
        }
        mAccountList = newAccounts
        val scheduler = Schedulers.computation()
        toLoad.forEach { account ->
            account.registrationStateObservable
                .filter {
                    it != AccountConfig.RegistrationState.UNLOADED &&
                        it != AccountConfig.RegistrationState.INITIALIZING &&
                        it != AccountConfig.RegistrationState.ERROR_NEED_MIGRATION
                }
                .firstElement()
                .observeOn(scheduler)
                .flatMapCompletable { Completable.fromAction { loadAccount(account) } }
                .subscribe(account.loadedSubject)
        }
        // Cleanup removed accounts
        for (acc in curList) if (!newAccounts.contains(acc)) acc.cleanup()
        accountsSubject.onNext(newAccounts)
    }

    private fun refreshConversationPermissions(conversation: Conversation) {
        conversation.setPermissions(
            JamiService.getConversationPermissions(conversation.accountId, conversation.uri.rawRingId)
        )
    }

    private fun loadAccount(account: Account) {
        if (!account.isJami) {
            return
        }
        Log.w(TAG, "${account.accountId} loading devices")
        account.devices = loadAccountDevices(account.accountId)
        Log.w(TAG, "${account.accountId} loading contacts")
        val contacts = JamiService.getContacts(account.accountId).toNative()
        account.setContacts(contacts)
        Completable.fromAction {
            for (contact in account.contacts.values.toList()) {
                loadContactMetadata(account, contact.uri)
            }
        }.subscribeOn(scheduler).blockingAwait()
        val conversations: List<String> = JamiService.getConversations(account.accountId)
        Log.w(TAG, "${account.accountId} loading ${conversations.size} conversations: ")
        for (conversationId in conversations) {
            try {
                val info: Map<String, String> = JamiService.conversationInfos(account.accountId, conversationId).toNativeFromUtf8()
                //info.forEach { (key, value) -> Log.w(TAG, "conversation info: $key $value") }
                val isSyncing = "true" == info["syncing"]
                val daemonMode = parseConversationMode(
                    account.accountId, conversationId, info["mode"],
                    if (isSyncing) Conversation.Mode.OneToOne else null
                ) ?: continue
                val mode = if (isSyncing) Conversation.Mode.Syncing else daemonMode
                val conversation = account.newSwarm(conversationId, mode)
                if (isSyncing) {
                    conversation.requestMode = daemonMode
                }
                conversation.updateTimestamps(info)
                conversation.setProfile(mVCardService.loadConversationProfile(info))
                refreshConversationPermissions(conversation)
                if (mode == Conversation.Mode.Syncing) {
                    conversation.lastEvent = ContactEvent(TimestampUtils.fromDetails(info, "created"))
                }
                JamiService.getActiveCalls(account.accountId, conversationId)
                    .map { Conversation.ActiveCall(it) }
                    .let { conversation.setActiveCalls(it) }

                val preferences = // Load conversation preferences (color, symbol, etc.)
                    JamiService.getConversationPreferences(account.accountId, conversationId)
                conversation.updatePreferences(preferences)

                conversation.setLastMessageNotified(mHistoryService.getLastMessageNotified(account.accountId, conversation.uri))
                for (member in JamiService.getConversationMembers(account.accountId, conversationId)) {
                    /*for (Map.Entry<String, String> i : member.entrySet()) {
                        Log.w(TAG, "conversation member: " + i.getKey() + " " + i.getValue());
                    }*/
                    val uri = Uri.fromId(member["uri"]!!)
                    val role = MemberRole.fromString(member["role"] ?: "")
                    val lastDisplayed = member["lastDisplayed"]
                    var contact = conversation.findContact(uri)
                    if (contact == null) {
                        contact = account.getContactFromCache(uri)
                        conversation.addContact(contact, role)
                    }
                    if (!lastDisplayed.isNullOrEmpty()) {
                        if (contact.isUser) {
                            conversation.setLastMessageRead(lastDisplayed)
                        } else {
                            conversation.setLastMessageDisplayed(uri.host, lastDisplayed)
                        }
                    }
                }
                if (!conversation.isSyncing() && !conversation.lastElementLoadedSubject.hasValue())
                    conversation.lastElementLoadedSubject.onSuccess(loadMore(conversation, 8).ignoreElement().cache())
                account.conversationStarted(conversation)
            } catch (e: Exception) {
                Log.w(TAG, "Error loading conversation", e)
            }
        }
        Log.w(TAG, "${account.accountId} loading conversation requests")
        for (requestData in JamiService.getConversationRequests(account.accountId).map { it.toNativeFromUtf8() }) {
            try {
                /* for ((key, value) in requestData.entries)
                Log.e(TAG, "Request: $key $value") */
                val from = Uri.fromString(requestData["from"]!!)
                val conversationId = requestData["id"] ?: continue
                val mode = parseConversationMode(
                    account.accountId, conversationId, requestData["mode"], Conversation.Mode.OneToOne
                ) ?: continue
                account.addRequest(TrustRequest(
                    account.accountId,
                    from,
                    requestData["received"]!!.toLong() * 1000L,
                    Uri(Uri.SWARM_SCHEME, conversationId),
                    mVCardService.loadConversationProfile(requestData),
                    mode))
            } catch (e: Exception) {
                Log.w(TAG, "Error loading request", e)
            }
        }
        account.setHistoryLoaded()
    }

    fun getNewAccountName(prefix: String): String {
        val accountList = mAccountList
        var name = String.format(prefix, "").trim { it <= ' ' }
        if (accountList.firstOrNull { it.alias == name } == null) {
            return name
        }
        var num = 1
        do {
            num++
            name = String.format(prefix, num).trim { it <= ' ' }
        } while (accountList.firstOrNull { it.alias == name } != null)
        return name
    }

    /**
     * Adds a new Account in the Daemon (also sends an ACCOUNT_ADDED event)
     * Sets the new account as the current one
     *
     * @param map the account details
     * @return the created Account
     */
    fun addAccount(map: Map<String, String>): Observable<Account> =
        Single.fromCallable {
            JamiService.addAccount(StringMap.toSwig(map)).apply {
            if (isEmpty()) throw RuntimeException("Unable to create account.") }
        }
        .flatMapObservable { accountId ->
            Observable.merge(observableAccountList.mapOptional { Optional.ofNullable(it.firstOrNull { a -> a.accountId == accountId }) },
                observableAccounts.filter { account: Account -> account.accountId == accountId })
        }
        .subscribeOn(scheduler)

    /**
     * @return the Account from the local cache that matches the accountId
     */
    fun getAccount(accountId: String?): Account? =
        if (!accountId.isNullOrEmpty()) mAccountList.find { accountId == it.accountId } else null

    fun getAccountSingle(accountId: String): Single<Account> = accountsSubject
        .firstOrError()
        .map { accounts -> accounts.first { it.accountId == accountId } }

    val observableAccountList: Observable<List<Account>>
        get() = accountsSubject

    fun getObservableAccountUpdates(accountId: String): Observable<Account> =
        observableAccounts.filter { acc -> acc.accountId == accountId }

    fun getObservableAccountProfile(accountId: String): Observable<Pair<Account, Profile>> =
        getObservableAccount(accountId).flatMap { a: Account ->
            mVCardService.loadProfile(a).map { profile -> Pair(a, profile) }
        }

    fun getObservableAccount(accountId: String): Observable<Account> =
        Observable.fromCallable<Account> { getAccount(accountId)!! }
            .concatWith(getObservableAccountUpdates(accountId))

    fun getObservableAccount(account: Account): Observable<Account> =
        Observable.just(account)
            .concatWith(observableAccounts.filter { acc -> acc === account })

    val currentProfileAccountSubject: Observable<Pair<Account, Profile>>
        get() = currentAccountSubject
            .switchMap { a -> getObservableAccount(a) }
            .switchMap { a: Account ->
                mVCardService.loadProfile(a).map { profile -> Pair(a, profile) }
            }

    fun subscribeBuddy(accountID: String, uri: String, flag: Boolean) {
        mExecutor.execute { JamiService.subscribeBuddy(accountID, uri, flag) }
    }

    fun setMessageDisplayed(accountId: String?, conversationUri: Uri, messageId: String) {
        mExecutor.execute { JamiService.setMessageDisplayed(accountId, conversationUri.uri, messageId, 3) }
    }

    fun startConversation(accountId: String, initialMembers: Collection<String>): Single<Conversation> =
        getAccountSingle(accountId).flatMap { account ->
            Log.w(TAG, "startConversation")
            val id = JamiService.startConversation(accountId)
            if (id.isEmpty())
                return@flatMap Single.error(IllegalStateException("Daemon failed to create conversation"))
            // conversationReady was routed for this id before startConversation returned;
            // the route is FIFO, so this runs once conversationReadyNow has registered it.
            conversationCallbacks.submit(accountId, id) {
                val conversation = account.getSwarm(id)
                    ?: throw IllegalStateException("Conversation $id was not registered")
                for (member in initialMembers) {
                    Log.w(TAG, "addConversationMember $member")
                    JamiService.addConversationMember(accountId, id, member)
                    conversation.addContact(account.getContactFromCache(member), MemberRole.INVITED)
                }
                conversation
            }
        }.subscribeOn(scheduler)

    fun startFeedConversation(accountId: String): Single<Conversation> =
        getAccountSingle(accountId).flatMap { account ->
            if (account.isSip)
                return@flatMap Single.error(IllegalArgumentException("Feeds require a Jami account"))
            val id = JamiService.startFeedConversation(accountId)
            if (id.isEmpty())
                return@flatMap Single.error(IllegalStateException("Daemon failed to create Feed"))
            conversationCallbacks.submit(accountId, id) {
                account.getSwarm(id)
                    ?: throw IllegalStateException("Feed $id was not registered")
            }
        }.subscribeOn(scheduler)

    fun removeConversation(accountId: String, conversationUri: Uri): Completable =
        Completable.fromAction { JamiService.removeConversation(accountId, conversationUri.rawRingId) }
            .subscribeOn(scheduler)

    fun loadMore(conversation: Conversation, n: Int = 32): Single<Conversation> {
        synchronized(conversation.loadingLock()) {
            val mode = conversation.mode.blockingFirst()
            if (mode == Conversation.Mode.Syncing || mode == Conversation.Mode.Request) {
                Log.w(TAG, "loadMore: conversation is syncing")
                return Single.just(conversation)
            }
            conversation.loading?.let { return it }
            val ret = SingleSubject.create<Conversation>()
            conversation.loading = ret
            val load = ConversationLoad(conversation, ret)
            Single.fromCallable {
                synchronized(conversationLoadingTasks) {
                    JamiService.loadConversation(conversation.accountId, conversation.uri.rawRingId, "", n.toLong()).also { id ->
                        if (id != 0L)
                            conversationLoadingTasks[id] = load
                    }
                }
            }.subscribeOn(Schedulers.io()).subscribe({ id ->
                if (id == 0L)
                    failConversationLoad(load, IllegalStateException("Conversation is unavailable"))
            }, { error ->
                failConversationLoad(load, error)
            })
            return ret
        }
    }

    private fun failConversationLoad(load: ConversationLoad, error: Throwable) {
        synchronized(load.conversation.loadingLock()) {
            if (load.conversation.loading === load.subject)
                load.conversation.stopLoading()?.onError(error)
        }
    }

    fun loadUntil(conversation: Conversation, from: String = "", until: String = ""): Single<List<Interaction>> {
        val mode = conversation.mode.blockingFirst()
        if (mode == Conversation.Mode.Syncing || mode == Conversation.Mode.Request) {
            Log.w(TAG, "loadUntil: conversation is syncing")
            return Single.just(emptyList())
        }
        return SingleSubject.create<List<Interaction>>().apply {
            loadingTasks[JamiService.loadSwarmUntil(conversation.accountId, conversation.uri.rawRingId, from, until)] = this
        }
    }

    fun searchConversation(
        accountId: String,
        conversationUri: Uri,
        query: String = "",
        author: String = "",
        type: String = "",
        lastId: String = "",
        after: Long = 0,
        before: Long = 0,
        maxResult: Long = 0
    ): Observable<ConversationSearchResult> = PublishSubject.create<ConversationSearchResult>().apply {
        conversationSearches[JamiService.searchConversation(
            accountId, conversationUri.rawRingId, author, lastId, query, type, after, before, maxResult, 0)] = this
    }

    fun messagesFound(id: Long, accountId: String, conversationId: String, messages: List<Map<String, String>>) {
        if (conversationId.isEmpty()) {
            conversationSearches.remove(id)?.onComplete()
        } else if (messages.isNotEmpty()) {
            val account = getAccount(accountId) ?: return
            val conversation = account.getSwarm(conversationId) ?: return
            conversationSearches[id]?.onNext(ConversationSearchResult(messages.map { getInteraction(account, conversation, it) }))
        }
    }

    fun sendConversationMessage(accountId: String, conversationUri: Uri, txt: String, replyTo: String?, flag: Int = 0) {
        val conversation = checkNotNull(getAccount(accountId)?.getByUri(conversationUri)) {
            "Conversation is unavailable: ${conversationUri.uri}"
        }
        when (flag) {
            0 -> conversation.requirePermission(
                if (replyTo.isNullOrEmpty()) Conversation.Permission.Text else Conversation.Permission.TextReply)
            1 -> {
                val target = replyTo?.let(conversation::getMessage)
                if (txt.isEmpty()) conversation.requireMessageDeletion(target)
                else if (target?.type != Interaction.InteractionType.COLLAB_DOC)
                    conversation.requirePermission(Conversation.Permission.Edit)
            }
            2 -> conversation.requirePermission(Conversation.Permission.Reaction)
            else -> throw IllegalArgumentException("Unsupported message flag: $flag")
        }
        mExecutor.execute {
            Log.w(TAG, "sendConversationMessage ${conversationUri.rawRingId} $txt $replyTo $flag")
            JamiService.sendMessage(accountId, conversationUri.rawRingId, txt, replyTo ?: "", flag)
        }
    }

    fun deleteConversationMessage(accountId: String, conversationUri: Uri, messageId: String) {
        sendConversationMessage(accountId, conversationUri, "", messageId, 1)
    }
    fun editConversationMessage(accountId: String, conversationUri: Uri, txt: String, messageId: String) {
        sendConversationMessage(accountId, conversationUri, txt, messageId, 1)
    }
    fun sendConversationReaction(accountId: String, conversationUri: Uri, txt: String, replyTo: String) {
        sendConversationMessage(accountId, conversationUri, txt, replyTo, 2)
    }

    /**
     * Sets the order of the accounts in the Daemon
     *
     * @param accountOrder The ordered list of account ids
     */
    private fun setAccountOrder(accountOrder: List<String>) {
        mExecutor.execute {
            val order = StringBuilder()
            for (accountId in accountOrder) {
                order.append(accountId)
                order.append(File.separator)
            }
            JamiService.setAccountsOrder(order.toString())
        }
    }

    /**
     * Sets the account details in the Daemon
     */
    fun setAccountDetails(accountId: String, map: Map<String, String>) {
        Log.i(TAG, "setAccountDetails() $accountId")
        mExecutor.execute { JamiService.setAccountDetails(accountId, StringMap.toSwig(map)) }
    }

    fun migrateAccount(accountId: String, password: String): Single<String> {
        return mMigrationSubject
            .filter { r: MigrationResult -> r.accountId == accountId }
            .map { r: MigrationResult -> r.state }
            .firstOrError()
            .doOnSubscribe {
                val details = getAccount(accountId)!!.details
                details[ConfigKey.ARCHIVE_PASSWORD.key] = password
                mExecutor.execute { JamiService.setAccountDetails(accountId, StringMap.toSwig(details)) }
            }
            .subscribeOn(scheduler)
    }

    fun setAccountEnabled(accountId: String, active: Boolean) {
        mExecutor.execute { JamiService.sendRegister(accountId, active) }
    }

    /**
     * Sets the activation state of the account in the Daemon
     */
    fun setAccountActive(accountId: String, active: Boolean) {
        // Mark the explicit intent synchronously so a queued background deactivation/restore
        // (which checks this marker, not the asynchronously-updated isActive) cannot undo it.
        if (active) {
            explicitlyDeactivatedAccounts.remove(accountId)
        } else {
            explicitlyDeactivatedAccounts.add(accountId)
            backgroundDeactivatedAccounts.remove(accountId)
        }
        mExecutor.execute { JamiService.setAccountActive(accountId, active) }
    }

    /**
     * Apply a connectivity change without undoing background deactivation.
     * Proxy accounts otherwise stay active even when the network is unavailable.
     */
    fun setAccountsActive(active: Boolean) {
        mExecutor.execute { setAccountsActiveOnExecutor(active) }
    }

    private fun setAccountsActiveOnExecutor(active: Boolean) {
        Log.i(TAG, "setAccountsActive() running… $active")
        // Keep explicit-deactivation markers consistent with bulk transitions.
        if (active) {
            explicitlyDeactivatedAccounts.clear()
        } else {
            for (a in mAccountList)
                if (!a.isDhtProxyEnabled) explicitlyDeactivatedAccounts.add(a.accountId)
        }
        for (account in mAccountList) {
            val usesProxy = account.isDhtProxyEnabled
            if (!usesProxy || account.accountId !in backgroundDeactivatedAccounts)
                JamiService.setAccountActive(account.accountId, active || usesProxy)
        }
    }

    // Account ids deactivated by the background optimization, restored on foreground return
    // or push receipt. In-memory only: the in-process daemon resets every account to active
    // on (re)load, so nothing survives a process kill and persisted ids would only be stale.
    private val backgroundDeactivatedAccounts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Account ids explicitly deactivated via setAccountActive(id, false), set synchronously
    // so it stays authoritative regardless of executor ordering or stale isActive reads.
    private val explicitlyDeactivatedAccounts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Background deactivations enqueued but not yet completed, incremented before enqueue so
    // the restore fast path never skips while a deactivation is in flight.
    private val pendingBackgroundDeactivations = AtomicInteger(0)

    /**
     * Deactivates proxy-enabled accounts for background battery optimization.
     * Only accounts currently active are deactivated and recorded for restoration:
     * the proxy/FCM handles wakeup while they are offline. Accounts deliberately set
     * inactive (or disabled) by the user are not touched, and will not be reactivated
     * by restoreProxyAccountsAfterBackground().
     */
    fun deactivateProxyAccountsForBackground() {
        pendingBackgroundDeactivations.incrementAndGet()
        mExecutor.execute {
            try {
                Log.i(TAG, "deactivateProxyAccountsForBackground() running…")
                for (a in mAccountList) {
                    if (a.isDhtProxyEnabled && a.isEnabled && a.isActive
                        && a.accountId !in explicitlyDeactivatedAccounts
                    ) {
                        // shutdownConnections=true closes P2P connections with a proper TLS
                        // termination while the process still runs, so peers stop retrying
                        // before an OEM freezer resets the sockets. Record only after the
                        // call so a throw leaves no stale restore intent.
                        JamiService.setAccountActive(a.accountId, false, true)
                        backgroundDeactivatedAccounts.add(a.accountId)
                    }
                }
            } finally {
                pendingBackgroundDeactivations.decrementAndGet()
            }
        }
    }

    /**
     * Restores the accounts deactivated by deactivateProxyAccountsForBackground(),
     * on push receipt or foreground return. Only that recorded set is reactivated,
     * preserving any deliberate user-set inactive state on other accounts. Ids are
     * dropped on successful restore and on terminal user configuration changes
     * (account disabled, proxy turned off, removeAccount()); they are kept only
     * while the account is temporarily absent from the list (startup/reload).
     */
    fun restoreProxyAccountsAfterBackground() {
        // Fast path: nothing to restore. Read the recorded set before the pending counter so
        // a deactivation enqueued between the two reads is still caught (counter incremented
        // before enqueue) and its ids are never left unrestored.
        if (backgroundDeactivatedAccounts.isEmpty() && pendingBackgroundDeactivations.get() == 0) return
        mExecutor.execute { restoreProxyAccountsOnExecutor() }
    }

    // Runs on mExecutor only.
    private fun restoreProxyAccountsOnExecutor() {
        Log.i(TAG, "restoreProxyAccountsAfterBackground() running… (${backgroundDeactivatedAccounts.size} accounts)")
        // Snapshot and remove only processed ids, so ids recorded by a concurrent
        // deactivation are never skipped or dropped.
        val accountsToRestore = backgroundDeactivatedAccounts.toList()
        for (id in accountsToRestore) {
            // An explicit deactivation may have marked this id mid-loop: never restore it.
            if (id in explicitlyDeactivatedAccounts) {
                backgroundDeactivatedAccounts.remove(id)
                continue
            }
            val account = mAccountList.firstOrNull { it.accountId == id }
            when {
                // Temporarily absent (startup/reload): keep the id for a later attempt.
                account == null -> Unit
                account.isEnabled && account.isDhtProxyEnabled -> {
                    JamiService.setAccountActive(id, true)
                    backgroundDeactivatedAccounts.remove(id)
                }
                // Disabled or proxy off: a terminal user config change, drop the id.
                else -> backgroundDeactivatedAccounts.remove(id)
            }
        }
    }

    /**
     * Sets the video activation state of all the accounts in the local cache
     */
    fun setAccountsVideoEnabled(isEnabled: Boolean) {
        for (account in mAccountList) {
            account.setDetail(ConfigKey.VIDEO_ENABLED, isEnabled)
        }
    }

    /**
     * @return the default template (account details) for a type of account
     */
    fun getAccountTemplate(accountType: String): Single<HashMap<String, String>> {
        Log.i(TAG, "getAccountTemplate() $accountType")
        return Single.fromCallable {
            JamiService.getAccountTemplate(accountType).toNative()
        }.map { accountDetails ->
            customNameServer?.let { // Use custom name server (only for testing)
                if (it.isNotEmpty()) accountDetails[ConfigKey.RINGNS_HOST.key] = it
            }
            accountDetails
        }.subscribeOn(scheduler)
    }

    /**
     * Removes the account in the Daemon as well as local history
     */
    fun removeAccount(accountId: String) {
        Log.i(TAG, "removeAccount() $accountId")
        pendingTransferDestinations.keys.removeIf { it.first == accountId }
        mExecutor.execute {
            // Terminal case: drop any background-restore intent and explicit marker.
            backgroundDeactivatedAccounts.remove(accountId)
            explicitlyDeactivatedAccounts.remove(accountId)
            JamiService.removeAccount(accountId)
        }
        mHistoryService.clearHistory(accountId).subscribe()
    }

    fun updateProfile(accountId: String, displayName: String, avatarBase64: String, fileType: String) {
        JamiService.updateProfile(accountId, displayName, avatarBase64, fileType, "", if (avatarBase64.isEmpty()) 2 else 1)
    }
    fun updateProfile(accountId: String, displayName: String, avatarPath: File, fileType: String) {
        JamiService.updateProfile(accountId, displayName, avatarPath.absolutePath, fileType, "", 0)
    }
    fun updateProfile(accountId: String, displayName: String) {
        JamiService.updateProfile(accountId, displayName, "", "", "", 0)
    }

    internal fun loadAccountDevices(accountId: String): Map<String, AccountDevice> =
        JamiService.getDeviceList(accountId).associate { details ->
            val device = AccountDevice.fromMap(details.toNativeFromUtf8())
            device.id to device
        }

    /**
     * @return the list of the account's devices from the Daemon
     */
    fun getKnownRingDevices(accountId: String): Map<String, String> {
        Log.i(TAG, "getKnownRingDevices() $accountId")
        return try {
             mExecutor.submit<HashMap<String, String>> {
                JamiService.getKnownRingDevices(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getKnownRingDevices()", e)
            return HashMap()
        }
    }

    /**
     * @param accountId id of the account used with the device
     * @param deviceId  id of the device to revoke
     * @param password  password of the account
     */
    fun revokeDevice(accountId: String, deviceId: String, scheme: String, password: String): Single<Int> =
        mDeviceRevocationSubject
            .filter { r: DeviceRevocationResult -> r.accountId == accountId && r.deviceId == deviceId }
            .firstOrError()
            .map { r: DeviceRevocationResult -> r.code }
            .doOnSubscribe { mExecutor.execute {
                JamiService.revokeDevice(accountId, deviceId, scheme, password)
            }}
            .subscribeOn(Schedulers.io())

    /**
     * @param accountId id of the account used with the device
     * @param newName   new device name
     */
    fun renameDevice(accountId: String, newName: String) {
        val account = getAccount(accountId)
        mExecutor.execute {
            Log.i(TAG, "renameDevice() thread running… $newName")
            val details = JamiService.getAccountDetails(accountId)
            details[ConfigKey.ACCOUNT_DEVICE_NAME.key] = newName
            JamiService.setAccountDetails(accountId, details)
            account?.setDetail(ConfigKey.ACCOUNT_DEVICE_NAME, newName)
            account?.devices = loadAccountDevices(accountId)
        }
    }

    fun exportToFile(accountId: String, absolutePath: String, scheme: String, password: String): Completable =
        Completable.fromAction {
            Log.w(TAG, "exportToFile() $accountId $absolutePath $scheme")
            require(JamiService.exportToFile(accountId, absolutePath, scheme, password)) { "Unable to export archive" }
        }.subscribeOn(scheduler)

    /**
     * @param accountId   id of the account
     * @param oldPassword old account password
     */
    fun setAccountPassword(accountId: String, oldPassword: String, newPassword: String): Completable =
        Completable.fromAction {
            require(JamiService.changeAccountPassword(accountId, oldPassword, newPassword)) { "Unable to change password" }
        }.subscribeOn(scheduler)

    fun getAccountPasswordKey(accountId: String, password: String): Single<ByteArray> =
        Single.fromCallable { JamiService.getPasswordKey(accountId, password).bytes }
            .subscribeOn(Schedulers.computation())

    /**
     * Sets the active codecs list of the account in the Daemon
     */
    fun setActiveCodecList(accountId: String, codecs: List<Long>) {
        mExecutor.execute {
            val list = UintVect()
            list.reserve(codecs.size)
            list.addAll(codecs)
            JamiService.setActiveCodecList(accountId, list)
            observableAccounts.onNext(getAccount(accountId) ?: return@execute)
        }
    }

    /**
     * @return The account's codecs list from the Daemon
     */
    fun getCodecList(accountId: String): Single<List<Codec>> = Single.fromCallable {
        val activePayloads = JamiService.getActiveCodecList(accountId)
        JamiService.getCodecList()
            .map { Codec(it, JamiService.getCodecDetails(accountId, it), activePayloads.contains(it)) }
    }

    fun validateCertificatePath(
        accountID: String,
        certificatePath: String,
        privateKeyPath: String,
        privateKeyPass: String
    ): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "validateCertificatePath() running…")
                JamiService.validateCertificatePath(accountID, certificatePath, privateKeyPath, privateKeyPass, "").toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running validateCertificatePath()", e)
        }
        return null
    }

    fun validateCertificate(accountId: String, certificate: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "validateCertificate() running…")
                JamiService.validateCertificate(accountId, certificate).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running validateCertificate()", e)
        }
        return null
    }

    fun getCertificateDetailsPath(accountId: String, certificatePath: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "getCertificateDetailsPath() running…")
                JamiService.getCertificateDetails(accountId, certificatePath).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCertificateDetailsPath()", e)
        }
        return null
    }

    fun getCertificateDetails(accountId: String, certificateRaw: String): Map<String, String>? {
        try {
            return mExecutor.submit<HashMap<String, String>> {
                Log.i(TAG, "getCertificateDetails() running…")
                JamiService.getCertificateDetails(accountId, certificateRaw).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCertificateDetails()", e)
        }
        return null
    }

    /**
     * @return the supported TLS methods from the Daemon
     */
    val tlsSupportedMethods: List<String>
        get() {
            Log.i(TAG, "getTlsSupportedMethods()")
            return SwigNativeConverter.toJava(JamiService.getSupportedTlsMethod())
        }

    /**
     * @return the account's credentials from the Daemon
     */
    fun getCredentials(accountId: String): List<Map<String, String>>? {
        try {
            return mExecutor.submit<ArrayList<Map<String, String>>> {
                Log.i(TAG, "getCredentials() running…")
                JamiService.getCredentials(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getCredentials()", e)
        }
        return null
    }

    /**
     * Sets the account's credentials in the Daemon
     */
    fun setCredentials(accountId: String, credentials: List<Map<String, String>>) {
        Log.i(TAG, "setCredentials() $accountId")
        mExecutor.execute { JamiService.setCredentials(accountId, SwigNativeConverter.toSwig(credentials)) }
    }

    /**
     * Sets the registration state to true for all the accounts in the Daemon
     */
    fun registerAllAccounts() {
        Log.i(TAG, "registerAllAccounts()")
        mExecutor.execute { registerAllAccounts() }
    }

    /**
     * Registers a new name on the blockchain for the account
     */
    fun registerName(account: Account, name: String, scheme: String, password: String) {
        if (account.registeringUsername) {
            Log.w(TAG, "Already attempting to register username")
            return
        }
        account.registeringUsername = true
        registerName(account.accountId, name, scheme, password)
    }

    /**
     * Register a new name on the blockchain for the account Id
     */
    fun registerName(account: String, name: String, scheme: String, password: String) {
        Log.i(TAG, "registerName()")
        mExecutor.execute { JamiService.registerName(account, name, scheme, password) }
    }
    /* contact requests */
    /**
     * @return all trust requests from the daemon for the account Id
     */
    fun getTrustRequests(accountId: String): List<Map<String, String>>? {
        try {
            return mExecutor.submit<ArrayList<Map<String, String>>> {
                JamiService.getTrustRequests(accountId).toNative()
            }.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error running getTrustRequests()", e)
        }
        return null
    }

    /**
     * Accepts a pending trust request
     */
    fun acceptTrustRequest(accountId: String, from: Uri) {
        Log.i(TAG, "acceptRequest() $accountId $from")
        mExecutor.execute {
            if (from.isSwarm)
                JamiService.acceptConversationRequest(accountId, from.rawRingId)
            else {
                JamiService.acceptTrustRequest(accountId, from.rawRingId)
                /*getAccount(accountId)?.let { account -> account.getRequest(from)?.vCard?.let{ vcard ->
                    VCardUtils.savePeerProfileToDisk(vcard, accountId, from.rawRingId + ".vcf", mDeviceRuntimeService.provideFilesDir())
                }}*/
            }
        }
    }

    /**
     * Refuses and blocks a pending trust request
     */
    fun discardTrustRequest(accountId: String, contactUri: Uri): Boolean =
        if (contactUri.isSwarm)  {
            JamiService.declineConversationRequest(accountId, contactUri.rawRingId)
            true
        } else {
            val account = getAccount(accountId)
            var removed = false
            if (account != null) {
                removed = account.removeRequest(contactUri) != null
                mHistoryService.clearHistory(contactUri.rawRingId, accountId, true).subscribe()
            }
            mExecutor.execute { JamiService.discardTrustRequest(accountId, contactUri.rawRingId) }
            removed
        }

    /**
     * Sends a new trust request
     */
    fun sendTrustRequest(conversation: Conversation, to: Uri, message: Blob = Blob()) {
        Log.i(TAG, "sendTrustRequest() " + conversation.accountId + " " + to)
        mExecutor.execute { JamiService.sendTrustRequest(conversation.accountId, to.rawRingId, message) }
    }

    /**
     * Add a new contact for the account Id on the Daemon
     */
    fun addContact(accountId: String, uri: String) {
        Log.i(TAG, "addContact() $accountId $uri")
        mExecutor.execute { JamiService.addContact(accountId, uri) }
    }

    /**
     * Remove an existing contact for the account Id on the Daemon
     */
    fun removeContact(accountId: String, uri: String, block: Boolean) {
        Log.i(TAG, "removeContact() $accountId $uri block:$block")
        mExecutor.execute { JamiService.removeContact(accountId, uri, block) }
    }

    fun findRegistrationByName(account: String, nameserver: String, name: String): Single<RegisteredName> =
        if (name.isEmpty())
            Single.just(RegisteredName(account, name, name))
        else findRegistration(account, name) {
            JamiService.lookupName(account, nameserver, name)
        }

    private fun findRegistration(account: String, query: String, lookup: () -> Boolean): Single<RegisteredName> =
        Single.create<RegisteredName> { emitter ->
            val result = registeredNames
                .filter { it.accountId == account && it.query == query }
                .firstOrError()
                .subscribe(emitter::onSuccess) { emitter.tryOnError(it) }
            emitter.setDisposable(result)
            if (!emitter.isDisposed && !lookup()) {
                emitter.onSuccess(failedLookup(account, query))
            }
        }.subscribeOn(scheduler)

    private fun failedLookup(account: String, query: String): RegisteredName {
        Log.w(TAG, "Unable to start name lookup for account $account")
        return RegisteredName(account, query, "", state = LookupState.NetworkError)
    }

    fun findRegistrationByAddress(account: String, nameserver: String, address: String): Single<RegisteredName> =
        if (address.isEmpty())
            Single.error(IllegalArgumentException())
        else findRegistration(account, address) {
            JamiService.lookupAddress(account, nameserver, address)
        }

    fun searchUser(account: String, query: String): Single<UserSearchResult> {
        if (query.isEmpty()) {
            return Single.just(UserSearchResult(account, query))
        }
        val encodedUrl: String = try {
            URLEncoder.encode(query, "UTF-8")
        } catch (e: UnsupportedEncodingException) {
            return Single.error(e)
        }
        return searchResults
            .filter { r: UserSearchResult -> account == r.accountId && encodedUrl == r.query }
            .firstOrError()
            .doOnSubscribe {
                mExecutor.execute { JamiService.searchUser(account, encodedUrl) }
            }
            .subscribeOn(scheduler)
    }

    /**
     * Reverse looks up the address in the blockchain to find the name
     */
    fun lookupAddress(account: String, nameserver: String, address: String) {
        //Log.w(TAG, "lookupAddress $address")
        mExecutor.execute {
            if (!JamiService.lookupAddress(account, nameserver, address))
                registeredNameSubject.onNext(failedLookup(account, address))
        }
    }

    fun getConversationByUri(account: Account, conversationUri: Uri): Single<Conversation> =
        if (conversationUri.isHexId || account.isSip) {
            val conversation = account.getByUri(conversationUri)
            if (conversation != null) {
                Single.just(conversation)
            } else {
                Single.error(IllegalArgumentException())
            }
        } else if (conversationUri.isJami) {
            findRegistrationByName(account.accountId, "", conversationUri.uri)
                .map { result ->
                    if (result.state != LookupState.Success) {
                        throw IllegalArgumentException()
                    }
                    account.getByKey(Uri(Uri.DEFAULT_CONTACT_SCHEME, result.address!!))
                }
        } else Single.error(IllegalArgumentException())

    fun getConversationSearchResults(account: Account, query: String): Single<SearchResult> {
        val uri = Uri.fromString(query)
        return if (uri.isEmpty) {
            Single.just(SearchResult.EMPTY_RESULT)
        } else if (account.isSip || uri.isHexId) {
            Single.just(SearchResult(query, listOf(account.getByUri(uri)!!)))
        } else if (account.canSearch() && !query.contains("@")) {
            searchUser(account.accountId, query)
                .map { results -> SearchResult(query, results.results.map { contact -> account.getByUri(contact.conversationUri.blockingFirst())!! }) }
        } else {
            findRegistrationByName(account.accountId, "", query)
                .map { result: RegisteredName ->
                    if (result.state == LookupState.Success)
                        SearchResult(query, listOf(account.getByKey(Uri(Uri.DEFAULT_CONTACT_SCHEME, result.address!!)).apply {
                            contact?.let { c -> synchronized(c) {
                                if (c.username == null)
                                    c.username = Single.just(result.name)
                            }}
                        }))
                    else
                        SearchResult.EMPTY_RESULT
                }
        }
    }

    fun pushNotificationReceived(from: String, data: Map<String, String>) {
        // Log.i(TAG, "pushNotificationReceived() $data");
        mExecutor.execute { JamiService.pushNotificationReceived(from, StringMap.toSwig(data)) }
    }

    fun setPushNotificationToken(pushNotificationToken: String) {
        Log.i(TAG, "setPushNotificationToken()")
        mExecutor.execute { JamiService.setPushNotificationToken(pushNotificationToken) }
    }
    fun setPushNotificationConfig(token: String = "", topic: String = "", platform: String = "") {
        Log.i(TAG, "setPushNotificationConfig() $token $topic $platform")
        mExecutor.execute { JamiService.setPushNotificationConfig(StringMap().apply {
            put("token", token)
            put("topic", topic)
            put("platform", platform)
        }) }
    }

    fun volumeChanged(device: String, value: Int) {
        Log.w(TAG, "volumeChanged $device $value")
    }

    fun accountsChanged() {
        // Accounts have changed in Daemon, we have to update our local cache
        refreshAccountsCacheFromDaemon()
    }

    fun stunStatusFailure(accountId: String) {
        Log.d(TAG, "stun status failure: $accountId")
    }

    fun registrationStateChanged(accountId: String, newState: String, code: Int, detailString: String?) {
        Log.d(TAG, "registrationStateChanged: $accountId, $newState, $code, $detailString")
        val account = getAccount(accountId) ?: return
        val state = AccountConfig.RegistrationState.valueOf(newState)
        val oldState = account.registrationState
        if (oldState == AccountConfig.RegistrationState.INITIALIZING && state != AccountConfig.RegistrationState.INITIALIZING) {
            account.setDetails(JamiService.getAccountDetails(account.accountId).toNative())
            account.setCredentials(JamiService.getCredentials(account.accountId).toNative())
            account.devices = loadAccountDevices(account.accountId)
            // sets the registration state
            account.setVolatileDetails(JamiService.getVolatileAccountDetails(account.accountId).toNative())
        } else {
            account.setRegistrationState(state, code)
        }
        if (oldState != state) {
            observableAccounts.onNext(account)
        }
    }

    fun accountDetailsChanged(accountId: String, details: Map<String, String>) {
        val account = getAccount(accountId) ?: return
        Log.d(TAG, "accountDetailsChanged: $accountId ${details.size}")
        account.setDetails(details)
        observableAccounts.onNext(account)
    }

    fun volatileAccountDetailsChanged(accountId: String, details: Map<String, String>) {
        val account = getAccount(accountId) ?: return
        //Log.d(TAG, "volatileAccountDetailsChanged: " + accountId + " " + details.size());
        account.setVolatileDetails(details)
        observableAccounts.onNext(account)
    }

    fun activeCallsChanged(
        accountId: String,
        conversationId: String,
        activeCalls: List<Map<String, String>>,
    ) {
        val activeCallList = activeCalls.map { Conversation.ActiveCall(it) }
        activeCallsSubject.onNext(
            ConversationActiveCalls(
                accountId,
                Uri(Uri.SWARM_SCHEME, conversationId),
                activeCallList
            )
        )
        getAccount(accountId)?.setActiveCalls(conversationId, activeCallList)
    }

    fun accountProfileReceived(accountId: String, name: String?, photo: String?) {
        val account = getAccount(accountId) ?: return
        mVCardService.saveVCardProfile(accountId, account.uri, name, photo)
            .subscribeOn(Schedulers.io())
            .subscribe({ vcard -> account.loadedProfile = mVCardService.loadVCardProfile(vcard).cache() })
                { e -> Log.e(TAG, "Error saving profile", e) }
    }

    fun profileReceived(accountId: String, peerId: String, vcardPath: String) {
        val account = getAccount(accountId) ?: return
        Log.w(TAG, "profileReceived: $accountId, $peerId, $vcardPath")
        val contact = account.getContactFromCache(peerId)
        val vcard = mVCardService.loadVCard(File(vcardPath))
        if (contact.isUser) {
            account.loadedProfile = vcard
        } else {
            contact.loadedProfile = vcard
        }
    }

    fun incomingAccountMessage(accountId: String, messageId: String?, callId: String?, from: String, messages: Map<String, String>) {
        Log.d(TAG, "incomingAccountMessage ---> accountId: $accountId , messageId: $messageId, from: $from, messages.size: ${messages.size} messages: $messages")
        incomingMessageSubject.onNext(Message(accountId, messageId, callId, from, messages))
    }

    fun accountMessageStatusChanged(
        accountId: String,
        conversationId: String,
        messageId: String,
        contactId: String,
        status: Int,
    ) {
        val account = getAccount(accountId) ?: return
        val interactionStatus = Interaction.InteractionStatus.fromIntTextMessage(status)
        val messageState = Interaction.MessageStates.fromInt(status)

        if (conversationId.isEmpty() && !account.isJami) {
            mHistoryService
                .accountMessageStatusChanged(
                    accountId, messageId, contactId, interactionStatus, messageState
                )
                .blockingSubscribe({ t: TextMessage -> messageSubject.onNext(t) })
                { e: Throwable -> Log.e(TAG, "Error updating message: " + e.localizedMessage) }
        } else {
            account.getSwarm(conversationId)
                ?.updateSwarmInteraction(messageId, Uri.fromId(contactId), messageState)
        }
    }

    fun composingStatusChanged(accountId: String, conversationId: String, contactUri: String, status: Int) {
        Log.d(TAG, "composingStatusChanged: $accountId, $contactUri, $conversationId, $status")
        getAccount(accountId)?.composingStatusChanged(conversationId, Uri.fromId(contactUri), Account.ComposingStatus.fromInt(status))
    }

    fun errorAlert(alert: Int) {
        Log.d(TAG, "errorAlert : $alert")
    }

    fun knownDevicesChanged(accountId: String) {
        getAccount(accountId)?.let { account ->
            account.devices = loadAccountDevices(accountId)
            observableAccounts.onNext(account)
        }
    }

    fun nameRegistrationEnded(accountId: String, state: Int, name: String) {
        Log.d(TAG, "nameRegistrationEnded: $accountId, $state, $name")
        val acc = getAccount(accountId)
        if (acc == null) {
            Log.w(TAG, "Unable to find account for name registration callback")
            return
        }
        acc.registeringUsername = false
        acc.setVolatileDetails(JamiService.getVolatileAccountDetails(acc.accountId).toNative())
        if (state == 0) {
            acc.setDetail(ConfigKey.ACCOUNT_REGISTERED_NAME, name)
        }
        observableAccounts.onNext(acc)
    }

    fun migrationEnded(accountId: String, state: String) {
        Log.d(TAG, "migrationEnded: $accountId, $state")
        mMigrationSubject.onNext(MigrationResult(accountId, state))
    }

    fun deviceRevocationEnded(accountId: String, device: String, state: Int) {
        Log.d(TAG, "deviceRevocationEnded: $accountId, $device, $state")
        if (state == 0) {
            getAccount(accountId)?.let { account ->
                val devices = HashMap(account.devices)
                devices.remove(device)
                account.devices = devices
                observableAccounts.onNext(account)
            }
        }
        mDeviceRevocationSubject.onNext(DeviceRevocationResult(accountId, device, state))
    }

    fun refreshAccount(accountId: String) {
        getAccount(accountId)?.let { observableAccounts.onNext(it) }
    }

    fun setConversationPreferences(accountId: String, conversationId: String, info: Map<String, String>) {
        JamiService.setConversationPreferences(accountId, conversationId, StringMap.toSwig(info))
    }

    /**
     * Daemon interface to get conversation preferences (color, emoji, etc.)
     * @param accountId account id
     * @param conversationId conversation id
     * @return map of preferences
     */
    fun getConversationPreferences(accountId: String, conversationId: String): Map<String, String> {
        return JamiService.getConversationPreferences(accountId, conversationId)
    }

    fun updateConversationInfo(accountId: String, conversationId: String, info: Map<String, String>): Completable =
        Completable.fromAction {
            val conversation = getAccount(accountId)?.getSwarm(conversationId)
            if (conversation == null || conversation.isSwarmGroup())
                requireConversationPermission(accountId, conversationId, Conversation.Permission.UpdateProfile)
            JamiService.updateConversationInfos(accountId, conversationId, StringMap.toSwig(info))
        }.subscribeOn(scheduler)

    fun addConversationMembers(accountId: String, conversationId: String, uris: List<Uri>): Completable =
        Completable.fromAction {
            val conversation = getAccount(accountId)?.getSwarm(conversationId)
            uris.map { uri ->
                if (conversation?.roles?.get(uri.uri) == MemberRole.BLOCKED)
                    Conversation.Permission.BanUnbanMember
                else Conversation.Permission.AddMember
            }.distinct().forEach { requireConversationPermission(accountId, conversationId, it) }
            for (uri in uris)
                JamiService.addConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun removeConversationMember(accountId: String, conversationId: String, uri: Uri): Completable =
        Completable.fromAction {
            requireConversationPermission(accountId, conversationId, Conversation.Permission.BanUnbanMember)
            JamiService.removeConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun unbanConversationMember(accountId: String, conversationId: String, uri: Uri): Completable =
        Completable.fromAction {
            requireConversationPermission(accountId, conversationId, Conversation.Permission.BanUnbanMember)
            JamiService.addConversationMember(accountId, conversationId, uri.rawRingId)
        }.subscribeOn(scheduler)

    fun contactAdded(accountId: String, uri: String, confirmed: Boolean) {
        getAccount(accountId)?.let { account ->
            val details: Map<String, String> = JamiService.getContactDetails(accountId, uri)
            val contact = account.addContact(details)
            loadContactMetadata(account, contact.uri)
            val conversationUri = contact.conversationUri.blockingFirst()
            if (conversationUri.isSwarm) {
                var conversation = account.getByUri(conversationUri)
                if (conversation == null) {
                    conversation = account.newSwarm(conversationUri.rawRingId, Conversation.Mode.Syncing)
                    conversation.addContact(contact, MemberRole.MEMBER)
                }
            }
            //account.addContact(uri, confirmed);
            if (account.isEnabled) lookupAddress(accountId, "", uri)
        }
    }

    private fun loadContactMetadata(account: Account, uri: Uri) {
        val metadata = BlobMap()
        try {
            if (!JamiService.getContactMetadata(account.accountId, uri.rawRingId, metadata)) {
                Log.e(TAG, "Cannot load contact metadata for ${account.accountId}")
                return
            }
            val native = metadata.entries.associate { it.key to it.value.bytes }
            applyContactMetadata(account, uri, native)
        } finally {
            metadata.delete()
        }
    }

    fun contactMetadataChanged(accountId: String, uri: String, metadata: Map<String, ByteArray>) {
        getAccount(accountId)?.let { applyContactMetadata(it, Uri.fromString(uri), metadata) }
    }

    private fun applyContactMetadata(account: Account, uri: Uri, metadata: Map<String, ByteArray>) {
        try {
            account.setContactLists(uri, ContactLists.decode(metadata[ContactLists.METADATA_KEY]))
        } catch (e: JsonParseException) {
            Log.e(TAG, "Invalid contact list metadata", e)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid contact list metadata", e)
        }
    }

    fun setContactLists(accountId: String, uri: Uri, listNames: Collection<String>): Completable =
        Completable.fromAction {
            saveContactLists(checkNotNull(getAccount(accountId)) { "Account is unavailable" }, uri, listNames)
        }.subscribeOn(scheduler)

    private fun saveContactLists(account: Account, uri: Uri, listNames: Collection<String>) {
        require(account.isJami && account.isContact(uri)) { "Contact lists require an existing Jami contact" }
        val normalized = ContactLists.normalize(listNames)
        val encoded = ContactLists.encode(normalized)
        val updates = BlobMap()
        try {
            updates[ContactLists.METADATA_KEY] = Blob().apply { bytes = encoded }
            check(JamiService.setContactMetadata(account.accountId, uri.rawRingId, updates)) {
                "Cannot save contact lists"
            }
            account.setContactLists(uri, normalized)
        } finally {
            updates.delete()
        }
    }

    fun addContactList(accountId: String, uris: Collection<Uri>, listName: String): Completable =
        Completable.fromAction {
            val account = checkNotNull(getAccount(accountId)) { "Account is unavailable" }
            val name = requireNotNull(ContactLists.normalize(listOf(listName)).singleOrNull()) { "A contact list name is required" }
            require(account.isJami && uris.isNotEmpty() && uris.all(account::isContact)) {
                "Contact lists require existing Jami contacts"
            }
            val updates = uris.distinct().map { uri ->
                val listNames = account.getContactFromCache(uri).contactLists + name
                ContactLists.encode(listNames)
                uri to listNames
            }
            updates.forEach { (uri, listNames) -> saveContactLists(account, uri, listNames) }
        }.subscribeOn(scheduler)

    fun contactRemoved(accountId: String, uri: String, blocked: Boolean) {
        Log.d(TAG, "Contact removed: $uri User is blocked: $blocked")
        getAccount(accountId)?.let { account ->
            account.getContactFromCache(Uri.fromId(uri))
                .updateDates(JamiService.getContactDetails(accountId, uri))
            mHistoryService.clearHistory(uri, accountId, true).subscribe()
            account.removeContact(uri, blocked)
        }
    }

    fun registeredNameFound(accountId: String, query: String, state: Int, address: String, name: String) {
        try {
            registeredNameSubject.onNext(RegisteredName(accountId, query, name, address, LookupState.fromInt(state)))
        } catch (e: Exception) {
            Log.w(TAG, "registeredNameFound exception", e)
        }
    }

    fun userSearchEnded(accountId: String, state: Int, query: String, results: List<Map<String, String>>) {
        val account = getAccount(accountId) ?: return
        val r = UserSearchResult(accountId, query, state, results.map { m ->
            val uri = m["id"]!!
            account.getContactFromCache(uri).apply {
                synchronized(this) {
                    m["username"]?.let { name ->
                        if (this.username == null)
                            this.username = Single.just(name)
                    }
                    loadedProfile = Single.fromCallable {
                        val firstName = m["firstName"]
                        val lastName = m["lastName"]
                        val profilePicture = m["profilePicture"]
                        Profile("$firstName $lastName", mVCardService.base64ToBitmap(profilePicture))
                    }.cache()
                }
            }
        })
        searchResultSubject.onNext(r)
    }

    /**
     * Retrieves the Interaction object from the given account, conversation, and message data.
     *
     * @param account      The account associated with the interaction.
     * @param conversation The conversation in which the interaction occurred.
     * @param message      The message data containing information about the interaction.
     * @return The Interaction object representing the interaction.
     */
    private fun getInteraction(
        account: Account, conversation: Conversation, message: Map<String, String>
    ): Interaction {
        val id = message["id"]!!
        val type = message["type"]!!
        val author = message["author"]!!
        val parent = message["linearizedParent"]
        val authorUri = Uri.fromId(author)
        val timestamp = message["timestamp"]!!.toLong() * 1000
        val replyTo = message["reply-to"]
        val reactTo = message["react-to"]
        val edit = message["edit"]
        val contact = conversation.findContact(authorUri) ?: account.getContactFromCache(authorUri)
        val interaction: Interaction = when (type) {
            "initial" -> when (conversation.effectiveMode) {
                Conversation.Mode.OneToOne -> {
                    val invited = message["invited"]!!
                    val invitedContact = conversation.findContact(Uri.fromId(invited)) ?: account.getContactFromCache(invited)
                    ContactEvent(account.accountId, invitedContact, timestamp).setEvent(ContactEvent.Event.INVITED)
                }
                Conversation.Mode.Feed ->
                    ContactEvent(account.accountId, contact, timestamp).setEvent(ContactEvent.Event.FEED_CREATED)
                else -> Interaction(conversation, Interaction.InteractionType.INVALID)
            }
            "member" -> {
                val action = message["action"]!!
                val uri = message["uri"]!!
                val member = conversation.findContact(Uri.fromId(uri)) ?: account.getContactFromCache(uri)
                ContactEvent(account.accountId, member, timestamp).setEvent(ContactEvent.Event.fromConversationAction(action))
            }
            "application/edited-message",
            "text/plain" -> TextMessage(author, account.accountId, timestamp, conversation, message["body"]!!, !contact.isUser)
            "application/data-transfer+json" -> {
                try {
                    val fileName = message["displayName"]!!
                    val fileId = message["fileId"]
                    val total = message["totalSize"]?.toLongOrNull() ?: 0L
                    DataTransfer(fileId, account.accountId, author, fileName, contact.isUser, timestamp, total, 0).apply {
                        transferStatus = if (fileId.isNullOrEmpty()) TransferStatus.FILE_REMOVED
                        else TransferStatus.FILE_AVAILABLE
                    }
                } catch (e: Exception) {
                    Interaction(conversation, Interaction.InteractionType.INVALID)
                }
            }
            "application/call-history+json" -> {
                val callDirection =
                    if (contact.isUser) Direction.OUTGOING else Direction.INCOMING
                CallHistory(null, account.accountId, authorUri.rawUriString, callDirection, timestamp)
                    .apply {
                        message["duration"]?.let { d -> duration = d.toLong() }
                        message["confId"]?.let { c -> confId = c }
                        message["device"]?.let { d -> hostDevice = d }
                        message["uri"]?.let { u -> hostUri = u }
                    }
            }
            "application/collab-doc+json" -> {
                val documentId = message["uri"]
                if (documentId.isNullOrEmpty())
                    Interaction(conversation, Interaction.InteractionType.INVALID)
                else CollabDocument(
                    author, account.accountId, timestamp, conversation, documentId,
                    message["displayName"] ?: "", message["mimeType"] ?: "text/html",
                    !contact.isUser
                )
            }
            "application/update-profile" -> Interaction(conversation, Interaction.InteractionType.INVALID)
            else -> Interaction(conversation, Interaction.InteractionType.INVALID)
        }
        interaction.replyToId = replyTo
        interaction.reactToId = reactTo
        interaction.edit = edit
        if (replyTo != null) {
            interaction.replyTo = conversation.loadMessage(replyTo) {
                mExecutor.execute {
                    JamiService.loadSwarmUntil(account.accountId, conversation.uri.rawRingId, "", replyTo)
                }
            }
        }
        if (interaction.contact == null)
            interaction.contact = contact
        interaction.setSwarmInfo(conversation.uri.rawRingId, id, if (parent.isNullOrEmpty()) null else parent)
        interaction.conversation = conversation
        return interaction
    }

    /**
     * Converts a swarm message from the daemon into an interaction including it's edits and reactions.
     * @param account The account the conversation is from.
     * @param conversation The conversation the message is from.
     * @param message The message to convert to an interaction.
     * @return The swarm message as an interaction.
     */
    private fun getInteractionFromSwarmMessage(account: Account, conversation: Conversation, message: SwarmMessageData): Interaction {
        val body = HashMap(message.body)
        body["id"] = message.id
        body["type"] = message.type
        body["linearizedParent"] = message.linearizedParent

        val interaction = getInteraction(account, conversation, body)
        val edits = message.editions.map { getInteraction(account, conversation, it) }
        val reactions = message.reactions.map { getInteraction(account, conversation, it) }
        val statusMap = message.status.mapValues { Interaction.MessageStates.fromInt(it.value) }

        interaction.addEdits(edits)
        interaction.addReactions(reactions)
        interaction.statusMap = statusMap

        return interaction
    }

    internal fun swarmLoaded(id: Long, accountId: String, conversationId: String, messages: List<SwarmMessageData>, permissions: Set<String>) {
        val grantedPermissions = permissions.toSet()
        conversationCallbacks.dispatch(accountId, conversationId) {
            swarmLoadedNow(id, accountId, conversationId, messages, grantedPermissions)
        }
    }

    private fun swarmLoadedNow(id: Long, accountId: String, conversationId: String, messages: List<SwarmMessageData>, permissions: Set<String>) {
        var conversationLoad: ConversationLoad? = null
        try {
            val task = loadingTasks.remove(id)
            conversationLoad = synchronized(conversationLoadingTasks) {
                conversationLoadingTasks.remove(id)
            }
            val account = getAccount(accountId)
            val conversation = account?.getSwarm(conversationId)
            if (account == null || conversation == null) {
                conversationLoad?.let { failConversationLoad(it, IllegalStateException("Conversation is unavailable")) }
                return
            }
            val interactions = messages.map { getInteractionFromSwarmMessage(account, conversation, it) }
            val subject = synchronized(conversation) {
                conversation.setPermissions(permissions)
                interactions.forEach { conversation.addSwarmElement(it, false) }
                conversationLoad?.takeIf { it.conversation === conversation }?.let { load ->
                    synchronized(conversation.loadingLock()) {
                        if (conversation.loading === load.subject) conversation.stopLoading() else null
                    }
                }
            }
            subject?.onSuccess(conversation)
            task?.onSuccess(interactions)
            interactions.filterIsInstance<DataTransfer>().forEach {
                // History load: refresh finished transfers silently, while still emitting
                // undownloaded incoming transfers so auto-accept can fetch them.
                hydrateDataTransfer(accountId, conversationId, it, emitEvent = false, emitIfAvailable = it.isIncoming)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception loading message", e)
            conversationLoad?.let { failConversationLoad(it, e) }
        }
    }

    fun conversationProfileUpdated(accountId: String, conversationId: String, info: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            getAccount(accountId)?.getSwarm(conversationId)?.let { conversation ->
                conversation.updateTimestamps(info)
                conversation.setProfile(mVCardService.loadConversationProfile(info))
            }
        }
    }

    fun conversationPreferencesUpdated(accountId: String, conversationId: String, preferences: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            getAccount(accountId)?.getSwarm(conversationId)?.updatePreferences(preferences)
        }
    }

    private enum class ConversationMemberEvent {
        Add, Join, Remove, Block, Unblock
    }

    fun conversationMemberEvent(accountId: String, conversationId: String, peerUri: String, event: Int) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationMemberEventNow(accountId, conversationId, peerUri, event)
        }
    }

    private fun conversationMemberEventNow(accountId: String, conversationId: String, peerUri: String, event: Int) {
        Log.w(TAG, "ConversationCallback: conversationMemberEvent $accountId/$conversationId")
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            val uri = Uri.fromId(peerUri)
            synchronized(conversation) {
                when (val memberEvent = ConversationMemberEvent.entries[event]) {
                    ConversationMemberEvent.Add,
                    ConversationMemberEvent.Join,
                    ConversationMemberEvent.Unblock -> {
                        val contact = conversation.findContact(uri) ?: account.getContactFromCache(uri)
                        val role = if (memberEvent == ConversationMemberEvent.Add)
                            MemberRole.INVITED else MemberRole.MEMBER
                        conversation.addContact(contact, role)
                    }
                    ConversationMemberEvent.Remove, ConversationMemberEvent.Block -> {
                        val role = if (memberEvent == ConversationMemberEvent.Remove)
                            MemberRole.LEFT else MemberRole.BLOCKED
                        val contact = conversation.findContact(uri) ?: account.getContactFromCache(uri)
                        conversation.removeContact(contact, role)
                    }
                }
            }
            refreshConversationPermissions(conversation)
        }}
    }

    fun conversationAdded(accountId: String, conversationId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            val account = getAccount(accountId)
            if (account == null) {
                Log.w(TAG, "conversationAdded: unable to find account $accountId")
                return@dispatch
            }
            val uri = Uri(Uri.SWARM_SCHEME, conversationId)
            val existing = account.getByUri(uri)
            if (existing != null && !existing.isSyncing() && existing.mode.blockingFirst() != Conversation.Mode.Request) {
                account.removeRequest(uri)
                return@dispatch
            }
            val info = JamiService.conversationInfos(accountId, conversationId).toNativeFromUtf8()
            if (info.isEmpty()) {
                Log.d(TAG, "conversationAdded: $accountId/$conversationId is no longer available")
                return@dispatch
            }
            // If the repository is already usable, ConversationReady registers it.
            if (info["syncing"] != "true")
                return@dispatch
            val mode = parseConversationMode(
                accountId, conversationId, info["mode"], existing?.requestMode ?: Conversation.Mode.OneToOne
            ) ?: return@dispatch
            val conversation = existing ?: account.newSwarm(conversationId, Conversation.Mode.Syncing)
            conversation.requestMode = mode
            conversation.setProfile(mVCardService.loadConversationProfile(info))
            conversation.updateTimestamps(info)
            val timestamp = TimestampUtils.fromDetails(info, "created")
                .takeIf { it > 0L } ?: conversation.request?.timestamp
            if (timestamp != null)
                conversation.lastEvent = ContactEvent(timestamp)
            conversation.setLastMessageNotified(mHistoryService.getLastMessageNotified(accountId, uri))
            account.conversationStarted(conversation, Conversation.Mode.Syncing)
        }
    }

    fun conversationReady(accountId: String, conversationId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationReadyNow(accountId, conversationId)
        }
    }

    private fun conversationReadyNow(accountId: String, conversationId: String) {
        Log.w(TAG, "ConversationCallback: conversationReady $accountId/$conversationId")
        val account = getAccount(accountId)
        if (account == null) {
            Log.w(TAG, "conversationReady: unable to find account")
            return
        }
        val info = JamiService.conversationInfos(accountId, conversationId).toNativeFromUtf8()
        /*for (Map.Entry<String, String> i : info.entrySet()) {
            Log.w(TAG, "conversation info: " + i.getKey() + " " + i.getValue());
        }*/
        val mode = parseConversationMode(accountId, conversationId, info["mode"]) ?: return
        val members = JamiService.getConversationMembers(accountId, conversationId).map { HashMap(it) }
        val uri = Uri(Uri.SWARM_SCHEME, conversationId)
        var c = account.getByUri(uri)//getSwarm(conversationId) ?: account.getByUri(Uri(Uri.SWARM_SCHEME, conversationId))
        var setMode = false
        if (c == null) {
            c = account.newSwarm(conversationId, mode).apply {
                setLastMessageNotified(mHistoryService.getLastMessageNotified(accountId, uri))
            }
        } else {
            c.loaded = null
            setMode = mode != c.mode.blockingFirst()
        }
        val conversation = c
        refreshConversationPermissions(conversation)
        synchronized(conversation) {
            conversation.updateTimestamps(info)
            conversation.setProfile(mVCardService.loadConversationProfile(info))
            // Making sure to add contacts before changing the mode
            for (member in members) {
                val memberUri = Uri.fromId(member["uri"]!!)
                val role = MemberRole.fromString(member["role"]!!)
                var contact = conversation.findContact(memberUri)
                if (contact == null) {
                    contact = account.getContactFromCache(memberUri)
                    conversation.addContact(contact, role)
                }
            }
        }
        account.conversationStarted(conversation, if (setMode) mode else null)
        if (!conversation.lastElementLoadedSubject.hasValue())
            conversation.lastElementLoadedSubject.onSuccess(loadMore(conversation, 8).ignoreElement().cache())
        loadMore(conversation, 2)
    }

    fun conversationRemoved(accountId: String, conversationId: String) {
        conversationCallbacks.dispatchAndClose(accountId, conversationId) {
            conversationRemovedNow(accountId, conversationId)
        }
    }

    private fun conversationRemovedNow(accountId: String, conversationId: String) {
        pendingTransferDestinations.keys.removeIf { it.first == accountId && it.second == conversationId }
        val account = getAccount(accountId)
        if (account == null) {
            Log.w(TAG, "conversationRemoved: unable to find account")
            return
        }
        account.removeSwarm(conversationId)
    }

    fun conversationRequestDeclined(accountId: String, conversationId: String) {
        conversationCallbacks.dispatchAndClose(accountId, conversationId) {
            Log.d(TAG, "conversation request for $conversationId is declined")
            getAccount(accountId)?.removeRequest(Uri(Uri.SWARM_SCHEME, conversationId))
        }
    }

    private fun parseConversationMode(
        accountId: String,
        conversationId: String,
        value: String?,
        missingMode: Conversation.Mode? = null
    ): Conversation.Mode? {
        if (value == null && missingMode != null) return missingMode
        val mode = value?.toIntOrNull()?.let { Conversation.Mode.fromDaemonOrNull(it) }
        if (mode == null) {
            Log.w(TAG, "Invalid or unsupported daemon mode '$value' for $accountId/$conversationId; skipping")
        }
        return mode
    }

    fun conversationRequestReceived(accountId: String, conversationId: String, metadata: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            conversationRequestReceivedNow(accountId, conversationId, metadata)
        }
    }

    private fun conversationRequestReceivedNow(accountId: String, conversationId: String, metadata: Map<String, String>) {
        Log.w(TAG, "ConversationCallback: conversationRequestReceived $accountId/$conversationId ${metadata.size}")
        val account = getAccount(accountId)
        if (account == null || conversationId.isEmpty()) {
            Log.w(TAG, "conversationRequestReceived: unable to find account")
            return
        }
        val mode = parseConversationMode(
            accountId, conversationId, metadata["mode"], Conversation.Mode.OneToOne
        ) ?: return
        val from = Uri.fromId(metadata["from"]!!)
        account.addRequest(TrustRequest(
            account.accountId,
            from,
            metadata["received"]!!.toLong() * 1000L,
            Uri(Uri.SWARM_SCHEME, conversationId),
            mVCardService.loadConversationProfile(metadata),
            mode))
    }

    internal fun swarmMessageReceived(accountId: String, conversationId: String, message: SwarmMessageData) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            swarmMessageReceivedNow(accountId, conversationId, message)
        }
    }

    private fun swarmMessageReceivedNow(accountId: String, conversationId: String, message: SwarmMessageData) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            val interaction = synchronized(conversation) {
                val interaction = getInteractionFromSwarmMessage(account, conversation, message)
                if (interaction is DataTransfer) {
                    pendingTransferDestinations.remove(Triple(accountId, conversationId, message.id))?.let {
                        interaction.destination = it
                    }
                }
                conversation.addSwarmElement(interaction, true)
                interaction
            }
            val isIncoming = !interaction.contact!!.isUser
            if (isIncoming)
                incomingSwarmMessageSubject.onNext(interaction)
            if (interaction is DataTransfer) {
                hydrateDataTransfer(accountId, conversationId, interaction, emitAlways = true)
            }
        }}
    }

    internal fun swarmMessageUpdated(accountId: String, conversationId: String, message: SwarmMessageData) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            swarmMessageUpdatedNow(accountId, conversationId, message)
        }
    }

    private fun swarmMessageUpdatedNow(accountId: String, conversationId: String, message: SwarmMessageData) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                val interaction = getInteractionFromSwarmMessage(account, conversation, message)
                conversation.updateSwarmMessage(interaction)
            }
        }}
    }

    fun reactionAdded(accountId: String, conversationId: String, messageId: String, reaction: Map<String, String>) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            reactionAddedNow(accountId, conversationId, messageId, reaction)
        }
    }

    private fun reactionAddedNow(accountId: String, conversationId: String, messageId: String, reaction: Map<String, String>) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                val interaction = getInteraction(account, conversation, reaction)
                conversation.addReaction(interaction, messageId)
            }
        }}
    }

    fun reactionRemoved(accountId: String, conversationId: String, messageId: String, reactionId: String) {
        conversationCallbacks.dispatch(accountId, conversationId) {
            reactionRemovedNow(accountId, conversationId, messageId, reactionId)
        }
    }

    private fun reactionRemovedNow(accountId: String, conversationId: String, messageId: String, reactionId: String) {
        getAccount(accountId)?.let { account -> account.getSwarm(conversationId)?.let { conversation ->
            synchronized(conversation) {
                conversation.removeReaction(messageId, reactionId)
            }
        }}
    }

    private fun hydrateDataTransfer(
        accountId: String,
        conversationId: String,
        transfer: DataTransfer,
        emitEvent: Boolean = true,
        emitAlways: Boolean = false,
        emitIfAvailable: Boolean = false,
        attempt: Int = 0,
        expectedStatus: TransferStatus? = null
    ) {
        val statusAtStart = expectedStatus ?: synchronized(transfer) { transfer.transferStatus }

        fun emitIfCurrent(onlyIfAvailable: Boolean = false) {
            if (!emitEvent && !onlyIfAvailable)
                return
            val conversation = getAccount(accountId)?.getSwarm(conversationId) ?: return
            val isCurrent = synchronized(conversation) {
                conversation.getMessage(transfer.messageId ?: return@synchronized false) === transfer &&
                    synchronized(transfer) {
                        transfer.transferStatus == statusAtStart &&
                            (!onlyIfAvailable || (transfer.isIncoming &&
                                transfer.transferStatus == TransferStatus.FILE_AVAILABLE &&
                                !transfer.hasExactContent))
                    }
            }
            if (isCurrent)
                dataTransfersProcessor.onNext(transfer)
        }

        fun retry() {
            val delay = DATA_TRANSFER_REFRESH_PERIOD * (1L shl attempt)
            mExecutor.schedule(
                {
                    hydrateDataTransfer(
                        accountId, conversationId, transfer, emitEvent, emitAlways, emitIfAvailable, attempt + 1, statusAtStart
                    )
                },
                delay,
                TimeUnit.MILLISECONDS
            )
        }

        val fileId = transfer.fileId?.takeIf(String::isNotEmpty)
        if (fileId == null) {
            if (emitAlways)
                emitIfCurrent()
            return
        }
        val maxRetries = if (emitAlways) DATA_TRANSFER_INFO_MAX_RETRIES else 1
        Single.fromCallable {
            fileTransferInfoProvider.get(accountId, conversationId, fileId)
        }
            .subscribeOn(Schedulers.io())
            .subscribe({ info ->
                if (!info.isSuccess) {
                    Log.w(TAG, "Unable to load data transfer info: native error ${info.error}")
                    val shouldRetry = attempt < maxRetries && info.isRetryable
                    if (shouldRetry)
                        retry()
                    else if (emitAlways)
                        emitIfCurrent()
                    else if (emitIfAvailable && info.isNotFound && info.path?.let { File(it).exists() } != true)
                        emitIfCurrent(onlyIfAvailable = true)
                    return@subscribe
                }
                val account = getAccount(accountId) ?: return@subscribe
                val conversation = account.getSwarm(conversationId) ?: return@subscribe
                val shouldEmit = synchronized(conversation) {
                    if (conversation.getMessage(transfer.messageId ?: return@synchronized false) !== transfer)
                        return@synchronized false
                    if (synchronized(transfer) { transfer.transferStatus != statusAtStart })
                        return@synchronized false
                    val updated = transfer.applyDaemonInfo(info.path?.let { File(it) }, info.total, info.progress)
                    if (updated && !emitEvent)
                        conversation.notifyDataTransferUpdated(transfer)
                    val availableToEmit = emitIfAvailable &&
                        synchronized(transfer) {
                            transfer.isIncoming &&
                                transfer.transferStatus == TransferStatus.FILE_AVAILABLE &&
                                !transfer.hasExactContent
                        }
                    (emitEvent && (updated || emitAlways)) || availableToEmit
                }
                if (shouldEmit)
                    dataTransfersProcessor.onNext(transfer)
            }, { error ->
                Log.w(TAG, "Unable to load data transfer info", error)
                if (attempt < maxRetries)
                    retry()
                else if (emitAlways)
                    emitIfCurrent()
            })
    }

    fun sendFile(conversation: Conversation, file: File, replyTo: String? = null) {
        conversation.requirePermission(
            if (replyTo.isNullOrEmpty()) Conversation.Permission.File else Conversation.Permission.FileReply)
        mExecutor.execute {
            JamiService.sendFile(
                conversation.accountId, conversation.uri.rawRingId,
                file.absolutePath, file.name, replyTo.orEmpty()
            )
        }
    }

    private class DownloadRequest

    // Cancellation may invalidate a start until the daemon executor claims it.
    private val queuedDownloads = ConcurrentHashMap<Pair<String, String>, DownloadRequest>()
    private val downloads = ConcurrentHashMap<Pair<String, String>, DownloadRequest>()

    fun acceptFileTransfer(conversation: Conversation, fileId: String, transfer: DataTransfer) {
        if (!conversation.isSwarm) return
        val accountId = conversation.accountId
        val conversationId = conversation.uri.rawRingId
        val messageId = transfer.messageId
        val key = accountId to fileId
        val request = DownloadRequest()
        if (queuedDownloads.putIfAbsent(key, request) != null) return
        mExecutor.execute {
            var accepted = false
            try {
                if (queuedDownloads[key] !== request || downloads.containsKey(key) || transfer.hasExactContent)
                    return@execute
                val newPath = mDeviceRuntimeService.getNewConversationPath(accountId, conversationId, transfer.displayName)
                if (!queuedDownloads.remove(key, request)) return@execute
                transfer.destination = newPath
                downloads[key] = request
                accepted = JamiService.downloadFile(accountId, conversationId, messageId, fileId, newPath.absolutePath) != 0L
            } finally {
                queuedDownloads.remove(key, request)
                if (!accepted) downloads.remove(key, request)
            }
        }
    }

    fun cancelDataTransfer(accountId: String, conversationId: String, fileId: String?, afterCancel: (() -> Unit)? = null) {
        if (!fileId.isNullOrEmpty()) queuedDownloads.remove(accountId to fileId)
        mExecutor.execute {
            if (!fileId.isNullOrEmpty()) {
                downloads.remove(accountId to fileId)
                JamiService.cancelDataTransfer(accountId, conversationId, fileId)
            }
            afterCancel?.invoke()
        }
    }

    private inner class DataTransferRefreshTask(
        private val account: Account,
        private val conversation: Conversation,
        private val toUpdate: DataTransfer
    ) : Runnable {
        val scheduledTask: ScheduledFuture<*> = mExecutor.scheduleWithFixedDelay(
            this,
            DATA_TRANSFER_REFRESH_PERIOD,
            DATA_TRANSFER_REFRESH_PERIOD, TimeUnit.MILLISECONDS
        )
        override fun run() {
            if (synchronized(toUpdate) { toUpdate.transferStatus == TransferStatus.TRANSFER_ONGOING })
                dataTransferEvent(account, conversation, toUpdate.messageId, toUpdate.fileId!!, 5)
            else
                scheduledTask.cancel(false)
        }
    }

    fun dataTransferEvent(accountId: String, conversationId: String, interactionId: String, fileId: String, eventCode: Int) {
        // Capture the attempt before dispatch: a queued callback must not release a later retry.
        val key = accountId to fileId
        // IncomingFile::cancel emits closed_by_peer only for a local cancellation.
        // cancelDataTransfer already removed that attempt; any registered one is a retry.
        val localCancel = eventCode == CLOSED_BY_PEER
        if (localCancel && downloads.containsKey(key)) return
        val terminal = !localCancel && TransferStatus.fromIntFile(eventCode).isOver
        val completed = if (terminal) downloads[key] else null
        // Keep conversation callback ordering while applying transfer state on the daemon executor.
        conversationCallbacks.dispatch(accountId, conversationId, scheduler) {
            val current = downloads[key]
            if ((localCancel && current != null) || (terminal && current !== completed)) return@dispatch
            try {
                dataTransferEventNow(accountId, conversationId, interactionId, fileId, eventCode)
            } finally {
                if (completed != null) downloads.remove(key, completed)
            }
        }
    }

    private fun dataTransferEventNow(accountId: String, conversationId: String, interactionId: String, fileId: String, eventCode: Int) {
        val account = getAccount(accountId)
        if (account != null) {
            val conversation = account.getSwarm(conversationId) ?: return
            dataTransferEvent(account, conversation, interactionId, fileId, eventCode)
        }
    }

    fun dataTransferEvent(account: Account, conversation: Conversation, interactionId: String?, fileId: String, eventCode: Int) {
        val transferStatus = TransferStatus.fromIntFile(eventCode)
        Log.d(TAG, "Data Transfer $interactionId $fileId $transferStatus")
        val senderPath = File(fileId).takeIf(File::isAbsolute)
        val transfer = account.getDataTransfer(fileId)
            ?: interactionId?.let { conversation.getMessage(it) as? DataTransfer }
        if (transfer == null) {
            if (senderPath != null && interactionId != null)
                pendingTransferDestinations[Triple(account.accountId, conversation.uri.rawRingId, interactionId)] = senderPath
            return
        }
        if (transfer.isOutgoing && senderPath != null)
            transfer.destination = senderPath
        if (transferStatus == TransferStatus.TRANSFER_CREATED && transfer.isOutgoing) {
            hydrateDataTransfer(account.accountId, conversation.uri.rawRingId, transfer, emitEvent = false)
            return
        }
        val transferFileId = transfer.fileId ?: fileId
        val info = try {
            fileTransferInfoProvider.get(account.accountId, conversation.uri.rawRingId, transferFileId)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to load data transfer info", e)
            null
        }
        synchronized(transfer) {
            val oldState = transfer.transferStatus
            if (!transfer.canTransitionTo(transferStatus))
                return
            if (eventCode == 9)
                transfer.destination = null
            transfer.conversation = conversation
            if (info?.isSuccess == true)
                transfer.applyDaemonInfo(info.path?.let { File(it) }, info.total, info.progress)
            transfer.transferStatus = transferStatus
            if (oldState != transferStatus) {
                if (transferStatus == TransferStatus.TRANSFER_ONGOING)
                    DataTransferRefreshTask(account, conversation, transfer)
            }
            // Hack to prevent notifications from being sent for data transfer uploads done on
            // images which aren't owned by the local account
            if (oldState == TransferStatus.TRANSFER_FINISHED && oldState == transferStatus)
                return
        }
        Log.d(TAG, "Data Transfer dataTransferSubject.onNext")
        dataTransfersProcessor.onNext(transfer)
    }

    fun setProxyEnabled(enabled: Boolean) {
        mExecutor.execute {
            // Restore background-deactivated accounts BEFORE isDhtProxyEnabled turns false,
            // on the same task, so the restore does not treat them as a terminal config
            // change and drop them while still inactive.
            if (!enabled)
                restoreProxyAccountsOnExecutor()
            for (acc in mAccountList) {
                if (acc.isJami && acc.isDhtProxyEnabled != enabled) {
                    Log.d(TAG, (if (enabled) "Enabling" else "Disabling") + " proxy for account " + acc.accountId)
                    acc.isDhtProxyEnabled = enabled
                    val details = JamiService.getAccountDetails(acc.accountId)
                    details[ConfigKey.PROXY_ENABLED.key] = if (enabled) "true" else "false"
                    JamiService.setAccountDetails(acc.accountId, details)
                }
            }
        }
    }

    enum class ConnectionStatus(val value: Int) {
        Connected(0), TLS(1), ICE(2), Connecting(3), Waiting(4);
        companion object {
            fun fromInt(state: Int) = ConnectionStatus.entries[state]
        }
    }

    data class DeviceConnection(
        val accountId: String,
        val id: String,
        val device: String,
        val status: ConnectionStatus,
        val peer: String,
        val remoteAddress: String?,
        val channels: List<String>,
        val connectionTime: Long
    )

    fun monitorConnections(): Observable<Pair<String, List<Pair<String, List<DeviceConnection>>>>> =
        currentAccountSubject
            .switchMap { monitorConnections(it.accountId) }

    private fun monitorConnections(accountId: String): Observable<Pair<String, List<Pair<String, List<DeviceConnection>>>>> =
        Observable.interval(0, 2, TimeUnit.SECONDS, scheduler)
            .map { _ ->
                Pair(accountId, JamiService.getConnectionList(accountId, "")
                    .mapNotNull { it: Map<String, String> ->
                        val status = ConnectionStatus.fromInt(it["status"]?.toInt() ?: 4)
                        if (status == ConnectionStatus.Waiting || status == ConnectionStatus.Connecting) {
                            null
                        } else {
                            DeviceConnection(
                                accountId=accountId,
                                id=it["id"]!!,
                                device=it["device"]!!,
                                status=status,
                                peer=it["peer"]!!,
                                remoteAddress=it["remoteAddress"],
                                channels=JamiService.getChannelList(accountId, it["id"]!!).map { c -> c["name"]!! },
                                connectionTime=it["created"]?.toLongOrNull()?.apply {
                                    System.currentTimeMillis() - this
                                } ?: 0L
                            )
                        }
                    }
                    .groupBy { it.peer }
                    .map { Pair(it.key, it.value) }
                    .sortedBy { it.first }
                )
            }

    enum class AuthState(val value: Int) {
        INIT(0),
        TOKEN_AVAILABLE(1),
        CONNECTING(2),
        AUTHENTICATING(3),
        IN_PROGRESS(4),
        DONE(5);

        companion object {
            fun fromInt(value: Int) = AuthState.entries[value]
        }
    }

    data class AuthResult(
        val accountId: String,
        val state: AuthState,
        val details: Map<String, String> = emptyMap(),
        val operationId: Long? = null
    )

    enum class AuthError {
        NETWORK,
        AUTHENTICATION,
        TIMEOUT,
        CANCELED,
        UNKNOWN;
        companion object {
            fun fromString(value: String) = when (value) {
                "network" -> NETWORK
                "auth_error" -> AUTHENTICATION
                "timeout" -> TIMEOUT
                "canceled" -> CANCELED
                "unknown" -> UNKNOWN
                else -> UNKNOWN
            }
        }
    }

    /**
     * Related to add device feature (import side).
     * Updates the state of the account import.
     */
    fun deviceAuthStateChanged(accountId: String, state: Int, details: Map<String, String>) {
        val authState = AuthState.fromInt(state)
        Log.d(TAG, "Device auth state changed: $accountId::$authState $details")
        authResultSubject.onNext(AuthResult(accountId, authState, details))
    }

    /**
     * Related to add device feature (import side).
     * Confirmation that the imported account is indeed the one the user want to import.
     * Unlocks the account if a password is required.
     * @param password: password for the account
     */
    fun provideAccountAuthentication(accountId: String, password: String) {
        Log.d(TAG, "Provide account authentication")
        val scheme = if (password.isEmpty()) "" else "password"
        JamiService.provideAccountAuthentication(accountId, password, scheme)
    }

    /**
     * Related to add device feature (export side).
     * Updates the state of the account export.
     * @param operationId Used to identify the operation if there is several at the same time.
     * @param details Additional details about the state. Specific to the state and to the side.
     */
    fun addDeviceStateChanged(
        accountId: String, operationId: Long, state: Int, details: Map<String, String>
    ) {
        val authState = AuthState.fromInt(state)
        Log.i(TAG, "Add device state changed $accountId:$operationId:${authState.name} $details")
        authResultSubject.onNext(
            AuthResult(accountId, AuthState.fromInt(state), details, operationId)
        )
    }

    /**
     * Related to add device feature (export side).
     * Starts the account export process.
     * @param token: A URI that identifies a device on the DHT to connect to.
     */
    fun addDevice(accountId: String, token: String): Long {
        Log.i(TAG, "Add device")
        return JamiService.addDevice(accountId, token)
    }

    /**
     * Related to add device feature (export side).
     * Confirm the address of the device to export the account to.
     * @param operationId Account can be exported to multiple devices at the same time.
     */
    fun confirmAddDevice(accountId: String, operationId: Long) {
        Log.i(TAG, "Confirm add device")
        mExecutor.execute { JamiService.confirmAddDevice(accountId, operationId) }
    }

    /**
     * Related to add device feature (export side).
     * Cancel the account exportation process.
     * @param operationId Account can be exported to multiple devices at the same time.
     */
    fun cancelAddDevice(accountId: String, operationId: Long) {
        Log.i(TAG, "Cancel add device")
        mExecutor.execute { JamiService.cancelAddDevice(accountId, operationId) }
    }

    companion object {
        private val TAG = AccountService::class.java.simpleName
        internal fun requireConversationPermission(
            accountId: String, conversationId: String, vararg anyOf: Conversation.Permission
        ) {
            val grants = JamiService.getConversationPermissions(accountId, conversationId).toSet()
            if (anyOf.none { it.key in grants })
                throw SecurityException("Conversation does not grant ${anyOf.joinToString { it.key }}")
        }

        private const val VCARD_CHUNK_SIZE = 1000
        private const val CLOSED_BY_PEER = 8
        private const val DATA_TRANSFER_REFRESH_PERIOD: Long = 500
        private const val DATA_TRANSFER_INFO_MAX_RETRIES = 4

        const val ACCOUNT_SCHEME_NONE = ""
        const val ACCOUNT_SCHEME_PASSWORD = "password"
        const val ACCOUNT_SCHEME_KEY = "key"
    }
}