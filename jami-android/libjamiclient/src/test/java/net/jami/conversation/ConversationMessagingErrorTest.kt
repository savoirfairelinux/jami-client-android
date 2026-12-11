package net.jami.conversation

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.SingleSubject
import net.jami.model.Account
import net.jami.model.ConfigKey
import net.jami.model.Conversation
import net.jami.model.Error
import net.jami.model.Settings
import net.jami.model.Uri
import net.jami.services.*
import net.jami.utils.Log
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.io.File

class ConversationMessagingErrorTest {
    @Test
    fun sendsReportPermissionDenialsAndOtherFailuresToTheView() {
        Log.injectLogService(mock(LogService::class.java))
        val facade = mock(ConversationFacade::class.java)
        val presenter = ConversationPresenter(
            mock(ContactService::class.java), mock(AccountService::class.java),
            mock(HardwareService::class.java), facade, mock(VCardService::class.java),
            mock(DeviceRuntimeService::class.java), mock(CollaborationService::class.java),
            mock(PreferencesService::class.java), Schedulers.trampoline()
        )
        val conversation = Conversation("account", Uri(Uri.SWARM_SCHEME, "feed"), Conversation.Mode.Feed)
        ConversationPresenter::class.java.getDeclaredField("mConversation").apply {
            isAccessible = true
            set(presenter, conversation)
        }
        val view = mock(ConversationView::class.java)
        presenter.bindView(view)
        for ((failure, expected) in listOf(
            SecurityException("denied") to Error.PERMISSION_DENIED,
            IllegalStateException("unavailable") to Error.GENERIC_ERROR
        )) {
            `when`(facade.sendTextMessage(conversation, conversation.uri, "message", null))
                .thenReturn(Completable.error(failure))
            presenter.sendTextMessage("message")
            verify(view).displayErrorToast(expected)
        }
        presenter.onDestroy()
    }

    @Test
    fun inFlightFileSendCompletesAfterPresenterIsDestroyed() {
        Log.injectLogService(mock(LogService::class.java))
        val facade = mock(ConversationFacade::class.java)
        val accounts = mock(AccountService::class.java)
        val preferences = mock(PreferencesService::class.java)
        `when`(preferences.settings).thenReturn(
            Settings(false, false, false, false, false, false, false, false, false)
        )
        val uri = Uri(Uri.SWARM_SCHEME, "conversation")
        val account = Account(
            "account", emptyMap(), emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        val conversation = Conversation("account", uri, Conversation.Mode.OneToOne)
        val historySubject = SingleSubject.create<Conversation>()
        val fileSubject = SingleSubject.create<File>()
        val file = File("shared.txt")
        `when`(facade.getAccountSubject("account")).thenReturn(Single.just(account))
        `when`(accounts.getConversationByUri(account, uri)).thenReturn(Single.just(conversation))
        `when`(facade.loadConversationHistory(conversation)).thenReturn(historySubject)
        `when`(facade.sendFile(conversation, uri, file, null)).thenReturn(Completable.complete())

        val presenter = ConversationPresenter(
            mock(ContactService::class.java), accounts,
            mock(HardwareService::class.java), facade, mock(VCardService::class.java),
            mock(DeviceRuntimeService::class.java), mock(CollaborationService::class.java),
            preferences, Schedulers.trampoline()
        )
        val view = mock(ConversationView::class.java)
        presenter.bindView(view)
        presenter.init(uri, "account")

        val observer = presenter.sendFile(fileSubject, null).test()
        presenter.unbindView()
        presenter.onDestroy()

        fileSubject.onSuccess(file)
        historySubject.onSuccess(conversation)

        observer.assertComplete()
        verify(facade).sendFile(conversation, uri, file, null)
    }
}
