/*
 * Copyright (C) 2026 Savoir-faire Linux Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import cx.ring.fragments.ConversationFragment
import cx.ring.fragments.ConversationThreadState
import cx.ring.services.SharedPreferencesServiceImpl.Companion.getConversationPreferences
import cx.ring.utils.ContentUri.getShareItems
import dagger.hilt.android.qualifiers.ApplicationContext
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.jami.model.Conversation
import net.jami.model.Error
import net.jami.services.ConversationFacade
import net.jami.utils.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

@Singleton
class ShareIntentHandler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val conversationFacade: ConversationFacade,
    @param:Named("UiScheduler") private val uiScheduler: Scheduler,
) {
    data class ShareResult(
        val hasText: Boolean = false,
        val hasFiles: Boolean = false,
        val showMap: Boolean = false,
    )

    data class PendingError(
        val id: Long,
        val path: ConversationPath,
        val resolvedPath: ConversationPath? = null,
        val error: Error,
    ) {
        fun matches(target: ConversationPath): Boolean = path == target || resolvedPath == target
    }

    private val nextErrorId = AtomicLong(0L)
    private val activeSends = MutableStateFlow<Map<ConversationPath, Int>>(emptyMap())
    val activeSendsFlow = activeSends.asStateFlow()

    private val pendingErrors = MutableStateFlow<List<PendingError>>(emptyList())
    val pendingErrorsFlow = pendingErrors.asStateFlow()

    fun handleIntent(
        path: ConversationPath,
        intent: Intent,
        replyTo: String? = null,
        draftKey: String = ConversationThreadState.MAIN_DRAFT_KEY,
    ): ShareResult = when (intent.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
            val texts = ArrayList<String>()
            val uris = ArrayList<Uri>()
            for (item in intent.getShareItems(context)) {
                if (item.data != null) {
                    uris.add(item.data)
                } else if (!item.text.isNullOrEmpty()) {
                    texts.add(item.text.toString())
                }
            }
            val hasText = texts.isNotEmpty()
            if (hasText) {
                val sharedText = texts.joinToString("\n")
                getConversationPreferences(context, path.accountId, path.conversationUri)
                    .edit { putString(draftKey, sharedText) }
            }
            if (uris.isNotEmpty()) {
                sendUris(path, uris, replyTo)
            }
            ShareResult(hasText = hasText, hasFiles = uris.isNotEmpty())
        }
        Intent.ACTION_VIEW -> ShareResult(
            showMap = intent.getBooleanExtra(ConversationFragment.EXTRA_SHOW_MAP, false)
        )
        else -> ShareResult()
    }

    fun sendUris(path: ConversationPath, uris: List<Uri>, replyTo: String? = null) {
        if (uris.isEmpty()) return
        var resolvedPath: ConversationPath? = null
        val op = Single.defer { conversationFacade.resolveConversation(path.accountId, path.conversationUri) }
            .doOnSuccess { conversation ->
                resolvedPath = ConversationPath(conversation.accountId, conversation.uri).takeIf { it != path }
                check(conversation.isSwarm) { "Cannot send file to non-swarm conversation" }
                conversation.requirePermission(
                    if (replyTo.isNullOrEmpty()) Conversation.Permission.File
                    else Conversation.Permission.FileReply
                )
            }
            .doOnError { recordError(path, resolvedPath, it) }
            .flatMapCompletable { conversation ->
                Observable.fromIterable(uris)
                    .concatMapCompletable { uri ->
                        Completable.using(
                            { Files.createTempDirectory(context.cacheDir.toPath(), "conversation-share-").toFile() },
                            { directory ->
                                AndroidFileUtils.getCacheFile(context, uri, directory)
                                    .flatMapCompletable { file ->
                                        conversationFacade.sendFile(conversation, conversation.uri, file, replyTo)
                                    }
                            },
                            ::cleanupDirectory
                        )
                            .doOnError { recordError(path, resolvedPath, it) }
                            .onErrorComplete()
                    }
            }
            .onErrorComplete()
            .subscribeOn(Schedulers.io())
        enqueue(path, op)
    }

    fun sendTempFile(path: ConversationPath, file: File, replyTo: String? = null) {
        var resolvedPath: ConversationPath? = null
        val op = Single.defer { conversationFacade.resolveConversation(path.accountId, path.conversationUri) }
            .doOnSuccess { conversation ->
                resolvedPath = ConversationPath(conversation.accountId, conversation.uri).takeIf { it != path }
            }
            .flatMapCompletable { conversation ->
                conversationFacade.sendFile(conversation, conversation.uri, file, replyTo)
            }
            .doFinally {
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "Cannot clean up temporary file")
                }
            }
            .doOnError { recordError(path, resolvedPath, it) }
            .onErrorComplete()
            .subscribeOn(Schedulers.io())
        enqueue(path, op)
    }

    fun consumeError(id: Long): Boolean {
        var removed = false
        pendingErrors.update { current ->
            removed = current.any { it.id == id }
            if (removed) current.filterNot { it.id == id } else current
        }
        return removed
    }

    private fun enqueue(path: ConversationPath, op: Completable) {
        activeSends.update { it + (path to (it[path] ?: 0) + 1) }
        conversationFacade.enqueueOutgoing(
            op.observeOn(uiScheduler)
                .doFinally {
                    activeSends.update { current ->
                        val remaining = (current[path] ?: 1) - 1
                        if (remaining > 0) current + (path to remaining) else current - path
                    }
                }
        ).subscribe()
    }

    private fun recordError(path: ConversationPath, resolvedPath: ConversationPath?, error: Throwable) {
        Log.e(TAG, "Unable to send outgoing file", error)
        val mapped = if (error is SecurityException) Error.PERMISSION_DENIED else Error.INVALID_FILE
        val entry = PendingError(nextErrorId.incrementAndGet(), path, resolvedPath, mapped)
        pendingErrors.update { current ->
            (if (current.size >= MAX_PENDING_ERRORS) current.drop(current.size - MAX_PENDING_ERRORS + 1) else current) + entry
        }
    }

    private fun cleanupDirectory(directory: File) {
        if (!directory.deleteRecursively()) {
            Log.w(TAG, "Cannot clean up temporary share directory")
        }
    }

    companion object {
        private const val TAG = "ShareIntentHandler"
        private const val MAX_PENDING_ERRORS = 16
    }
}
