package net.jami.services

import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.schedulers.TestScheduler
import net.jami.daemon.Blob
import net.jami.daemon.BlobMap
import net.jami.daemon.JamiService
import net.jami.daemon.StringMap
import net.jami.daemon.StringVect
import net.jami.daemon.VectMap
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.AccountDevice
import net.jami.model.ConfigKey
import net.jami.model.ContactLists
import net.jami.model.Conversation
import net.jami.model.MemberRole
import net.jami.model.Profile
import net.jami.model.TrustRequest
import net.jami.model.Uri
import net.jami.smartlist.ConversationFilter
import net.jami.model.interaction.ContactEvent
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction
import net.jami.utils.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.io.File

class AccountServiceTest {
    private lateinit var service: AccountService
    private lateinit var executor: ScheduledExecutorService

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        RxJavaPlugins.setComputationSchedulerHandler { Schedulers.trampoline() }
        executor = mock(ScheduledExecutorService::class.java)
        doAnswer {
            it.getArgument<Runnable>(0).run()
            null
        }.`when`(executor).execute(any(Runnable::class.java))
        doAnswer {
            FutureTask(it.getArgument<Callable<Any?>>(0)).apply { run() }
        }.`when`(executor).submit(any(Callable::class.java))
        service = createService()
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

    private fun createService(): AccountService {
        val profiles = mock(VCardService::class.java)
        doReturn(Profile.EMPTY_PROFILE_SINGLE).`when`(profiles).loadConversationProfile(anyMap())
        return spy(AccountService(
            executor,
            mock(HistoryService::class.java),
            mock(DeviceRuntimeService::class.java),
            profiles
        ))
    }

    private fun queueConversationCallbacks(): TestScheduler {
        val scheduler = TestScheduler()
        RxJavaPlugins.setComputationSchedulerHandler { scheduler }
        service = createService()
        return scheduler
    }

    @Test
    fun contactMetadataSignalsUpdateOnlyTheirAccountAndPreserveListsOnInvalidData() {
        val account = listAccount()
        val other = listAccount("other")
        val peer = Uri.fromId("a".repeat(40))
        account.addContact(peer.rawRingId, true)
        other.addContact(peer.rawRingId, true)
        doReturn(account).`when`(service).getAccount("account")
        doReturn(other).`when`(service).getAccount("other")
        val updates = account.getContactFromCache(peer).updatesSubject.test()
        val listNames = account.contactLists.test()

        service.contactMetadataChanged("account", peer.uri,
            mapOf("tag" to "[\"friends\"]".encodeToByteArray(), "other" to "preserved".encodeToByteArray()))
        assertEquals(setOf("friends"), account.getContactFromCache(peer).contactLists)
        assertEquals(emptySet<String>(), other.getContactFromCache(peer).contactLists)
        assertEquals(listOf("friends"), listNames.values().last())
        updates.assertValueCount(1)
        service.contactMetadataChanged("account", peer.uri, mapOf("tag" to "[42]".encodeToByteArray()))
        assertEquals(setOf("friends"), account.getContactFromCache(peer).contactLists)
        service.contactMetadataChanged("account", peer.uri, mapOf("tag" to "[]".encodeToByteArray()))
        assertEquals(emptySet<String>(), account.getContactFromCache(peer).contactLists)
        assertEquals(emptyList<String>(), listNames.values().last())
        updates.assertValueCount(2)
        updates.dispose()
        listNames.dispose()
    }

    @Test
    fun listsArePatchedOnlyAfterSuccessfulPersistenceAndCanBeCleared() {
        val account = listAccount()
        val peer = Uri.fromId("a".repeat(40))
        account.addContact(peer.rawRingId, true)
        account.setContactLists(peer, setOf("friends"))
        doReturn(account).`when`(service).getAccount("account")
        mockConstruction(BlobMap::class.java).use { maps ->
            mockConstruction(Blob::class.java).use { blobs ->
                mockStatic(JamiService::class.java).use { daemon ->
                    daemon.`when`<Boolean> {
                        JamiService.setContactMetadata(org.mockito.ArgumentMatchers.eq("account"),
                            org.mockito.ArgumentMatchers.eq(peer.rawRingId), any(BlobMap::class.java))
                    }.thenReturn(false, true, true)

                    service.setContactLists("account", peer, setOf("family")).test()
                        .assertError(IllegalStateException::class.java)
                    assertEquals(setOf("friends"), account.getContactFromCache(peer).contactLists)
                    val listNames = setOf("family", "caf\u00e9 \ud83c\udfe0")
                    service.setContactLists("account", peer, listNames).test().assertComplete().assertNoErrors()
                    assertEquals(listNames, account.getContactFromCache(peer).contactLists)
                    verify(maps.constructed()[1]).put("tag", blobs.constructed()[1])
                    verify(blobs.constructed()[1]).setBytes(ContactLists.encode(listNames))
                    service.setContactLists("account", peer, emptySet()).test().assertComplete().assertNoErrors()
                    assertEquals(emptySet<String>(), account.getContactFromCache(peer).contactLists)
                    verify(maps.constructed()[2]).put("tag", blobs.constructed()[2])
                    verify(blobs.constructed()[2]).setBytes("[]".encodeToByteArray())
                    maps.constructed().forEach { verify(it).delete() }
                }
            }
        }
    }

