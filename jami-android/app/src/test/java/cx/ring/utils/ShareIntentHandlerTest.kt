package cx.ring.utils

import android.app.Application
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri as AndroidUri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ShareIntentHandlerTest {
    class TestShareProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: AndroidUri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val entry = sharedEntries[uri] ?: return null
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                addRow(arrayOf<Any>(entry.first.name, entry.first.length()))
            }
        }

        override fun getType(uri: AndroidUri): String? = sharedEntries[uri]?.second

        override fun openFile(uri: AndroidUri, mode: String): ParcelFileDescriptor {
            val file = sharedEntries[uri]?.first ?: throw java.io.FileNotFoundException(uri.toString())
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: AndroidUri, values: ContentValues?): AndroidUri? = null
        override fun delete(uri: AndroidUri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: AndroidUri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    @get:Rule val temporary = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var destDir: File
    private lateinit var sentFiles: MutableList<Pair<File, String?>>
    private lateinit var facade: ConversationFacade
    private lateinit var handler: ShareIntentHandler
    private lateinit var swarm: Conversation
    private lateinit var path: ConversationPath
    private val nextUriId = AtomicInteger(0)

    @Before
    fun setUp() {
        Log.injectLogService(mock(LogService::class.java))
        RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
        sharedEntries.clear()
        Robolectric.setupContentProvider(TestShareProvider::class.java, AUTHORITY)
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
                    sentFiles.add(invocation.getArgument<File>(1) to invocation.getArgument<String?>(2))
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
        sharedEntries.clear()
        RxJavaPlugins.reset()
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("conversation-share-") })
    }

    private fun registerContentUri(file: File, mimeType: String): AndroidUri {
        val uri = AndroidUri.parse("content://$AUTHORITY/${nextUriId.incrementAndGet()}/${file.name}")
        sharedEntries[uri] = file to mimeType
        return uri
    }

    @Test
    fun textVcardWithExtraTextAndClipOrStreamUriSendsFileInsteadOfDraft() {
        val vcfPayload = "BEGIN:VCARD\nFN:Alice\nEND:VCARD"
        val clipVcf = registerContentUri(
            temporary.newFile("alice.vcf").apply { writeText(vcfPayload) },
            "text/vcard"
        )
        val clipIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/vcard"
            putExtra(Intent.EXTRA_TEXT, "Alice (+1 555 0100)")
            clipData = ClipData("vcard", arrayOf("text/vcard"), ClipData.Item(vcfPayload, null, clipVcf))
        }

        val clipResult = handler.handleIntent(path, clipIntent)
        assertFalse(clipResult.hasText)
        assertTrue(clipResult.hasFiles)
        assertNull(
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )
        assertEquals(listOf("alice.vcf"), sentFiles.map { it.first.name })
        assertEquals(listOf(vcfPayload), sentFiles.map { it.first.readText() })

        val streamVcf = registerContentUri(
            temporary.newFile("bob.vcf").apply { writeText("BEGIN:VCARD\nFN:Bob\nEND:VCARD") },
            "text/x-vcard"
        )
        val streamIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/x-vcard"
            putExtra(Intent.EXTRA_TEXT, "Bob")
            putExtra(Intent.EXTRA_STREAM, streamVcf)
        }

        val streamResult = handler.handleIntent(path, streamIntent)
        assertFalse(streamResult.hasText)
        assertTrue(streamResult.hasFiles)
        assertEquals(listOf("alice.vcf", "bob.vcf"), sentFiles.map { it.first.name })
    }

    @Test
    fun plainTextAvoidsMigratedClipDuplicationAndMixedShareKeepsIndependentTextItems() {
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

        val photoUri = registerContentUri(
            temporary.newFile("photo.jpg").apply { writeText("jpeg-bytes") },
            "image/jpeg"
        )
        val mixedClip = ClipData("mixed", arrayOf("image/jpeg", "text/plain"), ClipData.Item(photoUri)).apply {
            addItem(ClipData.Item("caption note"))
        }
        val mixedIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"
            clipData = mixedClip
        }
        val mixedResult = handler.handleIntent(path, mixedIntent)
        assertTrue(mixedResult.hasText)
        assertTrue(mixedResult.hasFiles)
        assertEquals(listOf("photo.jpg"), sentFiles.map { it.first.name })
        assertEquals(
            "caption note",
            getConversationPreferences(context, path.accountId, path.conversationUri)
                .getString(ConversationThreadState.MAIN_DRAFT_KEY, null)
        )
    }

    @Test
    fun multiShareWithIdenticalFilenamesReservesDistinctDestinationsAndSupportsThreadReply() {
        swarm.setPermissions(setOf("fileReply", "textReply"))
        val first = registerContentUri(
            File(temporary.newFolder("a"), "image.jpg").apply { writeText("first-image") },
            "image/jpeg"
        )
        val second = registerContentUri(
            File(temporary.newFolder("b"), "image.jpg").apply { writeText("second-image") },
            "image/jpeg"
        )
        val clip = ClipData("images", arrayOf("image/jpeg"), ClipData.Item(first)).apply {
            addItem(ClipData.Item(second))
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/jpeg"
            clipData = clip
        }

        val result = handler.handleIntent(path, intent, replyTo = "thread-root", draftKey = "draft:thread-root")
        assertTrue(result.hasFiles)
        assertEquals(listOf("image.jpg", "1_image.jpg"), sentFiles.map { it.first.name })
        assertEquals(listOf("first-image", "second-image"), sentFiles.map { it.first.readText() })
        assertEquals(listOf("thread-root", "thread-root"), sentFiles.map { it.second })

        val mapResult = handler.handleIntent(
            path,
            Intent(Intent.ACTION_VIEW).putExtra(ConversationFragment.EXTRA_SHOW_MAP, true)
        )
        assertTrue(mapResult.showMap)
    }

    @Test
    fun rejectsFileSchemeSharesAndBlocksInternalStorageReadsAndCleansTempFiles() {
        val internalSecret = File(context.filesDir, "secret.key").apply {
            parentFile?.mkdirs()
            writeText("private-key")
        }
        try {
            val fileShareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                clipData = ClipData.newRawUri("secret", AndroidUri.fromFile(internalSecret))
                putExtra(Intent.EXTRA_STREAM, AndroidUri.fromFile(internalSecret))
            }
            val fileShareResult = handler.handleIntent(path, fileShareIntent)
            assertFalse(fileShareResult.hasFiles)
            assertTrue(sentFiles.isEmpty())

            AndroidFileUtils.getCacheFile(context, AndroidUri.fromFile(internalSecret))
                .test()
                .assertError(SecurityException::class.java)
        } finally {
            internalSecret.delete()
        }

        swarm.setPermissions(emptySet())
        val first = registerContentUri(temporary.newFile("a.jpg").apply { writeText("a") }, "image/jpeg")
        val second = registerContentUri(temporary.newFile("b.jpg").apply { writeText("b") }, "image/jpeg")
        handler.sendUris(path, listOf(first, second))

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

    companion object {
        private const val AUTHORITY = "cx.ring.test.share"
        private val sharedEntries = ConcurrentHashMap<AndroidUri, Pair<File, String>>()
    }
}
