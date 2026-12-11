package net.jami.services

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.subjects.CompletableSubject
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.model.Conversation
import net.jami.model.Uri
import net.jami.utils.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.*
import org.mockito.Answers
import org.mockito.stubbing.Answer
import java.io.File

class ConversationFacadeFileTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun failedFileMoveIsReportedAndNeverQueuedToTheDaemon() {
        Log.injectLogService(mock(LogService::class.java))
        val noEvents = Answer<Any?> { invocation ->
            when (invocation.method.returnType) {
                Observable::class.java -> Observable.never<Any>()
                Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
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
    fun enqueueOutgoingContinuesAfterDownstreamDisposes() {
        Log.injectLogService(mock(LogService::class.java))
        val noEvents = Answer<Any?> { invocation ->
            when (invocation.method.returnType) {
                Observable::class.java -> Observable.never<Any>()
                Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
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
        val upstream = CompletableSubject.create()
        var completed = false
        val observer = facade.enqueueOutgoing(upstream.doOnComplete { completed = true }).test()

        observer.dispose()
        assertTrue(upstream.hasObservers())
        assertFalse(completed)

        upstream.onComplete()
        assertTrue(completed)
    }

    @Test
    fun resolveConversationUpgradesLegacyContactWithoutLoadingHistory() {
        Log.injectLogService(mock(LogService::class.java))
        val noEvents = Answer<Any?> { invocation ->
            when (invocation.method.returnType) {
                Observable::class.java -> Observable.never<Any>()
                Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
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
}