    @Test
    fun removingOrBlockingAContactClearsCachedLists() {
        for (blocked in listOf(false, true)) {
            val account = listAccount()
            val peer = Uri.fromId("a".repeat(40))
            val other = Uri.fromId("b".repeat(40))
            account.addContact(peer.rawRingId, true)
            account.addContact(other.rawRingId, true)
            account.setContactLists(peer, setOf("friends"))
            account.setContactLists(other, setOf("family"))
            val cached = account.getContactFromCache(peer)
            val updates = cached.updatesSubject.test()

            account.removeContact(peer.rawRingId, blocked)

            assertEquals(emptySet<String>(), cached.contactLists)
            updates.assertValueCount(2)
            updates.dispose()
            assertEquals(listOf("family"), account.contactLists.blockingFirst())
            assertEquals(blocked, account.getContact(peer)?.isBlocked == true)

            account.addContact(peer.rawRingId, true)
            assertSame(cached, account.getContact(peer))
            assertEquals(listOf("family"), account.contactLists.blockingFirst())
        }
    }

    @Test
    fun readdedContactsReloadTheirPersistedLists() {
        val account = listAccount()
        val peer = "a".repeat(40)
        doReturn(account).`when`(service).getAccount("account")
        val details = mock(StringMap::class.java)
        doReturn(peer).`when`(details).get("id")
        val blob = mock(Blob::class.java)
        doReturn("[\"family\"]".encodeToByteArray()).`when`(blob).bytes
        mockConstruction(BlobMap::class.java) { metadata, _ ->
            doReturn(mapOf("tag" to blob).entries).`when`(metadata).entries
        }.use {
            mockStatic(JamiService::class.java).use { daemon ->
                daemon.`when`<StringMap> { JamiService.getContactDetails("account", peer) }.thenReturn(details)
                daemon.`when`<Boolean> {
                    JamiService.getContactMetadata(org.mockito.ArgumentMatchers.eq("account"),
                        org.mockito.ArgumentMatchers.eq(peer), any(BlobMap::class.java))
                }.thenReturn(true)
                service.contactAdded("account", peer, true)
                assertEquals(setOf("family"), account.getContactFromCache(peer).contactLists)
                account.removeContact(peer, false)
                service.contactAdded("account", peer, true)
                assertEquals(listOf("family"), account.contactLists.blockingFirst())
            }
        }
    }

    @Test
    fun listsRejectUnknownContactsSipAccountsAndOversizedUpdatesBeforeNativeCalls() {
        val account = listAccount()
        val peer = Uri.fromId("a".repeat(40))
        doReturn(account).`when`(service).getAccount("account")
        mockStatic(JamiService::class.java).use { daemon ->
            service.setContactLists("account", peer, setOf("friends")).test()
                .assertError(IllegalArgumentException::class.java)
            account.addContact(peer.rawRingId, true)
            service.setContactLists("account", peer, setOf("x".repeat(65536))).test()
                .assertError(IllegalArgumentException::class.java)
            account.setDetail(ConfigKey.ACCOUNT_TYPE, AccountConfig.ACCOUNT_TYPE_SIP)
            service.setContactLists("account", peer, setOf("friends")).test()
                .assertError(IllegalArgumentException::class.java)
            daemon.verifyNoInteractions()
        }
    }

    @Test
    fun creatingAListAddsItToChosenContactsWithoutReplacingExistingLists() {
        val account = listAccount()
        val first = Uri.fromId("a".repeat(40))
        val second = Uri.fromId("b".repeat(40))
        listOf(first, second).forEach { account.addContact(it.rawRingId, true) }
        account.setContactLists(first, setOf("work"))
        doReturn(account).`when`(service).getAccount("account")
        mockConstruction(BlobMap::class.java).use { maps ->
            mockConstruction(Blob::class.java).use { blobs ->
                mockStatic(JamiService::class.java).use { daemon ->
                    daemon.`when`<Boolean> {
                        JamiService.setContactMetadata(org.mockito.ArgumentMatchers.eq("account"),
                            org.mockito.ArgumentMatchers.anyString(), any(BlobMap::class.java))
                    }.thenReturn(true)
                    service.addContactList("account", listOf(first, second, first), " friends ")
                        .test().assertComplete().assertNoErrors()
                    assertEquals(setOf("friends", "work"), account.getContactFromCache(first).contactLists)
                    assertEquals(setOf("friends"), account.getContactFromCache(second).contactLists)
                    assertEquals(2, maps.constructed().size)
                    verify(maps.constructed()[0]).put("tag", blobs.constructed()[0])
                    verify(maps.constructed()[1]).put("tag", blobs.constructed()[1])
                    verify(blobs.constructed()[0]).setBytes("[\"friends\",\"work\"]".encodeToByteArray())
                    verify(blobs.constructed()[1]).setBytes("[\"friends\"]".encodeToByteArray())
                }
            }
        }
    }

    @Test
    fun listCreationRejectsUnassignedAndInvalidSelectionsBeforeWritingAnyContact() {
        val account = listAccount()
        val first = Uri.fromId("a".repeat(40))
        val unknown = Uri.fromId("b".repeat(40))
        account.addContact(first.rawRingId, true)
        doReturn(account).`when`(service).getAccount("account")
        mockStatic(JamiService::class.java).use { daemon ->
            for ((contacts, listName) in listOf(
                emptyList<Uri>() to "friends", listOf(first, unknown) to "friends", listOf(first) to " "
            )) {
                service.addContactList("account", contacts, listName).test()
                    .assertError(IllegalArgumentException::class.java)
            }
            daemon.verifyNoInteractions()
            assertEquals(emptySet<String>(), account.getContactFromCache(first).contactLists)
        }
    }

