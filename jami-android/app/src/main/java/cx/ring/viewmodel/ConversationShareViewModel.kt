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
package cx.ring.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import cx.ring.fragments.ConversationFragment
import cx.ring.fragments.ConversationThreadState
import cx.ring.services.SharedPreferencesServiceImpl.Companion.getConversationPreferences
import cx.ring.utils.AndroidFileUtils
import cx.ring.utils.ContentUri.getShareItems
import cx.ring.utils.ConversationPath
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.reactivex.rxjava3.core.Completable
import io.reactivex.rxjava3.core.Scheduler
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import net.jami.model.Error
import net.jami.services.ConversationFacade
import net.jami.utils.Log
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Named

@HiltViewModel
class ConversationShareViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val conversationFacade: ConversationFacade,
    @param:Named("UiScheduler") private val uiScheduler: Scheduler,
) : ViewModel() {
    data class PendingError(val id: Long, val path: ConversationPath, val error: Error)

    private val disposables = CompositeDisposable()
    private val nextErrorId = AtomicLong(0L)

    private val activeSends = MutableStateFlow<Map<ConversationPath, Int>>(emptyMap())
    val activeSendsFlow = activeSends.asStateFlow()

    private val pendingTexts = MutableStateFlow<Map<ConversationPath, String>>(emptyMap())
    val pendingTextsFlow = pendingTexts.asStateFlow()

    private val pendingShowMap = MutableStateFlow<Set<ConversationPath>>(emptySet())
    val pendingShowMapFlow = pendingShowMap.asStateFlow()

    private val pendingErrors = MutableStateFlow<List<PendingError>>(emptyList())
    val pendingErrorsFlow = pendingErrors.asStateFlow()

    fun handleShareIntent(path: ConversationPath, intent: Intent, replyTo: String? = null) {
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                var sharedText: String? = null
                val uris = ArrayList<Uri>()
                for (item in intent.getShareItems(context)) {
                    if (item.data != null) {
                        uris.add(item.data)
                    } else if (item.text != null) {
                        sharedText = item.text.toString()
                    }
                }
                if (sharedText != null) {
                    getConversationPreferences(context, path.accountId, path.conversationUri)
                        .edit { putString(ConversationThreadState.MAIN_DRAFT_KEY, sharedText) }
                    pendingTexts.update { it + (path to sharedText) }
                }
                if (uris.isNotEmpty()) {
                    sendUris(path, uris, replyTo)
                }
            }
            Intent.ACTION_VIEW -> {
                if (intent.getBooleanExtra(ConversationFragment.EXTRA_SHOW_MAP, false)) {
                    pendingShowMap.update { it + path }
                }
            }
        }
    }

    fun sendUris(path: ConversationPath, uris: List<Uri>, replyTo: String? = null) {
        if (uris.isEmpty()) return
        val target = conversationFacade.resolveConversation(path.accountId, path.conversationUri).cache()
        for (uri in uris) {
            val sendOp = Completable.using(
                { Files.createTempDirectory(context.cacheDir.toPath(), "conversation-share-").toFile() },
                { directory ->
                    AndroidFileUtils.getCacheFile(context, uri, directory)
                        .flatMapCompletable { file ->
                            target.flatMapCompletable { conversation ->
                                conversationFacade.sendFile(conversation, conversation.uri, file, replyTo)
                            }
                        }
                },
                { directory ->
                    if (!directory.deleteRecursively()) {
                        Log.w(TAG, "Cannot clean up temporary share directory")
                    }
                }
            ).subscribeOn(Schedulers.io())
            enqueueSend(path, conversationFacade.enqueueOutgoing(sendOp))
        }
    }

    fun sendFile(path: ConversationPath, file: Single<File>, replyTo: String? = null) {
        val target = conversationFacade.resolveConversation(path.accountId, path.conversationUri)
        val sendOp = file.flatMapCompletable { prepared ->
            target.flatMapCompletable { conversation ->
                conversationFacade.sendFile(conversation, conversation.uri, prepared, replyTo)
            }
        }
        enqueueSend(path, conversationFacade.enqueueOutgoing(sendOp))
    }

    fun consumePendingText(path: ConversationPath): String? {
        var consumed: String? = null
        pendingTexts.update { current ->
            consumed = current[path]
            if (consumed != null) current - path else current
        }
        return consumed
    }

    fun consumeShowMap(path: ConversationPath): Boolean {
        var removed = false
        pendingShowMap.update { current ->
            removed = path in current
            if (removed) current - path else current
        }
        return removed
    }

    fun consumeError(id: Long): Boolean {
        var removed = false
        pendingErrors.update { current ->
            removed = current.any { it.id == id }
            if (removed) current.filterNot { it.id == id } else current
        }
        return removed
    }

    private fun enqueueSend(path: ConversationPath, op: Completable) {
        activeSends.update { it + (path to (it[path] ?: 0) + 1) }
        disposables.add(
            op.observeOn(uiScheduler)
                .doFinally {
                    activeSends.update { current ->
                        val remaining = (current[path] ?: 1) - 1
                        if (remaining > 0) current + (path to remaining) else current - path
                    }
                }
                .subscribe({}, { e ->
                    Log.e(TAG, "Unable to send shared file", e)
                    val err = if (e is SecurityException) Error.PERMISSION_DENIED else Error.INVALID_FILE
                    pendingErrors.update { it + PendingError(nextErrorId.incrementAndGet(), path, err) }
                })
        )
    }

    override fun onCleared() {
        disposables.clear()
        super.onCleared()
    }

    companion object {
        private const val TAG = "ConversationShare"
    }
}
