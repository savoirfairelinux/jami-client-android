package cx.ring.utils

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri as AndroidUri
import cx.ring.fragments.ConversationFragment
import cx.ring.fragments.ConversationThreadState
import cx.ring.services.SharedPreferencesServiceImpl.Companion.getConversationPreferences
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Flowable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.plugins.RxJavaPlugins
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.model.Account
import net.jami.model.AccountConfig
import net.jami.model.ConfigKey
import net.jami.model.Conversation
import net.jami.model.Error
import net.jami.services.*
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
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ShareIntentHandlerTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var destDir: File
    private lateinit var sentFiles: MutableList<File>
    private lateinit var facade: ConversationFacade
    private lateinit var handler: ShareIntentHandler
    private lateinit var swarm: Conversation
    private lateinit var path: ConversationPath

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        context = RuntimeEnvironment.getApplication()
        destDir = temporary.newFolder("conversation-files")
        sentFiles = mutableListOf()

        val account = Account(
            "account",
            mapOf(ConfigKey.ACCOUNT_TYPE.key to AccountConfig.ACCOUNT_TYPE_JAMI),
            emptyList(),
            mapOf(ConfigKey.ACCOUNT_REGISTRATION_STATUS.key to "REGISTERED")
        )
        swarm = account.newSwarm("conversation", Conversation.Mode.OneToOne)
        swarm.setPermissions(setOf("file", "text"))
        account.loadedSubject.onComplete()
        swarm.lastElementLoadedSubject.onSuccess(Completable.complete())
        path = ConversationPath("account", swarm.uri)
        getConversationPreferences(context, path.accountId, path.conversationUri).edit().clear().commit()

        val accounts = mock(AccountService::class.java) { invocation ->
            when {
                invocation.method.name == "sendFile" -> {
                    sentFiles.add(invocation.getArgument(1))
                    Unit
                }
                invocation.method.returnType == Observable::class.java -> Observable.never<Any>()
                invocation.method.returnType == Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        `when`(accounts.getAccountSingle("account")).thenReturn(Single.just(account))
        `when`(accounts.getConversationByUri(account, swarm.uri)).thenReturn(Single.just(swarm))

        val runtime = mock(DeviceRuntimeService::class.java) { invocation ->
            if (invocation.method.name == "getConversationPath") {
                File(destDir, invocation.getArgument<String>(2))
            } else {
                Answers.CALLS_REAL_METHODS.answer(invocation)
            }
        }
        val noEvents = Answer<Any?> { invocation ->
            when (invocation.method.returnType) {
                Observable::class.java -> Observable.never<Any>()
                Flowable::class.java -> Flowable.never<Any>()
                else -> Answers.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        facade = ConversationFacade(
            mock(HistoryService::class.java),
            mock(CallService::class.java, noEvents),
            accounts,
            mock(ContactService::class.java),
            mock(NotificationService::class.java),
            mock(HardwareService::class.java),
            runtime,
            mock(PreferencesService::class.java),
        )
        handler = ShareIntentHandler(context, facade, Schedulers.trampoline())
    }

    @After
    fun tearDown() {
        RxJavaPlugins.reset()
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("conversation-share-") })
    }

    @Test
    fun textVcardWithExtraTextAndClipOrStreamUriSendsFileInsteadOfDraft() {
        val vcfPayload = "BEGIN:VCARD\nFN:Alice\nEND:VCARD"
        val clipVcf = temporary.newFile("alice.vcf").apply { writeText(vcfPayload) }
        val clipIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/vcard"
            putExtra(Intent.EXTRA_TEXT, "Alice (+1 555 0100)")
            clipData = ClipData(
                "vcard",
                arrayOf("text/vcard"),
                ClipData.Item(vcfPayload, null, AndroidUri.fromFile(clipVcf))
            )
        }

        val clipResult = handler.handleIntent(path, clipIntent)
        assertFalse(clipResult.hasText)
        assertTrue(clipResult.hasFiles)
        assertNull(
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )
        assertEquals(listOf("alice.vcf"), sentFiles.map { it.name })
        assertEquals(listOf(vcfPayload), sentFiles.map { it.readText() })

        val streamVcf = temporary.newFile("bob.vcf").apply { writeText("BEGIN:VCARD\nFN:Bob\nEND:VCARD") }
        val streamIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/x-vcard"
            putExtra(Intent.EXTRA_TEXT, "Bob")
            putExtra(Intent.EXTRA_STREAM, AndroidUri.fromFile(streamVcf))
        }

        val streamResult = handler.handleIntent(path, streamIntent)
        assertFalse(streamResult.hasText)
        assertTrue(streamResult.hasFiles)
        assertEquals(listOf("alice.vcf", "bob.vcf"), sentFiles.map { it.name })
    }

    @Test
    fun plainTextAvoidsMigratedClipDuplicationAndMultiTextJoinsLines() {
        val singleIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "hello world")
            clipData = ClipData.newPlainText("shared", "hello world")
        }
        val singleResult = handler.handleIntent(path, singleIntent)
        assertTrue(singleResult.hasText)
        assertFalse(singleResult.hasFiles)
        assertEquals(
            "hello world",
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )

        val clip = ClipData.newPlainText("multi", "first line").apply {
            addItem(ClipData.Item("second line"))
        }
        val multiIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/plain"
            clipData = clip
        }
        val multiResult = handler.handleIntent(path, multiIntent)
        assertTrue(multiResult.hasText)
        assertEquals(
            "first line\nsecond line",
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )
    }

    @Test
    fun multiShareWithIdenticalFilenamesReservesDistinctDestinationsInOrder() {
        val first = File(temporary.newFolder("a"), "image.jpg").apply { writeText("first-image") }
        val second = File(temporary.newFolder("b"), "image.jpg").apply { writeText("second-image") }
        val clip = ClipData("images", arrayOf("image/jpeg"), ClipData.Item(AndroidUri.fromFile(first))).apply {
            addItem(ClipData.Item(AndroidUri.fromFile(second)))
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            clipData = clip
        }

        val result = handler.handleIntent(path, intent)
        assertTrue(result.hasFiles)
        assertEquals(listOf("image.jpg", "1_image.jpg"), sentFiles.map { it.name })
        assertEquals(listOf("first-image", "second-image"), sentFiles.map { it.readText() })

        val mapResult = handler.handleIntent(
            path,
            Intent(Intent.ACTION_VIEW).putExtra(ConversationFragment.EXTRA_SHOW_MAP, true)
        )
        assertTrue(mapResult.showMap)
    }

    @Test
    fun permissionDenialAndTempFileFailuresRecordSingleErrorAndCleanUpTempFile() {
        swarm.setPermissions(emptySet())
        val first = temporary.newFile("a.jpg").apply { writeText("a") }
        val second = temporary.newFile("b.jpg").apply { writeText("b") }
        handler.sendUris(path, listOf(AndroidUri.fromFile(first), AndroidUri.fromFile(second)))

        assertNull(handler.activeSendsFlow.value[path])
        val denied = handler.pendingErrorsFlow.value
        assertEquals(listOf(Error.PERMISSION_DENIED), denied.map { it.error })
        assertTrue(handler.consumeError(denied.single().id))
        assertTrue(handler.pendingErrorsFlow.value.isEmpty())

        val recorded = temporary.newFile("recorded.m4a").apply { writeText("audio") }
        handler.sendTempFile(path, recorded)

        assertFalse(recorded.exists())
        val tempErrors = handler.pendingErrorsFlow.value
        assertEquals(listOf(Error.PERMISSION_DENIED), tempErrors.map { it.error })
        assertTrue(handler.consumeError(tempErrors.single().id))
    }
}