    @Test
    fun failedListCreationIsReportedAndKeepsExistingAssignments() {
        val account = listAccount()
        val peer = Uri.fromId("a".repeat(40))
        account.addContact(peer.rawRingId, true)
        account.setContactLists(peer, setOf("work"))
        doReturn(account).`when`(service).getAccount("account")
        mockConstruction(BlobMap::class.java).use {
            mockConstruction(Blob::class.java).use {
                mockStatic(JamiService::class.java).use {
                    service.addContactList("account", listOf(peer), "friends").test()
                        .assertError(IllegalStateException::class.java)
                    assertEquals(setOf("work"), account.getContactFromCache(peer).contactLists)
                }
            }
        }
    }

    @Test
    fun replayDoesNotRestartAnActiveDownloadButTerminalEventsAllowRetry() {
        val runtime = mock(DeviceRuntimeService::class.java)
        val destination = File("download.bin")
        doReturn(destination).`when`(runtime).getNewConversationPath("account", "conversation", "file.bin")
        val accounts = AccountService(executor, mock(HistoryService::class.java), runtime, mock(VCardService::class.java))
        val account = listAccount()
        val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
        fun replay() {
            val transfer = DataTransfer("file", "account", "a".repeat(40), "file.bin", false, 1L, 42L, 0L)
            transfer.setSwarmInfo("conversation", "message", null)
            transfer.transferStatus = Interaction.TransferStatus.FILE_AVAILABLE
            accounts.acceptFileTransfer(conversation, "file", transfer)
        }
        mockStatic(JamiService::class.java).use { daemon ->
            fun download() = JamiService.downloadFile("account", "conversation", "message", "file", destination.absolutePath)
            daemon.`when`<Long> { download() }.thenReturn(0L, 1L)
            replay() // Rejected synchronously.
            replay()
            replay()
            daemon.verify({ download() }, org.mockito.Mockito.times(2))
            for (event in listOf(6, 9, 7, 11)) {
                daemon.clearInvocations()
                accounts.dataTransferEvent("account", "conversation", "message", "file", event)
                replay()
                replay()
                daemon.verify { download() }
            }
            daemon.clearInvocations()
            accounts.cancelDataTransfer("account", "conversation", "file")
            replay()
            daemon.verify { download() }
        }
    }

    @Test
    fun lateCancellationCannotReleaseOrMarkTheRetriedDownloadAsFailed() {
        val runtime = mock(DeviceRuntimeService::class.java)
        val destination = File("retry.bin")
        doReturn(destination).`when`(runtime).getNewConversationPath("account", "conversation", "file.bin")
        val accounts = spy(AccountService(executor, mock(HistoryService::class.java), runtime,
            mock(VCardService::class.java), FileTransferInfoProvider { _, _, _ -> FileTransferInfo(null, 42, 0, 0) }))
        val account = listAccount()
        doReturn(account).`when`(accounts).getAccount("account")
        val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
        fun incoming() = DataTransfer("file", "account", "a".repeat(40), "file.bin", false, 1L, 42L, 0L).apply {
            setSwarmInfo("conversation", "message", null)
            transferStatus = Interaction.TransferStatus.FILE_AVAILABLE
        }
        mockStatic(JamiService::class.java).use { daemon ->
            fun download() = JamiService.downloadFile("account", "conversation", "message", "file", destination.absolutePath)
            daemon.`when`<Long> { download() }.thenReturn(1L)
            accounts.acceptFileTransfer(conversation, "file", incoming())
            accounts.cancelDataTransfer("account", "conversation", "file")
            val retry = incoming()
            conversation.addSwarmElement(retry, false)
            accounts.acceptFileTransfer(conversation, "file", retry)
            daemon.clearInvocations()
            accounts.dataTransferEvent("account", "conversation", "message", "file", 8)
            accounts.acceptFileTransfer(conversation, "file", incoming())
            daemon.verify({ download() }, org.mockito.Mockito.never())
            assertEquals(Interaction.TransferStatus.FILE_AVAILABLE, retry.transferStatus)
            accounts.dataTransferEvent("account", "conversation", "message", "file", 7)
            assertEquals(Interaction.TransferStatus.TRANSFER_UNJOINABLE_PEER, retry.transferStatus)
            accounts.acceptFileTransfer(conversation, "file", incoming())
            daemon.verify { download() }
        }
    }

