package cx.ring.viewmodel

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri as AndroidUri
import cx.ring.fragments.ConversationThreadState
import cx.ring.services.SharedPreferencesServiceImpl.Companion.getConversationPreferences
import cx.ring.utils.ConversationPath
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import io.reactivex.rxjava3.subjects.SingleSubject
import net.jami.model.Conversation
import net.jami.model.Error
import net.jami.model.Uri
import net.jami.services.ConversationFacade
import net.jami.services.LogService
import net.jami.utils.Log
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Answers
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ConversationShareViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var facade: ConversationFacade
    private lateinit var model: ConversationShareViewModel
    private val conversationUri = Uri(Uri.SWARM_SCHEME, "conversation")
    private val path = ConversationPath("account", conversationUri)
    private lateinit var conversation: Conversation
    private var sendFile: ((Conversation, Uri, File, String?) -> Completable)? = null

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        context = RuntimeEnvironment.getApplication()
        getConversationPreferences(context, path.accountId, path.conversationUri).edit().clear().commit()
        conversation = Conversation("account", conversationUri, Conversation.Mode.OneToOne)
        facade = mock(ConversationFacade::class.java) { invocation ->
            when (invocation.method.name) {
                "enqueueOutgoing" -> invocation.getArgument<Completable>(0)
                "sendFile" -> checkNotNull(sendFile).invoke(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2),
                    invocation.getArgument(3)
                )
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        model = ConversationShareViewModel(context, facade, Schedulers.trampoline())
    }

    @After
    fun tearDown() {
        model.let {
            ConversationShareViewModel::class.java.getDeclaredMethod("onCleared").apply {
                isAccessible = true
                invoke(it)
            }
        }
        RxJavaPlugins.reset()
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("conversation-share-") })
    }

    @Test
    fun textFileAttachmentsWithClipTextAreSentAsFilesInsteadOfDraftText() {
        val vcf = temporary.newFile("contact.vcf").apply { writeText("BEGIN:VCARD\nFN:Alice\nEND:VCARD") }
        val resolved = SingleSubject.create<Conversation>()
        `when`(facade.resolveConversation("account", conversationUri)).thenReturn(resolved)
        val sentContents = mutableListOf<String>()
        sendFile = { conv, uri, file, replyTo ->
            assertEquals(conversation, conv)
            assertEquals(conversationUri, uri)
            assertNull(replyTo)
            Completable.fromAction {
                assertEquals("contact.vcf", file.name)
                sentContents.add(file.readText())
                Files.move(file.toPath(), File(temporary.root, "moved-contact.vcf").toPath())
            }
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/x-vcard"
            clipData = ClipData(
                "vcard",
                arrayOf("text/x-vcard"),
                ClipData.Item("BEGIN:VCARD\nFN:Alice\nEND:VCARD", null, AndroidUri.fromFile(vcf))
            )
        }

        model.handleShareIntent(path, intent)
        assertNull(model.consumePendingText(path))
        assertNull(
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )
        assertEquals(1, model.activeSendsFlow.value[path])

        resolved.onSuccess(conversation)

        assertNull(model.activeSendsFlow.value[path])
        assertEquals(listOf("BEGIN:VCARD\nFN:Alice\nEND:VCARD"), sentContents)
    }

    @Test
    fun multiShareWithIdenticalFilenamesIsolatesTempFilesAndSharesSingleResolution() {
        val first = File(temporary.newFolder("a"), "image.jpg").apply { writeText("first-image") }
        val second = File(temporary.newFolder("b"), "image.jpg").apply { writeText("second-image") }
        val resolved = SingleSubject.create<Conversation>()
        `when`(facade.resolveConversation("account", conversationUri)).thenReturn(resolved)
        val payloads = mutableListOf<String>()
        val sourcePaths = mutableSetOf<String>()
        var index = 0
        sendFile = { _, _, file, _ ->
            Completable.fromAction {
                assertEquals("image.jpg", file.name)
                sourcePaths.add(file.absolutePath)
                payloads.add(file.readText())
                Files.move(file.toPath(), File(temporary.root, "sent-${index++}.jpg").toPath())
            }
        }
        val clip = ClipData("images", arrayOf("image/jpeg"), ClipData.Item(AndroidUri.fromFile(first))).apply {
            addItem(ClipData.Item(AndroidUri.fromFile(second)))
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            clipData = clip
        }

        model.handleShareIntent(path, intent)
        assertEquals(2, model.activeSendsFlow.value[path])
        verify(facade, times(1)).resolveConversation("account", conversationUri)

        resolved.onSuccess(conversation)

        assertNull(model.activeSendsFlow.value[path])
        assertEquals(2, sourcePaths.size)
        assertEquals(listOf("first-image", "second-image"), payloads)
        verify(facade, times(1)).resolveConversation("account", conversationUri)
    }

    @Test
    fun sendFailuresAreBufferedByErrorKindUntilConsumed() {
        val first = temporary.newFile("denied.txt").apply { writeText("a") }
        val second = temporary.newFile("invalid.txt").apply { writeText("b") }
        `when`(facade.resolveConversation("account", conversationUri))
            .thenReturn(io.reactivex.rxjava3.core.Single.just(conversation))
        sendFile = { _, _, file, _ ->
            if (file.name == "denied.txt") Completable.error(SecurityException("denied"))
            else Completable.error(IOException("broken"))
        }

        model.sendUris(path, listOf(AndroidUri.fromFile(first), AndroidUri.fromFile(second)))

        val errors = model.pendingErrorsFlow.value
        assertEquals(listOf(Error.PERMISSION_DENIED, Error.INVALID_FILE), errors.map { it.error })
        assertTrue(model.consumeError(errors[0].id))
        assertFalse(model.consumeError(errors[0].id))
        assertEquals(listOf(Error.INVALID_FILE), model.pendingErrorsFlow.value.map { it.error })
        assertTrue(model.consumeError(errors[1].id))
        assertTrue(model.pendingErrorsFlow.value.isEmpty())
    }
}
