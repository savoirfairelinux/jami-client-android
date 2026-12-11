package net.jami.conversation

import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.SingleSubject
import net.jami.model.Conversation
import net.jami.model.Error
import net.jami.model.Settings
import net.jami.model.Uri
import net.jami.services.*
import net.jami.utils.Log
import org.junit.After
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.io.File

class ConversationMessagingErrorTest {
    @After
    fun tearDown() {
        RxJavaPlugins.reset()
    }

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
    fun sendFileResolvesViaFacadeWithoutHistoryReloadAndSurvivesTeardown() {
        Log.injectLogService(mock(LogService::class.java))
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        val facade = mock(ConversationFacade::class.java) { invocation ->
            if (invocation.method.name == "enqueueOutgoing") {
                invocation.getArgument<Completable>(0)
            } else {
                Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val preferences = mock(PreferencesService::class.java)
        `when`(preferences.settings).thenReturn(
            Settings(false, false, false, false, false, false, false, false, false)
        )
        val uri = Uri(Uri.SWARM_SCHEME, "conversation")
        val conversation = Conversation("account", uri, Conversation.Mode.OneToOne)
        val resolvedSubject = SingleSubject.create<Conversation>()
        val file = File("shared.txt")
        `when`(facade.getAccountSubject("account")).thenReturn(Single.never())
        `when`(facade.resolveConversation("account", uri)).thenReturn(resolvedSubject)
        `when`(facade.sendFile(conversation, uri, file, null)).thenReturn(Completable.complete())

        val presenter = ConversationPresenter(
            mock(ContactService::class.java), mock(AccountService::class.java),
            mock(HardwareService::class.java), facade, mock(VCardService::class.java),
            mock(DeviceRuntimeService::class.java), mock(CollaborationService::class.java),
            preferences, Schedulers.trampoline()
        )
        val view = mock(ConversationView::class.java)
        presenter.bindView(view)
        presenter.init(uri, "account")

        presenter.sendFile(file)
        presenter.unbindView()
        presenter.onDestroy()

        resolvedSubject.onSuccess(conversation)

        verify(facade).sendFile(conversation, uri, file, null)
        verify(facade, never()).loadConversationHistory(conversation)
    }
}