    @Test
    fun queuedRetryIsNotFailedByEarlierCancellationCallback() {
        val tasks = ArrayDeque<Runnable>()
        doAnswer {
            tasks.addLast(it.getArgument<Runnable>(0))
            null
        }.`when`(executor).execute(any(Runnable::class.java))
        doAnswer {
            FutureTask(it.getArgument<Callable<Any?>>(0)).also(tasks::addLast)
        }.`when`(executor).submit(any(Callable::class.java))
        val runtime = mock(DeviceRuntimeService::class.java)
        val destination = File("queued-retry.bin")
        doReturn(destination).`when`(runtime).getNewConversationPath("account", "conversation", "file.bin")
        val accounts = spy(AccountService(executor, mock(HistoryService::class.java), runtime,
            mock(VCardService::class.java), FileTransferInfoProvider { _, _, _ -> FileTransferInfo(null, 42, 0, 0) }))
        val account = listAccount()
        doReturn(account).`when`(accounts).getAccount("account")
        val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
        val transfer = DataTransfer("file", "account", "a".repeat(40), "file.bin", false, 1L, 42L, 0L)
        transfer.setSwarmInfo("conversation", "message", null)
        transfer.transferStatus = Interaction.TransferStatus.FILE_AVAILABLE
        conversation.addSwarmElement(transfer, false)

        mockStatic(JamiService::class.java).use { daemon ->
            fun download() = JamiService.downloadFile("account", "conversation", "message", "file", destination.absolutePath)
            daemon.`when`<Long> { download() }.thenReturn(1L)
            val events = accounts.dataTransfers.test()
            accounts.acceptFileTransfer(conversation, "file", transfer)
            tasks.removeFirst().run()
            accounts.cancelDataTransfer("account", "conversation", "file")
            tasks.removeFirst().run()

            accounts.acceptFileTransfer(conversation, "file", transfer)
            accounts.dataTransferEvent("account", "conversation", "message", "file", 8)
            while (tasks.isNotEmpty()) tasks.removeFirst().run()

            assertEquals(Interaction.TransferStatus.FILE_AVAILABLE, transfer.transferStatus)
            events.assertNoValues()
            accounts.acceptFileTransfer(conversation, "file", transfer)
            tasks.removeFirst().run()
            daemon.verify({ download() }, org.mockito.Mockito.times(2))
            accounts.cancelDataTransfer("account", "conversation", "file")
            tasks.removeFirst().run()
            accounts.dataTransferEvent("account", "conversation", "message", "file", 8)
            events.assertNoValues()
            tasks.removeFirst().run()
            assertEquals(Interaction.TransferStatus.TRANSFER_UNJOINABLE_PEER, transfer.transferStatus)
            events.assertValueCount(1)
            events.cancel()
        }
    }

    private fun listAccount(id: String = "account") = Account(
        id, mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
        emptyList(), mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
    )

