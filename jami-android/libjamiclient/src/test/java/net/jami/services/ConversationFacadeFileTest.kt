package net.jami.services

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.processors.PublishProcessor
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.CompletableSubject
import net.jami.daemon.JamiService
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.model.Conversation
import net.jami.model.Uri
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.utils.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Answers
import org.mockito.Mockito.*
import org.mockito.stubbing.Answer
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class ConversationFacadeFileTest {
    @get:Rule val temporary = TemporaryFolder()

    private val noEvents = Answer<Any?> { invocation ->
        when (invocation.method.returnType) {
            Observable::class.java -> Observable.never<Any>()
            Flowable::class.java -> Flowable.never<Any>()
            else -> Answers.RETURNS_DEFAULTS.answer(invocation)
        }
    }

    @Test
    fun failedFileMoveIsReportedAndNeverQueuedToTheDaemon() {
        Log.injectLogService(mock(LogService::class.java))
        val accounts = mock(AccountService::class.java, noEvents)
        val runtime = mock(DeviceRuntimeService::class.java)
        val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "conversation"), Conversation.Mode.OneToOne)
        conversation.setPermissions(setOf("file"))
        val input = temporary.newFile("source.txt").apply { writeText("contents") }
        `when`(runtime.getNewConversationPath("account", "conversation", input.name))
            .thenReturn(File(temporary.root, "missing/destination.txt"))
        val facade = ConversationFacade(
            mock(HistoryService::class.java), mock(CallService::class.java, noEvents), accounts,
            mock(ContactService::class.java), mock(NotificationService::class.java),
            mock(HardwareService::class.java), runtime, mock(PreferencesService::class.java)
        )
        clearInvocations(accounts)

        facade.sendFile(conversation, Uri.fromId("a".repeat(40)), input).test()
            .assertError(IllegalStateException::class.java)

        assertTrue(input.exists())
        verifyNoInteractions(accounts)
    }

    @Test
    fun nonSwarmFileSendFailsExplicitlyWithoutPreparingDestination() {
        Log.injectLogService(mock(LogService::class.java))
        val account = Account(
            "account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_SIP),
            emptyList(),
            emptyMap()
        )
        val contactUri = Uri.fromString("sip:alice@example.com")
        val legacy = account.getByKey(contactUri)
        val accounts = mock(AccountService::class.java, noEvents)
        val runtime = mock(DeviceRuntimeService::class.java)
        val facade = ConversationFacade(
            mock(HistoryService::class.java), mock(CallService::class.java, noEvents), accounts,
            mock(ContactService::class.java), mock(NotificationService::class.java),
            mock(HardwareService::class.java), runtime, mock(PreferencesService::class.java)
        )
        clearInvocations(accounts)

        val directFile = temporary.newFile("direct.txt").apply { writeText("payload") }
        facade.sendFile(legacy, contactUri, directFile).test()
            .assertError(IllegalStateException::class.java)

        assertTrue(directFile.exists())
        verifyNoInteractions(runtime, accounts)
    }

    @Test
    fun concurrentSameNameSendsReserveDistinctDestinationsAtomically() {
        Log.injectLogService(mock(LogService::class.java))
        val destDir = temporary.newFolder("dest")
        val sentPaths = Collections.synchronizedList(mutableListOf<File>())
        val accounts = mock(AccountService::class.java) { invocation ->
            when {
                invocation.method.name == "sendFile" -> {
                    sentPaths.add(invocation.getArgument(1))
                    Unit
                }
                invocation.method.returnType == Observable::class.java -> Observable.never<Any>()
                invocation.method.returnType == Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val runtime = mock(DeviceRuntimeService::class.java) { invocation ->
            if (invocation.method.name == "getConversationPath") {
                File(destDir, invocation.getArgument<String>(2))
            } else {
                Answers.CALLS_REAL_METHODS.answer(invocation)
            }
        }
        val facade = ConversationFacade(
            mock(HistoryService::class.java), mock(CallService::class.java, noEvents), accounts,
            mock(ContactService::class.java), mock(NotificationService::class.java),
            mock(HardwareService::class.java), runtime, mock(PreferencesService::class.java)
        )
        val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "conversation"), Conversation.Mode.OneToOne)
        conversation.setPermissions(setOf("file"))
        val first = File(temporary.newFolder("src1"), "image.jpg").apply { writeText("first-payload") }
        val second = File(temporary.newFolder("src2"), "image.jpg").apply { writeText("second-payload") }

        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(first, second).map { source ->
                pool.submit<Throwable?> {
                    ready.countDown()
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    facade.sendFile(conversation, conversation.uri, source).blockingAwait()
                    null
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(2, sentPaths.size)
        assertEquals(setOf("image.jpg", "1_image.jpg"), sentPaths.map { it.name }.toSet())
        assertEquals(setOf("first-payload", "second-payload"), sentPaths.map { it.readText() }.toSet())
    }

    @Test
    fun enqueueOutgoingContinuesAfterDownstreamDisposesAndRemovesCompletedDisposables() {
        Log.injectLogService(mock(LogService::class.java))
        val facade = ConversationFacade(
            mock(HistoryService::class.java),
            mock(CallService::class.java, noEvents),
            mock(AccountService::class.java, noEvents),
            mock(ContactService::class.java),
            mock(NotificationService::class.java),
            mock(HardwareService::class.java),
            mock(DeviceRuntimeService::class.java),
            mock(PreferencesService::class.java)
        )
        val bag = ConversationFacade::class.java.getDeclaredField("mDisposableBag").apply {
            isAccessible = true
        }.get(facade) as CompositeDisposable
        val baseline = bag.size()

        val upstream = CompletableSubject.create()
        var completed = false
        val observer = facade.enqueueOutgoing(upstream.doOnComplete { completed = true }).test()
        assertEquals(baseline + 1, bag.size())

        observer.dispose()
        assertTrue(upstream.hasObservers())
        assertFalse(completed)

        upstream.onComplete()
        assertTrue(completed)
        assertEquals(baseline, bag.size())

        facade.enqueueOutgoing(Completable.complete()).test().assertComplete()
        assertEquals(baseline, bag.size())
    }

    @Test
    fun resolveConversationUpgradesLegacyContactWithoutLoadingHistory() {
        Log.injectLogService(mock(LogService::class.java))
        val accounts = mock(AccountService::class.java, noEvents)
        val account = Account(
            "account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
            emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        val contactUri = Uri.fromId("a".repeat(40))
        account.addContact(contactUri.rawRingId, true)
        val contact = account.getContactFromCache(contactUri)
        val legacy = Conversation("account", contact)
        val swarm = account.newSwarm("swarm-id", Conversation.Mode.OneToOne)
        contact.setConversationUri(swarm.uri)
        account.loadedSubject.onComplete()
        swarm.lastElementLoadedSubject.onSuccess(Completable.complete())

        `when`(accounts.getAccountSingle("account")).thenReturn(Single.just(account))
        `when`(accounts.getConversationByUri(account, contactUri)).thenReturn(Single.just(legacy))

        val facade = ConversationFacade(
            mock(HistoryService::class.java),
            mock(CallService::class.java, noEvents),
            accounts,
            mock(ContactService::class.java),
            mock(NotificationService::class.java),
            mock(HardwareService::class.java),
            mock(DeviceRuntimeService::class.java),
            mock(PreferencesService::class.java)
        )
        clearInvocations(accounts)
        `when`(accounts.getAccountSingle("account")).thenReturn(Single.just(account))
        `when`(accounts.getConversationByUri(account, contactUri)).thenReturn(Single.just(legacy))

        val resolved = facade.resolveConversation("account", contactUri).blockingGet()

        assertEquals(swarm, resolved)
        verify(accounts, never()).loadMore(swarm)
    }

    @Test
    fun autoAcceptsAllAvailableTransfersEmittedInABurst() {
        Log.injectLogService(mock(LogService::class.java))
        val account = Account(
            "account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
            emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        val conversation = account.newSwarm("swarm-id", Conversation.Mode.OneToOne)
        val transfers = PublishProcessor.create<DataTransfer>()
        val acceptedIds = Collections.synchronizedList(mutableListOf<String>())
        val count = 160
        val latch = CountDownLatch(count)
        val accounts = mock(AccountService::class.java) { invocation ->
            when {
                invocation.method.name == "getDataTransfers" -> transfers
                invocation.method.name == "getAccount" -> account
                invocation.method.name == "acceptFileTransfer" -> {
                    acceptedIds.add(invocation.getArgument(1))
                    latch.countDown()
                    null
                }
                invocation.method.returnType == Observable::class.java -> Observable.never<Any>()
                invocation.method.returnType == Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val prefs = mock(PreferencesService::class.java)
        `when`(prefs.getMaxFileAutoAccept("account")).thenReturn(Int.MAX_VALUE)

        ConversationFacade(
            mock(HistoryService::class.java),
            mock(CallService::class.java, noEvents),
            accounts,
            mock(ContactService::class.java),
            mock(NotificationService::class.java),
            mock(HardwareService::class.java),
            mock(DeviceRuntimeService::class.java),
            prefs
        )

        repeat(count) { index ->
            val transfer = DataTransfer(
                "file-$index",
                "account",
                "a".repeat(40),
                "photo-$index.jpg",
                false,
                index.toLong(),
                150L * 1024 * 1024,
                0
            ).apply {
                this.conversation = conversation
                transferStatus = TransferStatus.FILE_AVAILABLE
            }
            transfers.onNext(transfer)
        }

        assertTrue("Expected all $count transfers to be auto-accepted, got ${acceptedIds.size}",
            latch.await(5, TimeUnit.SECONDS))
        assertEquals(count, acceptedIds.size)
    }

    @Test
    fun cancelAndDeleteInvalidateQueuedAutomaticDownloadsBeforeDaemonExecution() {
        Log.injectLogService(mock(LogService::class.java))
        val queue = ArrayDeque<Runnable>()
        val executor = mock(ScheduledExecutorService::class.java)
        doAnswer { queue.addLast(it.getArgument(0)); null }.`when`(executor).execute(any(Runnable::class.java))
        val runtime = mock(DeviceRuntimeService::class.java)
        `when`(runtime.getNewConversationPath(anyString(), anyString(), anyString()))
            .thenAnswer { File(temporary.root, it.getArgument<String>(2)) }
        val account = Account("account", mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
            emptyList(), mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED"))
        val conversation = account.newSwarm("swarm-id", Conversation.Mode.OneToOne)
        val transfers = PublishProcessor.create<DataTransfer>()
        val accounts = spy(AccountService(executor, mock(HistoryService::class.java), runtime, mock(VCardService::class.java)))
        doReturn(account).`when`(accounts).getAccount("account")
        doReturn(transfers).`when`(accounts).dataTransfers
        val prefs = mock(PreferencesService::class.java)
        val suppressed = mutableSetOf<String>()
        `when`(prefs.getMaxFileAutoAccept("account")).thenReturn(Int.MAX_VALUE)
        `when`(prefs.isAutoAcceptSuppressed(anyString(), anyString())).thenAnswer { suppressed.contains(it.getArgument<String>(1)) }
        doAnswer { suppressed.add(it.getArgument(1)); null }.`when`(prefs).suppressAutoAccept(anyString(), anyString())
        doAnswer { suppressed.remove(it.getArgument<String>(1)); null }.`when`(prefs)
            .clearAutoAcceptSuppression(anyString(), anyString())
        fun incoming(id: String) = DataTransfer(id, "account", "a".repeat(40), "$id.bin", false, 1L, 1024L, 0).apply {
            this.conversation = conversation
            setSwarmInfo("swarm-id", "msg-$id", null)
            transferStatus = TransferStatus.FILE_AVAILABLE
        }
        RxJavaPlugins.setComputationSchedulerHandler { Schedulers.trampoline() }
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        try {
            val facade = ConversationFacade(mock(HistoryService::class.java), mock(CallService::class.java, noEvents),
                accounts, mock(ContactService::class.java), mock(NotificationService::class.java),
                mock(HardwareService::class.java), runtime, prefs)
            `when`(runtime.getNewConversationPath("account", "swarm-id", "preparing.bin")).thenAnswer {
                facade.cancelFileTransfer("account", conversation.uri, "msg-preparing", "preparing")
                File(temporary.root, "preparing.bin")
            }
            val deleted = incoming("deleted")
            val localCopy = temporary.newFile("local-copy")
            deleted.daemonPath = localCopy
            transfers.onNext(incoming("canceled"))
            transfers.onNext(deleted)
            transfers.onNext(incoming("allowed"))
            transfers.onNext(incoming("preparing"))
            assertEquals(4, queue.size)
            facade.cancelFileTransfer("account", conversation.uri, "msg-canceled", "canceled")
            facade.deleteConversationFile(conversation, deleted)
            assertTrue("Cleanup must wait for daemon cancellation", localCopy.exists())
            conversation.addSwarmElement(incoming("canceled"), false)
            facade.acceptFileTransfer("account", conversation.uri, "msg-canceled", "deleted")
            assertTrue(suppressed.contains("deleted"))
            mockStatic(JamiService::class.java).use { daemon ->
                while (queue.isNotEmpty()) queue.removeFirst().run()
                assertFalse(localCopy.exists())
                daemon.verify { JamiService.downloadFile("account", "swarm-id", "msg-allowed", "allowed",
                    File(temporary.root, "allowed.bin").absolutePath) }
                for (id in listOf("canceled", "deleted", "preparing")) {
                    daemon.verify { JamiService.cancelDataTransfer("account", "swarm-id", id) }
                    daemon.verify({ JamiService.downloadFile("account", "swarm-id", "msg-$id", id,
                        File(temporary.root, "$id.bin").absolutePath) }, never())
                }
                facade.acceptFileTransfer("account", conversation.uri, "msg-canceled", "canceled")
                assertEquals(setOf("deleted", "preparing"), suppressed)
                queue.removeFirst().run()
                daemon.verify { JamiService.downloadFile("account", "swarm-id", "msg-canceled", "canceled",
                    File(temporary.root, "canceled.bin").absolutePath) }
            }
        } finally {
            RxJavaPlugins.reset()
        }
    }

    @Test
    fun deletedCanceledAndOutgoingTransfersAreNotAutoAccepted() {
        Log.injectLogService(mock(LogService::class.java))
        val account = Account(
            "account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
            emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        val conversation = account.newSwarm("swarm-id", Conversation.Mode.OneToOne)
        val transfers = PublishProcessor.create<DataTransfer>()
        val suppressed = Collections.synchronizedSet(mutableSetOf<String>())
        val acceptedIds = Collections.synchronizedList(mutableListOf<String>())
        val allowedLatch = CountDownLatch(1)
        val accounts = mock(AccountService::class.java) { invocation ->
            when {
                invocation.method.name == "getDataTransfers" -> transfers
                invocation.method.name == "getAccount" -> account
                invocation.method.name == "acceptFileTransfer" -> {
                    acceptedIds.add(invocation.getArgument(1))
                    allowedLatch.countDown()
                    null
                }
                invocation.method.returnType == Observable::class.java -> Observable.never<Any>()
                invocation.method.returnType == Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val prefs = mock(PreferencesService::class.java)
        `when`(prefs.getMaxFileAutoAccept("account")).thenReturn(Int.MAX_VALUE)
        `when`(prefs.isAutoAcceptSuppressed(anyString(), anyString())).thenAnswer {
            suppressed.contains(it.getArgument<String>(1))
        }
        doAnswer {
            suppressed.add(it.getArgument<String>(1))
            null
        }.`when`(prefs).suppressAutoAccept(anyString(), anyString())

        val facade = ConversationFacade(
            mock(HistoryService::class.java),
            mock(CallService::class.java, noEvents),
            accounts,
            mock(ContactService::class.java),
            mock(NotificationService::class.java),
            mock(HardwareService::class.java),
            mock(DeviceRuntimeService::class.java),
            prefs
        )

        val deletedTransfer = DataTransfer("file-deleted", "account", "a".repeat(40), "deleted.bin", false, 1L, 1024L, 0).apply {
            this.conversation = conversation
            transferStatus = TransferStatus.TRANSFER_FINISHED
        }
        facade.deleteConversationFile(conversation, deletedTransfer)
        facade.cancelFileTransfer("account", conversation.uri, "msg-canceled", "file-canceled")

        assertTrue(suppressed.contains("file-deleted"))
        assertTrue(suppressed.contains("file-canceled"))

        val incomingDeleted = DataTransfer("file-deleted", "account", "a".repeat(40), "deleted.bin", false, 1L, 1024L, 0).apply {
            this.conversation = conversation
            transferStatus = TransferStatus.FILE_AVAILABLE
        }
        val incomingCanceled = DataTransfer("file-canceled", "account", "a".repeat(40), "canceled.bin", false, 2L, 1024L, 0).apply {
            this.conversation = conversation
            transferStatus = TransferStatus.FILE_AVAILABLE
        }
        val outgoing = DataTransfer("file-outgoing", "account", "b".repeat(40), "sent.bin", true, 3L, 1024L, 0).apply {
            this.conversation = conversation
            transferStatus = TransferStatus.FILE_AVAILABLE
        }
        val incomingAllowed = DataTransfer("file-allowed", "account", "a".repeat(40), "ok.bin", false, 4L, 1024L, 0).apply {
            this.conversation = conversation
            transferStatus = TransferStatus.FILE_AVAILABLE
        }

        transfers.onNext(incomingDeleted)
        transfers.onNext(incomingCanceled)
        transfers.onNext(outgoing)
        transfers.onNext(incomingAllowed)

        assertTrue(allowedLatch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("file-allowed"), acceptedIds)
    }
}