    @Test
    fun feedInitialCommitIsVisibleAndSortsAnEmptyFeedFirst() {
        repeat(2) {
            val account = Account("account", emptyMap(), emptyList(),
                mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")).apply { setHistoryLoaded() }
            val group = account.newSwarm("group", Conversation.Mode.InvitesOnly)
            account.conversationStarted(group)
            group.lastEvent = Interaction("account").apply {
                type = Interaction.InteractionType.TEXT
                timestamp = 1000
            }
            val feed = account.newSwarm("feed", Conversation.Mode.Feed)
            account.conversationStarted(feed)
            val updates = account.getConversationsSubject(true).test()
            val creation = decodeInitialCommit(account, feed)
            feed.addSwarmElement(creation, false)

            assertEquals(Interaction.InteractionType.CONTACT, creation.type)
            assertEquals(ContactEvent.Event.FEED_CREATED, (creation as ContactEvent).event)
            assertEquals(2000L, creation.timestamp)
            assertEquals("initial", creation.messageId)
            assertEquals(listOf(feed, group), updates.values().last())
            assertEquals(0, account.unreadConversations.blockingFirst())
            group.lastEvent = Interaction("account").apply {
                type = Interaction.InteractionType.TEXT
                timestamp = 3000
            }
            assertEquals(listOf(group, feed), updates.values().last())
            updates.dispose()
        }
    }

    @Test
    fun feedInitialCommitIsVisibleInTransientModes() {
        for (mode in listOf(Conversation.Mode.Syncing, Conversation.Mode.Request)) {
            val account = Account("account", emptyMap(), emptyList(),
                mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
            val feed = account.newSwarm("feed", mode)
            if (mode == Conversation.Mode.Syncing) {
                feed.requestMode = Conversation.Mode.Feed
            } else {
                feed.request = TrustRequest("account", Uri.fromId("a".repeat(40)), 0,
                    feed.uri, mode = Conversation.Mode.Feed)
            }

            val creation = decodeInitialCommit(account, feed)

            assertEquals("$mode", Interaction.InteractionType.CONTACT, creation.type)
            assertEquals(ContactEvent.Event.FEED_CREATED, (creation as ContactEvent).event)
            assertEquals(2000L, creation.timestamp)
            assertEquals("initial", creation.messageId)
        }
    }

    @Test
    fun ordinaryGroupInitialCommitsKeepTheirExistingHiddenBehavior() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val group = account.newSwarm("group", Conversation.Mode.InvitesOnly)
        assertEquals(Interaction.InteractionType.INVALID, decodeInitialCommit(account, group).type)
    }

    private fun decodeInitialCommit(account: Account, conversation: Conversation): Interaction =
        AccountService::class.java.getDeclaredMethod(
            "getInteraction", Account::class.java, Conversation::class.java, Map::class.java
        ).apply { isAccessible = true }.invoke(service, account, conversation, mapOf(
            "id" to "initial", "type" to "initial", "author" to "a".repeat(40),
            "timestamp" to "2", "mode" to if (conversation.effectiveMode == Conversation.Mode.Feed) "5" else "2"
        )) as Interaction

    @Test
    fun feedCreationReturnsTheRegisteredFeedWithoutCreatingAGroup() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("feed", Conversation.Mode.Feed)
        doReturn(Single.just(account)).`when`(service).getAccountSingle("account")
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<String> { JamiService.startFeedConversation("account") }.thenReturn("feed")

            service.startFeedConversation("account").test()
                .awaitDone(3, TimeUnit.SECONDS).assertValue(conversation).assertComplete().assertNoErrors()

            daemon.verify { JamiService.startFeedConversation("account") }
            daemon.verifyNoMoreInteractions()
        }
    }

    @Test
    fun rejectedFeedCreationCompletesWithFailure() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        doReturn(Single.just(account)).`when`(service).getAccountSingle("account")
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<String> { JamiService.startFeedConversation("account") }.thenReturn("")

            service.startFeedConversation("account").test()
                .assertError(IllegalStateException::class.java).assertNoValues()

            daemon.verify { JamiService.startFeedConversation("account") }
            daemon.verifyNoMoreInteractions()
        }
    }

    @Test
    fun sipAccountsCannotCreateFeeds() {
        val account = Account("account", mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_SIP),
            emptyList(), mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        doReturn(Single.just(account)).`when`(service).getAccountSingle("account")
        mockStatic(JamiService::class.java).use { daemon ->
            service.startFeedConversation("account").test().assertError(IllegalArgumentException::class.java)
            daemon.verifyNoInteractions()
        }
    }

    @Test
    fun rejectedNameLookupCompletesWithFailure() {
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<Boolean> { JamiService.lookupName("account", "", "alice") }.thenReturn(false)

            service.findRegistrationByName("account", "", "alice").test()
                .assertValue { it.query == "alice" && it.state == AccountService.LookupState.NetworkError }
                .assertComplete()
        }
    }

    @Test
    fun rejectedAddressLookupCompletesWithFailure() {
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<Boolean> { JamiService.lookupAddress("account", "", "address") }.thenReturn(false)

            service.findRegistrationByAddress("account", "", "address").test()
                .assertValue { it.query == "address" && it.state == AccountService.LookupState.NetworkError }
                .assertComplete()
        }
    }

    @Test
    fun acceptedLookupWaitsForMatchingCallback() {
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<Boolean> { JamiService.lookupName("account", "", "alice") }.thenReturn(true)
            val result = service.findRegistrationByName("account", "", "alice").test()
            result.assertNoValues().assertNotComplete()

            service.registeredNameFound("other-account", "alice", 0, "other-address", "alice")
            service.registeredNameFound("account", "other-name", 0, "other-address", "other-name")
            result.assertNoValues()

            service.registeredNameFound("account", "alice", 0, "address", "alice")
            result.assertValue { it.address == "address" && it.state == AccountService.LookupState.Success }
                .assertComplete()
        }
    }

    @Test
    fun synchronousCallbackIsNotLost() {
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<Boolean> { JamiService.lookupName("account", "", "alice") }.thenAnswer {
                service.registeredNameFound("account", "alice", 0, "address", "alice")
                true
            }

            service.findRegistrationByName("account", "", "alice").test()
                .assertValue { it.address == "address" && it.state == AccountService.LookupState.Success }
                .assertComplete()
        }
    }

    @Test
    fun deviceNotificationReloadsTimestampsAndRemovals() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val previous = AccountDevice("device", "Phone", 10)
        val updated = previous.copy(lastSync = 20)
        account.devices = mapOf("device" to previous, "revoked" to AccountDevice("revoked", "Old phone"))
        doReturn(account).`when`(service).getAccount("account")
        doReturn(mapOf("device" to updated)).`when`(service).loadAccountDevices("account")

        service.knownDevicesChanged("account")

        verify(service).loadAccountDevices("account")
        assertEquals(mapOf("device" to updated), account.devices)
    }

    private fun setCachedAccounts(vararg accounts: Account) {
        AccountService::class.java.getDeclaredField("mAccountList").apply {
            isAccessible = true
            set(service, accounts.toList())
        }
    }

    @Test
    fun networkChangesLeaveBackgroundProxyAsleepUntilRestore() {
        val proxy = Account(
            "proxy", mapOf(ConfigKey.PROXY_ENABLED.key to "true", ConfigKey.ACCOUNT_ENABLE.key to "true"),
            emptyList(), mapOf(
                ConfigKey.ACCOUNT_ACTIVE.key to "true",
                ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"
            )
        )
        val direct = listAccount("direct")
        setCachedAccounts(proxy, direct)

        mockStatic(JamiService::class.java).use { daemon ->
            service.deactivateProxyAccountsForBackground()
            daemon.verify { JamiService.setAccountActive("proxy", false, true) }
            service.setAccountsActive(false)
            service.setAccountsActive(true)
            daemon.verify { JamiService.setAccountActive("direct", false) }
            daemon.verify { JamiService.setAccountActive("direct", true) }
            daemon.verifyNoMoreInteractions()

            service.restoreProxyAccountsAfterBackground()
            service.restoreProxyAccountsAfterBackground()
            daemon.verify { JamiService.setAccountActive("proxy", true) }

            daemon.clearInvocations()
            service.setAccountsActive(false)
            daemon.verify { JamiService.setAccountActive("proxy", true) }
        }
    }

    @Test
    fun bootstrapActivationCannotFallBehindAlreadyQueuedPushWork() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        setCachedAccounts(account)
        val queue = ArrayDeque<Runnable>()
        doAnswer { queue.addLast(it.getArgument(0)); null }
            .`when`(executor).execute(any(Runnable::class.java))
        val ids = mock(StringVect::class.java)
        doReturn(mutableListOf(account.accountId).iterator()).`when`(ids).iterator()
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<StringVect> { JamiService.getAccountList() }.thenReturn(ids)
            executor.execute { service.loadAccountsFromDaemon(true) }
            executor.execute {
                // This task represents a push already queued while cold bootstrap runs.
                daemon.verify { JamiService.setAccountActive(account.accountId, true) }
            }
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    @Test
    fun emptyHistoryPagesStillUpdateConversationPermissions() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("conversation", Conversation.Mode.InvitesOnly)
        doReturn(account).`when`(service).getAccount("account")
        val updates = conversation.permissions.test()

        service.swarmLoaded(1, "account", "conversation", emptyList(), setOf("textReply", "reaction"))
        updates.awaitCount(1).assertValue(setOf("textReply", "reaction"))
        service.swarmLoaded(2, "account", "conversation", emptyList(), emptySet())
        updates.awaitCount(2).assertValues(setOf("textReply", "reaction"), emptySet())
    }

    @Test
    fun swarmLoadedEmitsUndownloadedTransfersWithoutEmittingFinishedHistory() {
        val existingFile = File.createTempFile("jami-history", ".bin").apply { writeText("data") }
        try {
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            val profiles = mock(VCardService::class.java)
            doReturn(Profile.EMPTY_PROFILE_SINGLE).`when`(profiles).loadConversationProfile(anyMap())
            val infoProvider = FileTransferInfoProvider { _, _, fileId ->
                when (fileId) {
                    "file-finished" -> FileTransferInfo(existingFile.absolutePath, 4L, 4L, 0)
                    else -> FileTransferInfo(null, 0L, 0L, 3)
                }
            }
            val accountService = spy(AccountService(
                executor,
                mock(HistoryService::class.java),
                mock(DeviceRuntimeService::class.java),
                profiles,
                infoProvider
            ))
            val account = listAccount()
            val peer = "a".repeat(40)
            val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
            doReturn(account).`when`(accountService).getAccount("account")

            val emitted = accountService.dataTransfers.test()
            accountService.swarmLoaded(
                1,
                "account",
                "conversation",
                listOf(
                    SwarmMessageData(
                        id = "msg-finished",
                        type = "application/data-transfer+json",
                        linearizedParent = "",
                        body = mapOf(
                            "author" to peer,
                            "displayName" to "done.bin",
                            "fileId" to "file-finished",
                            "totalSize" to "4",
                            "timestamp" to "100"
                        ),
                        reactions = emptyList(),
                        editions = emptyList(),
                        status = emptyMap()
                    ),
                    SwarmMessageData(
                        id = "msg-pending",
                        type = "application/data-transfer+json",
                        linearizedParent = "msg-finished",
                        body = mapOf(
                            "author" to peer,
                            "displayName" to "pending.bin",
                            "fileId" to "file-pending",
                            "totalSize" to "1024",
                            "timestamp" to "200"
                        ),
                        reactions = emptyList(),
                        editions = emptyList(),
                        status = emptyMap()
                    )
                ),
                setOf("file")
            )

            val finished = conversation.getMessage("msg-finished") as DataTransfer
            val pending = conversation.getMessage("msg-pending") as DataTransfer
            assertEquals(Interaction.TransferStatus.TRANSFER_FINISHED, finished.transferStatus)
            assertEquals(Interaction.TransferStatus.FILE_AVAILABLE, pending.transferStatus)
            emitted.assertValueCount(1)
            assertSame(pending, emitted.values().single())
            emitted.cancel()
        } finally {
            existingFile.delete()
        }
    }

    @Test
    fun swarmLoadedSkipsOutgoingLookupErrorsAndExistingFiles() {
        val existingFile = File.createTempFile("jami-existing", ".bin").apply { writeText("data") }
        try {
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            doAnswer {
                it.getArgument<Runnable>(0).run()
                null
            }.`when`(executor).schedule(any(Runnable::class.java), org.mockito.ArgumentMatchers.anyLong(), any(TimeUnit::class.java))
            val profiles = mock(VCardService::class.java)
            doReturn(Profile.EMPTY_PROFILE_SINGLE).`when`(profiles).loadConversationProfile(anyMap())
            val infoProvider = FileTransferInfoProvider { _, _, fileId ->
                when (fileId) {
                    "file-unknown" -> FileTransferInfo(null, 0L, 0L, 1)
                    "file-io" -> FileTransferInfo(null, 0L, 0L, 2)
                    "file-throw" -> throw IllegalStateException("lookup failure")
                    "file-exists-on-err" -> FileTransferInfo(existingFile.absolutePath, 0L, 0L, 3)
                    else -> FileTransferInfo(null, 0L, 0L, 3)
                }
            }
            val accountService = spy(AccountService(
                executor,
                mock(HistoryService::class.java),
                mock(DeviceRuntimeService::class.java),
                profiles,
                infoProvider
            ))
            val selfId = "b".repeat(40)
            val peerId = "a".repeat(40)
            val account = Account(
                "account",
                mapOf(
                    ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI,
                    ConfigKey.ACCOUNT_USERNAME.key to selfId
                ),
                emptyList(),
                mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
            )
            val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
            doReturn(account).`when`(accountService).getAccount("account")

            fun transferMsg(id: String, parent: String, author: String, fileId: String) = SwarmMessageData(
                id = id,
                type = "application/data-transfer+json",
                linearizedParent = parent,
                body = mapOf(
                    "author" to author,
                    "displayName" to "$fileId.bin",
                    "fileId" to fileId,
                    "totalSize" to "512",
                    "timestamp" to "100"
                ),
                reactions = emptyList(),
                editions = emptyList(),
                status = emptyMap()
            )

            val emitted = accountService.dataTransfers.test()
            accountService.swarmLoaded(
                2,
                "account",
                "conversation",
                listOf(
                    transferMsg("m-outgoing", "", selfId, "file-outgoing"),
                    transferMsg("m-unknown", "m-outgoing", peerId, "file-unknown"),
                    transferMsg("m-io", "m-unknown", peerId, "file-io"),
                    transferMsg("m-throw", "m-io", peerId, "file-throw"),
                    transferMsg("m-exists", "m-throw", peerId, "file-exists-on-err"),
                    transferMsg("m-pending", "m-exists", peerId, "file-pending")
                ),
                setOf("file")
            )

            val pending = conversation.getMessage("m-pending") as DataTransfer
            emitted.assertValueCount(1)
            assertSame(pending, emitted.values().single())
            emitted.cancel()
        } finally {
            existingFile.delete()
        }
    }

    @Test
    fun membershipChangesRefreshDaemonPermissions() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("conversation", Conversation.Mode.InvitesOnly)
        doReturn(account).`when`(service).getAccount("account")
        val permissions = mock(StringVect::class.java)
        doReturn(1).`when`(permissions).size
        doReturn("textReply").`when`(permissions).get(0)
        mockStatic(JamiService::class.java).use { daemon ->
            daemon.`when`<StringVect> { JamiService.getConversationPermissions("account", "conversation") }
                .thenReturn(permissions)
            AccountService::class.java.getDeclaredMethod(
                "conversationMemberEventNow", String::class.java, String::class.java, String::class.java,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }.invoke(service, "account", "conversation", "a".repeat(40), 0)

            conversation.permissions.test().assertValue(setOf("textReply"))
            daemon.verify { JamiService.getConversationPermissions("account", "conversation") }
        }
    }

    @Test
    fun messagingOperationsRequireTheirOwnPermissionBeforeCallingNativeCode() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("conversation", Conversation.Mode.Feed)
        val transfer = DataTransfer("file", "account", "a".repeat(40), "file.txt", true, 0L, 1L, 0L)
            .apply { setSwarmInfo("conversation", "file-message", null) }
        conversation.addSwarmElement(transfer, false)
        doReturn(account).`when`(service).getAccount("account")
        mockStatic(JamiService::class.java).use { daemon ->
            val operations = listOf(
                Triple("text", null, 0),
                Triple("textReply", "post", 0),
                Triple("reaction", "post", 2),
                Triple("edit", "post", 1),
                Triple("delete", "post", 1),
                Triple("deleteFile", "file-message", 1)
            )
            for ((permission, target, flag) in operations) {
                val text = if (permission.startsWith("delete")) "" else "message"
                conversation.setPermissions(emptySet())
                assertThrows(SecurityException::class.java) {
                    service.sendConversationMessage("account", conversation.uri, text, target, flag)
                }
                daemon.verifyNoInteractions()
                conversation.setPermissions(setOf(permission))
                service.sendConversationMessage("account", conversation.uri, text, target, flag)
                daemon.verify { JamiService.sendMessage("account", "conversation", text, target.orEmpty(), flag) }
                daemon.clearInvocations()
            }
        }
    }

    @Test
    fun filePublishingAndRepliesAreCheckedBeforeCallingNativeCode() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("conversation", Conversation.Mode.Feed)
        val file = File("file.txt")
        conversation.setPermissions(setOf("fileReply"))
        mockStatic(JamiService::class.java).use { daemon ->
            assertThrows(SecurityException::class.java) { service.sendFile(conversation, file) }
            daemon.verifyNoInteractions()
            service.sendFile(conversation, file, "post")
            daemon.verify { JamiService.sendFile("account", "conversation", file.absolutePath, file.name, "post") }
        }
    }

    @Test
    fun historyEventsPreserveContactAddedDate() {
        val parser = AccountService::class.java.getDeclaredMethod(
            "getInteraction", Account::class.java, Conversation::class.java, Map::class.java
        ).apply { isAccessible = true }
        val peer = "a".repeat(40)
        for (added in listOf(null, 1700000000123L)) {
            val account = Account("account",
                mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
                emptyList(), mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
            val contact = account.getContactFromCache(Uri.fromId(peer))
            added?.let { contact.updateDates(mapOf("addedMs" to it.toString())) }
            val conversation = account.newSwarm("conversation", Conversation.Mode.OneToOne)
            conversation.addContact(contact, MemberRole.MEMBER)
            for (type in listOf("initial", "member")) {
                val message = mapOf(
                    "id" to "message", "type" to type, "author" to peer,
                    "timestamp" to "1700000100", "invited" to peer, "uri" to peer, "action" to "join"
                )
                val event = parser.invoke(service, account, conversation, message) as ContactEvent

                assertEquals(1700000100000L, event.timestamp)
                assertSame(contact, event.contact)
                assertEquals(added, contact.addedDate?.time)
                assertNull(contact.removedDate)
                assertEquals(
                    if (type == "initial") ContactEvent.Event.INVITED else ContactEvent.Event.ADDED,
                    event.event
                )
            }
        }
    }

    @Test
    fun invitationsDecodeFeedAndPreserveExistingDefaults() {
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")).apply { setHistoryLoaded() }
        doReturn(account).`when`(service).getAccount("account")
        for ((mode, expected) in listOf(
            "5" to Conversation.Mode.Feed,
            "2" to Conversation.Mode.InvitesOnly,
            null to Conversation.Mode.OneToOne
        )) {
            val conversationId = "conversation-$mode"
            val metadata = mutableMapOf("from" to "a".repeat(40), "received" to "1700000000")
            mode?.let { metadata["mode"] = it }

            service.conversationRequestReceived("account", conversationId, metadata)

            val request = account.getPendingSubject()
                .flatMapIterable { it }
                .filter { it.uri.rawRingId == conversationId }
                .firstOrError()
                .timeout(3, TimeUnit.SECONDS)
                .blockingGet()
            assertEquals(Conversation.Mode.Request, request.mode.blockingFirst())
            assertEquals(expected, request.requestMode)
            assertEquals(expected, request.request!!.mode)
        }
    }

    @Test
    fun leftFeedBecomesJoinableOnlyAfterItsSubscribedRowIsRemoved() {
        val callbacks = queueConversationCallbacks()
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")).apply { setHistoryLoaded() }
        val feed = account.newSwarm("feed", Conversation.Mode.Feed)
        account.conversationStarted(feed)
        doReturn(account).`when`(service).getAccount("account")
        val pending = account.getPendingSubject().map { it to account.getSwarm("feed") }.test()

        service.conversationRemoved("account", "feed")
        service.conversationRequestReceived("account", "feed", feedInvitation)

        pending.assertValueCount(1)
        callbacks.triggerActions()

        val (requests, subscribed) = pending.values().last()
        assertNull(subscribed)
        val request = requests.single()
        assertSame(request, account.getByUri(feed.uri))
        assertEquals(Conversation.Mode.Request, request.mode.blockingFirst())
        assertEquals(listOf(request), requests.filter(ConversationFilter.Feeds::matches))
        assertEquals(emptyList<Conversation>(), requests.filter(ConversationFilter.Groups::matches))
        assertEquals(1700000000000L, request.request!!.timestamp)
        account.getConversationsSubject(true).test().assertValue(emptyList())
        pending.dispose()
    }

    @Test
    fun queuedReadinessCannotConsumeTheRetainedInvitationAndTheFeedCanRejoin() {
        val callbacks = queueConversationCallbacks()
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")).apply { setHistoryLoaded() }
        val feed = account.newSwarm("feed", Conversation.Mode.Feed)
        account.conversationStarted(feed)
        doReturn(account).`when`(service).getAccount("account")
        mockStatic(JamiService::class.java).use { daemon ->
            stubReadyFeed(daemon, feed)

            service.conversationReady("account", "feed")
            service.conversationRemoved("account", "feed")
            service.conversationRequestReceived("account", "feed", feedInvitation)
            callbacks.triggerActions()

            val invitation = account.getPending().single()
            assertEquals(Conversation.Mode.Feed, invitation.effectiveMode)
            service.acceptTrustRequest("account", invitation.uri)
            daemon.verify { JamiService.acceptConversationRequest("account", "feed") }
            stubReadyFeed(daemon, invitation)
            service.conversationReady("account", "feed")
            callbacks.triggerActions()

            assertSame(invitation, account.getSwarm("feed"))
            assertEquals(Conversation.Mode.Feed, invitation.mode.blockingFirst())
            assertNull(invitation.request)
            assertEquals(emptyList<Conversation>(), account.getPending().toList())
            account.getConversationsSubject(true).test().assertValue(listOf(invitation))
        }
    }

    @Test
    fun dismissingAQueuedFeedInvitationDoesNotLeaveItJoinable() {
        val callbacks = queueConversationCallbacks()
        val account = Account("account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")).apply { setHistoryLoaded() }
        doReturn(account).`when`(service).getAccount("account")

        service.conversationRequestReceived("account", "feed", feedInvitation)
        service.conversationRequestDeclined("account", "feed")
        callbacks.triggerActions()

        assertNull(account.getByUri(Uri(Uri.SWARM_SCHEME, "feed")))
        account.getPendingSubject().test().assertValue(emptyList())
    }

    private val feedInvitation = mapOf(
        "from" to "a".repeat(40), "received" to "1700000000", "mode" to "5"
    )

    private fun stubReadyFeed(daemon: MockedStatic<JamiService>, conversation: Conversation) {
        val info = mock(StringMap::class.java)
        doReturn(hashMapOf("mode" to "5")).`when`(info).toNativeFromUtf8()
        val members = mock(VectMap::class.java)
        doReturn(emptyList<StringMap>().iterator()).`when`(members).iterator()
        daemon.`when`<StringMap> { JamiService.conversationInfos("account", "feed") }.thenReturn(info)
        daemon.`when`<VectMap> { JamiService.getConversationMembers("account", "feed") }.thenReturn(members)
        daemon.`when`<StringVect> { JamiService.getConversationPermissions("account", "feed") }
            .thenReturn(mock(StringVect::class.java))
        doReturn(Single.just(conversation)).`when`(service).loadMore(conversation, 8)
        doReturn(Single.just(conversation)).`when`(service).loadMore(conversation, 2)
    }
}
