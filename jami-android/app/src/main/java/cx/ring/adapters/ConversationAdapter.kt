/*
 *  Copyright (C) 2004-2025 Savoir-faire Linux Inc.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package cx.ring.adapters

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.TypedValue
import android.view.*
import android.view.ViewGroup.MarginLayoutParams
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.cardview.widget.CardView
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.RecyclerView
import androidx.vectordrawable.graphics.drawable.Animatable2Compat
import androidx.vectordrawable.graphics.drawable.AnimatedVectorDrawableCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.resource.drawable.DrawableTransitionOptions.withCrossFade
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import cx.ring.R
import cx.ring.adapters.MessageGrouping.isAlwaysSingleMsg
import cx.ring.client.CollabEditorActivity
import cx.ring.client.MediaViewerActivity
import cx.ring.client.MessageEditActivity
import cx.ring.databinding.MenuConversationBinding
import cx.ring.fragments.ConversationFragment
import cx.ring.linkpreview.LinkPreview
import cx.ring.linkpreview.PreviewData
import cx.ring.utils.*
import cx.ring.utils.ActionHelper.Padding
import cx.ring.utils.ActionHelper.setPadding
import cx.ring.utils.ContentUri.getUriForFile
import cx.ring.utils.TextUtils.copyAndShow
import cx.ring.viewholders.ConversationViewHolder
import cx.ring.views.AvatarDrawable
import cx.ring.views.MessageBubble
import cx.ring.views.MessageStatusView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonVisitor
import io.noties.markwon.linkify.LinkifyPlugin
import io.reactivex.rxjava3.core.Maybe
import io.reactivex.rxjava3.core.Observable
import io.reactivex.rxjava3.core.Single
import io.reactivex.rxjava3.disposables.Disposable
import io.reactivex.rxjava3.schedulers.Schedulers
import net.jami.conversation.ConversationPresenter
import net.jami.model.*
import net.jami.model.Account.ComposingStatus
import net.jami.model.interaction.CallHistory
import net.jami.model.interaction.CollabDocument
import net.jami.model.interaction.ContactEvent
import net.jami.model.interaction.DataTransfer
import net.jami.model.interaction.Interaction
import net.jami.model.interaction.Interaction.TransferStatus
import net.jami.model.interaction.TextMessage
import net.jami.utils.Log
import net.jami.utils.StringUtils
import org.commonmark.node.SoftLineBreak
import java.io.File
import java.util.*
import java.util.concurrent.TimeUnit
import kotlin.math.max
import androidx.core.net.toUri
import com.google.android.material.button.MaterialButton

class ConversationAdapter(
    private val conversationFragment: ConversationFragment,
    private val presenter: ConversationPresenter,
    private val isSearch: Boolean = false,
    private val isThreadProjection: Boolean = false
) : RecyclerView.Adapter<ConversationViewHolder>() {
    private var mInteractions: MutableList<Interaction> = ArrayList<Interaction>()
    private val messageMotion = ConversationMessageMotion(this)
    private val res = conversationFragment.resources
    private val mPictureMaxSize =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 200f, res.displayMetrics).toInt()
    private var successView: ConversationViewHolder? = null
    private data class ProjectionRow(
        val message: Interaction,
        val type: Int,
        val revision: Int,
        val replies: Int,
        val expanded: Boolean,
        val followedByComment: Boolean,
        val previous: String?,
        val next: String?
    ) {
        val key = message.messageId ?: "legacy:${message.id}"
    }

    private var projectionRows = emptyList<ProjectionRow>()
    private var threadReplyCounts = emptyMap<String, Int>()
    var threadRootId: String? = null
    val history: List<Interaction>
        get() = mInteractions.toList()

    fun updateProjection(
        messages: List<Interaction>,
        replyCounts: Map<String, Int>,
        changedIds: Set<String>,
        forceRefresh: Boolean,
        composingStatus: ComposingStatus,
        feedTimeline: Boolean,
        expandedFeedPosts: Set<String> = emptySet(),
        feedCommentIds: Set<String> = emptySet()
    ) {
        check(isThreadProjection)
        val oldRows = projectionRows
        val oldComposing = isComposing
        val newComposing = composingStatus == ComposingStatus.Active
        val oldById = oldRows.associateBy { it.key }
        val newRows = messages.mapIndexed { index, message ->
            val key = message.messageId ?: "legacy:${message.id}"
            val old = oldById[key]
            val isPost = feedTimeline && (message.type == Interaction.InteractionType.TEXT ||
                message.type == Interaction.InteractionType.DATA_TRANSFER)
            val type = getMessageViewType(message)
            ProjectionRow(
                message, if (!isPost) type else type + MessageType.entries.size *
                    if (message.messageId in feedCommentIds) 2 else 1,
                (old?.revision ?: 0) +
                    if (forceRefresh || key in changedIds) 1 else 0,
                replyCounts[message.messageId] ?: 0,
                message.messageId in expandedFeedPosts,
                messages.getOrNull(index + 1)?.messageId in feedCommentIds,
                messages.getOrNull(index - 1)?.messageId,
                messages.getOrNull(index + 1)?.messageId
            )
        }
        val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(
            object : androidx.recyclerview.widget.DiffUtil.Callback() {
                override fun getOldListSize() = oldRows.size + if (oldComposing) 1 else 0
                override fun getNewListSize() = newRows.size + if (newComposing) 1 else 0
                override fun areItemsTheSame(old: Int, new: Int): Boolean {
                    if (old == oldRows.size || new == newRows.size)
                        return old == oldRows.size && new == newRows.size
                    return oldRows[old].key == newRows[new].key &&
                        oldRows[old].type == newRows[new].type
                }

                override fun areContentsTheSame(old: Int, new: Int): Boolean {
                    if (old == oldRows.size || new == newRows.size) return true
                    return oldRows[old] == newRows[new] &&
                        oldRows[old].previous !in changedIds &&
                        oldRows[old].next !in changedIds
                }
            }
        )
        mInteractions = messages.toMutableList()
        threadReplyCounts = replyCounts
        projectionRows = newRows
        isComposing = newComposing
        diff.dispatchUpdatesTo(this)
    }

    @ColorInt
    var convColor = 0
        set(value) {
            field = value
            convColorTint = MaterialColors.compositeARGBWithAlpha(value, (MaterialColors.ALPHA_LOW * 255).toInt())
            notifyDataSetChanged()
        }

    @ColorInt
    private var convColorTint = 0

    private val formatter = Formatter(StringBuilder(64), Locale.getDefault())

    /** Caches decoded audio waveforms by file path to avoid re-extracting on view recycle. */
    private val audioAmplitudeCache = HashMap<String, FloatArray>()

    private val callPadding = Padding(
        res.getDimensionPixelSize(R.dimen.text_message_padding),
        res.getDimensionPixelSize(R.dimen.padding_call_vertical),
        res.getDimensionPixelSize(R.dimen.text_message_padding),
        res.getDimensionPixelSize(R.dimen.padding_call_vertical)
    )

    private val timestampUpdateTimer: Observable<Long> =
        Observable.interval(10, TimeUnit.SECONDS).startWithItem(0L)
    private var lastMsgPos = -1
    private var isComposing = false
    // Typing-indicator rows currently attached to the window, and whether the conversation is
    // visible. The indicator animates only while both hold -- see startTypingAnimation().
    private val typingHolders = mutableSetOf<ConversationViewHolder>()
    private var typingAnimationsActive = true
    var showLinkPreviews = true
    private val markwon: Markwon = Markwon.builder(conversationFragment.requireContext())
            .usePlugin(LinkifyPlugin.create())
            // Plugin to add a new line when a soft break is used.
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureVisitor(builder: MarkwonVisitor.Builder) {
                    builder.on(SoftLineBreak::class.java) { visitor, _ -> visitor.forceNewLine() }
                }
            })
            .build()

    private fun configureTimestamp(viewHolder: ConversationViewHolder, interaction: Interaction, isDateShown: Boolean) {
        if (isDateShown) {
            viewHolder.compositeDisposable.add(timestampUpdateTimer
                .map { TextUtils.timestampToDate(viewHolder.itemView.context, formatter, interaction.timestamp) }
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { viewHolder.mMsgDetailTxtPerm?.text = it })
            viewHolder.mMsgDetailTxtPerm?.visibility = View.VISIBLE
        } else viewHolder.mMsgDetailTxtPerm?.visibility = View.GONE
    }

    /**
     * Refreshes the data and notifies the changes
     * @param list an arraylist of interactions
     */
    @SuppressLint("NotifyDataSetChanged")
    fun updateDataset(list: MutableList<Interaction>) {
        Log.d(TAG, "updateDataset: list size=" + list.size)
        when {
            mInteractions.isEmpty() -> {
                mInteractions = list
                notifyDataSetChanged()
            }
            list.size > mInteractions.size -> {
                val oldSize = mInteractions.size
                mInteractions = list
                notifyItemRangeInserted(oldSize, list.size)
            }
            else -> {
                mInteractions = list
                notifyDataSetChanged()
            }
        }
    }

    fun getMessageFromPosition(position: Int): Interaction? =
        if (position < mInteractions.size && position >= 0) mInteractions[position] else null

    fun add(e: Interaction): Boolean {
        if (e.isSwarm) {
            if (mInteractions.isEmpty() || mInteractions[mInteractions.size - 1].messageId == e.parentId) {
                val update = mInteractions.isNotEmpty()
                mInteractions.add(e)
                val previousLast = mInteractions.size - 1
                notifyItemInserted(previousLast)
                if (update) {
                    // Find previous last not invalid.
                    getPreviousInteractionFromPosition(previousLast)?.let { interactionNotInvalid ->
                        notifyItemChanged(mInteractions.lastIndexOf(interactionNotInvalid))
                    }
                }
                return true
            }
            var i = 0
            val n = mInteractions.size
            while (i < n) {
                if (e.messageId == mInteractions[i].parentId) {
                    Log.w(TAG, "Adding message at $i previous count $n")
                    mInteractions.add(i, e)
                    notifyItemInserted(i)
                    return i == n - 1
                } else if (e.parentId == mInteractions[i].messageId) {
                    mInteractions.add(i + 1, e)
                    notifyItemInserted(i + 1)
                    return true
                }
                i++
            }
        } else {
            val update = mInteractions.isNotEmpty()
            mInteractions.add(e)
            notifyItemInserted(mInteractions.size - 1)
            if (update) notifyItemChanged(mInteractions.size - 2)
        }
        return true
    }

    fun update(editedInteraction: Interaction) {
        mInteractions.indexOfLast { it.messageId == editedInteraction.messageId }.let { position ->
            if (position == -1) return
            mInteractions[position] = editedInteraction
            notifyItemChanged(position)
        }
    }

    fun remove(e: Interaction) {
        if (e.isSwarm) {
            for (i in mInteractions.indices.reversed()) {
                if (e.messageId == mInteractions[i].messageId) {
                    mInteractions.removeAt(i)
                    notifyItemRemoved(i)
                    if (i > 0) {
                        notifyItemChanged(i - 1)
                    }
                    if (i != mInteractions.size) {
                        notifyItemChanged(i)
                    }
                    break
                }
            }
        } else {
            for (i in mInteractions.indices.reversed()) {
                if (e.id == mInteractions[i].id) {
                    mInteractions.removeAt(i)
                    notifyItemRemoved(i)
                    if (i > 0) {
                        notifyItemChanged(i - 1)
                    }
                    if (i != mInteractions.size) {
                        notifyItemChanged(i)
                    }
                    break
                }
            }
        }
    }

    fun addSearchResults(interactions: List<Interaction>) {
        val oldSize = mInteractions.size
        mInteractions.addAll(interactions)
        notifyItemRangeInserted(oldSize, interactions.size)
    }

    fun clearSearchResults() {
        mInteractions.clear()
        notifyDataSetChanged()
    }

    /**
     * Updates the contact photo to use for this conversation
     */
    fun setPhoto() {
        try {
            notifyDataSetChanged()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Error updating photo now", e)
        }
    }

    override fun getItemCount(): Int = mInteractions.size + if (isComposing) 1 else 0

    override fun getItemId(position: Int): Long =
        if (isComposing && position == mInteractions.size) Long.MAX_VALUE else mInteractions[position].id.toLong()

    fun getMessagePosition(messageId: String): Int {
        return mInteractions.indexOfFirst { it.messageId == messageId }
    }

    internal fun getMessagePosition(message: Interaction): Int =
        message.messageId?.let(::getMessagePosition) ?: mInteractions.indexOfLast { it === message }

    internal fun captureMessageAnchor(list: RecyclerView): ConversationMessageMotion.Anchor? =
        messageMotion.captureAnchor(list, mInteractions.indexOfLast { it.type != Interaction.InteractionType.INVALID })

    internal fun animateNewMessages(
        list: RecyclerView, messages: List<Interaction>, anchor: ConversationMessageMotion.Anchor?
    ) = messageMotion.animateAfterLayout(list, messages, anchor)

    internal fun cancelMessageMotion() = messageMotion.cancel()

    override fun getItemViewType(position: Int): Int {

        // Composing indicator
        if (isComposing && position == mInteractions.size)
            return MessageType.COMPOSING_INDICATION.ordinal

        if (isThreadProjection)
            return projectionRows[position].type
        return getMessageViewType(mInteractions[position])
    }

    private fun getMessageViewType(interaction: Interaction): Int =
        when (interaction.type) {
            Interaction.InteractionType.CONTACT -> MessageType.CONTACT_EVENT.ordinal

            Interaction.InteractionType.COLLAB_DOC -> MessageType.COLLAB_DOCUMENT.ordinal

            Interaction.InteractionType.CALL -> {
                if ((interaction as CallHistory).isGroupCall) {
                    MessageType.ONGOING_GROUP_CALL.ordinal
                } else if (interaction.isIncoming) {
                    MessageType.INCOMING_CALL_INFORMATION.ordinal
                } else MessageType.OUTGOING_CALL_INFORMATION.ordinal
            }

            Interaction.InteractionType.TEXT -> {
                if (interaction.isIncoming) {
                    MessageType.INCOMING_TEXT_MESSAGE.ordinal
                } else {
                    MessageType.OUTGOING_TEXT_MESSAGE.ordinal
                }
            }

            Interaction.InteractionType.DATA_TRANSFER -> {
                val file = interaction as DataTransfer
                if (file.transferStatus == TransferStatus.TRANSFER_FINISHED) {
                    if (interaction.isIncoming) {
                        when {
                            file.isPicture -> MessageType.INCOMING_IMAGE.ordinal
                            file.isAudio -> MessageType.INCOMING_AUDIO.ordinal
                            file.isVideo -> MessageType.INCOMING_VIDEO.ordinal
                            else -> MessageType.INCOMING_FILE.ordinal
                        }
                    } else {
                        when {
                            file.isPicture -> MessageType.OUTGOING_IMAGE.ordinal
                            file.isAudio -> MessageType.OUTGOING_AUDIO.ordinal
                            file.isVideo -> MessageType.OUTGOING_VIDEO.ordinal
                            else -> MessageType.OUTGOING_FILE.ordinal
                        }
                    }
                } else if (file.transferStatus == TransferStatus.FILE_REMOVED) {
                    // display msg for a user in the same way as deleted text messages
                    if (interaction.isIncoming) {
                        MessageType.INCOMING_TEXT_MESSAGE.ordinal
                    } else MessageType.OUTGOING_TEXT_MESSAGE.ordinal
                } else {
                    if (interaction.isIncoming) {
                        MessageType.INCOMING_FILE.ordinal
                    } else MessageType.OUTGOING_FILE.ordinal
                }
            }

            Interaction.InteractionType.INVALID -> MessageType.INVALID.ordinal
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ConversationViewHolder {
        if (viewType >= MessageType.entries.size) {
            val type = MessageType.entries[viewType % MessageType.entries.size]
            val isComment = viewType >= 2 * MessageType.entries.size
            val inflater = LayoutInflater.from(parent.context)
            val row = inflater.inflate(
                if (isComment) R.layout.item_feed_comment else R.layout.item_feed_post, parent, false
            ) as ViewGroup
            val content = row.findViewById<FrameLayout>(R.id.feed_post_content)
            val isText = type == MessageType.INCOMING_TEXT_MESSAGE ||
                type == MessageType.OUTGOING_TEXT_MESSAGE
            val layout = when {
                isText -> R.layout.item_feed_post_text
                type.transferType == MessageType.TransferType.IMAGE -> R.layout.item_feed_post_image
                type.transferType == MessageType.TransferType.VIDEO -> R.layout.item_feed_post_video
                type.transferType == MessageType.TransferType.AUDIO -> R.layout.item_feed_post_audio
                type.transferType == MessageType.TransferType.FILE -> R.layout.item_feed_post_file
                else -> type.layout
            }
            val body = inflater.inflate(layout, content, false)
            content.addView(body)
            return ConversationViewHolder(row, type, isFeedPost = true, isFeedComment = isComment)
        }
        val type = MessageType.entries[viewType]
        val v = if (type == MessageType.INVALID) FrameLayout(parent.context)
        else (LayoutInflater.from(parent.context).inflate(type.layout, parent, false) as ViewGroup)
        if (!isThreadProjection || type == MessageType.INVALID ||
            type == MessageType.COMPOSING_INDICATION
        ) return ConversationViewHolder(v, type)
        val wrapper = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_thread_message, parent, false) as LinearLayout
        wrapper.addView(v, 0)
        return ConversationViewHolder(wrapper, type)
    }

    private fun configureDisplayIndicator(
        conversationViewHolder: ConversationViewHolder,
        interaction: Interaction
    ) {
        val statusIcon = conversationViewHolder.mStatusIcon ?: return
        val messageToAttach = conversationViewHolder.mLayoutStatusIconId?.id ?: return

        val conversation = interaction.conversation
        if (conversation == null || conversation !is Conversation) {
            statusIcon.isVisible = false
            return
        }

        // Attach the statusIcon to the message layout.
        statusIcon.attachToMessage(messageToAttach)

        // Remove user from statusMap.
        val modifiedStatusMap = interaction.statusMap
            .filter { conversation.findContact(net.jami.model.Uri.fromId(it.key))?.isUser != true }
        val isDisplayed = modifiedStatusMap.any { it.value == Interaction.MessageStates.DISPLAYED }
        val isReceived = modifiedStatusMap.any { it.value == Interaction.MessageStates.SUCCESS }

        val contacts = conversation.lastDisplayedMessages
            .filter { it.value == interaction.messageId }
            .map { it.key }

        // Case 1: Message is sending
        if(!isDisplayed && !isReceived){
            statusIcon.updateSending()
        }
        // Case 2: Message is received by at least one contact
        else if(!isDisplayed) {
            if(interaction.messageId == conversation.lastSent)
                updateSuccess(conversationViewHolder)
            else
                statusIcon.updateNone()
        }
        // Case 3: Message is displayed
        else if (contacts.isNotEmpty()) {
            conversationViewHolder.compositeDisposable.add(
                presenter.conversationFacade
                    .getLoadedContact(
                        accountId = interaction.account!!,
                        conversation = conversation,
                        contactIds = contacts
                    )
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe { seenBy ->
                        statusIcon.updateDisplayed(seenBy)
                    })
        }
        // Case 4: Message is displayed but not the last displayed message
        else statusIcon.updateNone()
    }

    /**
     * Configure a reaction chip and logic about it.
     *
     * @param conversationViewHolder the view layout.
     * @param interaction which have reactions
     */
    private fun configureReactions(
        conversationViewHolder: ConversationViewHolder,
        interaction: Interaction
    ) {
        val context = conversationViewHolder.itemView.context
        // If reaction chip is clicked we wants to display the reaction visualiser.
        conversationViewHolder.reactionChip?.setOnClickListener {
            val adapter = ReactionVisualizerAdapter(
                context,
                presenter::removeReaction
            )
            val dialog = MaterialAlertDialogBuilder(context)
                .setAdapter(adapter) { _, _ -> }
                .show()

            val observable = interaction.reactionObservable
                .map { reactions -> reactions.groupBy { reaction -> reaction.contact!! } }
                .switchMap { contactReactions ->
                    if (contactReactions.isEmpty())
                        return@switchMap Observable.just(emptyList())
                    // Iterate on entries.
                    val entry = contactReactions.entries.map { contactReactionsEntry ->
                        // Launch observeContact and transform the result
                        presenter.contactService.observeContact(
                            interaction.account!!, contactReactionsEntry.key, false
                        ).map { contact -> Pair(contact, contactReactionsEntry.value) }
                    }
                    // Subscribe on result.
                    Observable.combineLatest(entry) { resultDictionary ->
                        resultDictionary.map {
                            it as Pair<ContactViewModel, List<Interaction>>
                        }
                    }
                }
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { reactions ->
                    // Close dialog if no reactions anymore.
                    if (reactions.isEmpty()) {
                        dialog.dismiss()
                        return@subscribe
                    }
                    // Put the account at head of the list.
                    val mutableList = reactions.toMutableList()
                    val indexOfUserItem = mutableList.indexOfFirst { it.first.contact.isUser }
                    if (indexOfUserItem != -1) {
                        mutableList.add(0, mutableList.removeAt(indexOfUserItem))
                    }
                    adapter.setValues(mutableList)
                }
            conversationViewHolder.compositeDisposable.add(observable)

            dialog.setOnDismissListener {
                conversationViewHolder.compositeDisposable.remove(observable)
            }
        }
        // Manage the display of the chip (ui element showing the emojis)
        conversationViewHolder.compositeDisposable.add(
            interaction.reactionObservable
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { reactions ->
                    conversationViewHolder.reactionChip?.let { chip ->
                        // No reaction, hide the chip.
                        if (reactions.isEmpty())
                            chip.isVisible = false
                        else {
                            chip.text = reactions.filterIsInstance<TextMessage>()
                                .groupingBy { it.body!! }
                                .eachCount()
                                .map { it }
                                .sortedByDescending { it.value }
                                .joinToString("") {
                                    if (it.value > 1) it.key + it.value else it.key
                                }

                            (chip.background as? GradientDrawable)?.apply {
                                mutate()
                                setStroke(
                                    context.resources
                                        .getDimensionPixelSize(R.dimen.message_reaction_stroke),
                                    if (!interaction.isIncoming) convColor
                                    else context.getColor(R.color.conversation_secondary_background)
                                )
                            }

                            chip.isVisible = true
                            chip.isClickable = true
                            chip.isFocusable = true
                            //chip.isChecked = false
                        }
                        conversationViewHolder.updateThreadFooter(interaction.isIncoming)
                    }
                }
        )
    }

    /**
     * Configure a reply Interaction.
     *
     * @param conversationViewHolder    the view layout.
     * @param interaction               the interaction (contains the message data).
     */
    private fun configureReplyIndicator(
        conversationViewHolder: ConversationViewHolder,
        interaction: Interaction
    ) {
        conversationViewHolder.mReplyBubble?.isVisible = false
        if (!showsReplyPreview(interaction.replyToId, threadRootId)) return
        val context = conversationViewHolder.itemView.context
        val conversation = interaction.conversation
        if (conversation == null || conversation !is Conversation) {
            conversationViewHolder.mReplyName?.isVisible = false
            conversationViewHolder.mReplyTxt?.isVisible = false
            return
        }

        conversationViewHolder.mReplyBubble?.let { replyBubble ->
            val replyTo = interaction.replyTo

            // If currently replying to another message :
            if (replyTo != null) {
                conversationViewHolder.compositeDisposable.add(replyTo
                    .flatMapObservable { reply ->
                        presenter.contactService
                            .observeContact(interaction.account!!, reply.contact!!, false)
                            .map { contact -> Pair(reply, contact) }
                    }
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe({ i ->
                        conversationViewHolder.mReplyTxt!!.text = i.first.body

                        // Name of whom we are replying to.
                        conversationViewHolder.mReplyName?.text =
                            if (i.first.isIncoming) i.second.displayName
                            else res.getString(R.string.conversation_reply_you)

                        // Apply the correct color depending if message is incoming or not.
                        val textColor:Int
                        if (i.first.isIncoming){
                            textColor = context.getColor(R.color.colorOnSurface)
                            replyBubble.background.setTint(
                                context.getColor(R.color.conversation_secondary_background)
                            )
                        }
                        else {
                            textColor = context.getColor(R.color.text_color_primary_dark)
                            replyBubble.background.setTint(convColor)
                        }
                        conversationViewHolder.mReplyTxt?.setTextColor(textColor)
                        conversationViewHolder.mReplyName?.setTextColor(textColor)

                        // Load avatar drawable from contact.
                        val avatarSize = context.resources
                            .getDimensionPixelSize(R.dimen.conversation_avatar_size_small)
                        val smallAvatarDrawable = AvatarDrawable.Builder()
                            .withContact(i.second)
                            .withCircleCrop(true)
                            .build(context)
                            .setInSize(avatarSize)
                        // Update the view.
                        conversationViewHolder.mReplyName!!.setCompoundDrawablesWithIntrinsicBounds(
                            smallAvatarDrawable, null, null, null
                        )

                        replyBubble.isVisible = true
                        conversationViewHolder.mReplyTxt!!.isVisible = true

                        // User can click on mReplyTxt (replied message)
                        // or mReplyName (text above the message) to go to it.
                        listOf(conversationViewHolder.mReplyTxt,
                            replyBubble).forEach{
                            it?.setOnClickListener{
                                i.first.messageId?.let { id ->
                                    if (isThreadProjection)
                                        conversationFragment.revealThreadMessage(id)
                                    else presenter.scrollToMessage(id)
                                }
                            }
                        }
                    }) {
                        replyBubble.isVisible = false
                        conversationViewHolder.mReplyTxt!!.isVisible = false
                    })
            } else { // Not replying to another message, we can hide reply Textview.
                replyBubble.isVisible = false
                conversationViewHolder.mReplyTxt?.isVisible = false
            }
        }
    }

    override fun onBindViewHolder(conversationViewHolder: ConversationViewHolder, position: Int) {
        if (isComposing && position == mInteractions.size) {
            configureForTypingIndicator(conversationViewHolder)
            return
        }

        val interaction = mInteractions[position]
        conversationViewHolder.compositeDisposable.clear()
        if (conversationViewHolder.threadFooter != null || conversationViewHolder.isFeedPost)
            conversationViewHolder.reactionChip?.isVisible = false

        if (conversationViewHolder.isFeedPost)
            configureFeedPost(conversationViewHolder, interaction, projectionRows[position])

        when (interaction.type) {
            Interaction.InteractionType.INVALID -> {
                conversationViewHolder.itemView.visibility = View.GONE
                return
            }
            Interaction.InteractionType.TEXT -> configureForTextMessage(
                    conversationViewHolder,
                    interaction,
                    position
            )
            Interaction.InteractionType.CALL -> configureForCallInfo(
                    conversationViewHolder,
                    interaction,
                    position
            )
            Interaction.InteractionType.CONTACT -> configureForContactEvent(
                    conversationViewHolder,
                    interaction,
                    position
            )
            Interaction.InteractionType.COLLAB_DOC -> configureForCollabDocument(
                    conversationViewHolder,
                    interaction,
                    position
            )
            Interaction.InteractionType.DATA_TRANSFER -> configureForFileInfo(
                    conversationViewHolder,
                    interaction,
                    position
            )
        }

        conversationViewHolder.mStatusIcon?.let {
            configureDisplayIndicator(conversationViewHolder, interaction)
        }

        conversationViewHolder.mReplyName?.let {
            configureReplyIndicator(conversationViewHolder, interaction)
        }

        conversationViewHolder.reactionChip?.let {
            configureReactions(conversationViewHolder, interaction)
        }

        conversationViewHolder.threadReplies?.takeUnless { conversationViewHolder.isFeedPost }?.apply {
            val count = threadReplyCounts[interaction.messageId] ?: 0
            isVisible = count > 0
            text = res.getQuantityString(R.plurals.conversation_thread_replies, count, count)
            setOnClickListener {
                interaction.messageId?.let { conversationFragment.openThread(it) }
            }
        }
        conversationViewHolder.updateThreadFooter(interaction.isIncoming)

        if (isSearch)
            configureSearchResult(conversationViewHolder, interaction)
    }

    private fun configureFeedPost(holder: ConversationViewHolder, post: Interaction, row: ProjectionRow) {
        val context = holder.itemView.context
        val card = holder.itemView.findViewById<MaterialCardView>(R.id.feed_post_card)
        val radius = res.getDimension(R.dimen.feed_card_corner)
        val gap = res.getDimensionPixelSize(R.dimen.feed_card_gap)
        val joinsAbove = holder.isFeedComment
        val joinsBelow = row.followedByComment
        card.strokeWidth = if (joinsAbove || joinsBelow) 0
            else res.getDimensionPixelSize(R.dimen.feed_card_stroke)
        card.shapeAppearanceModel = card.shapeAppearanceModel.toBuilder()
            .setTopLeftCornerSize(if (joinsAbove) 0f else radius)
            .setTopRightCornerSize(if (joinsAbove) 0f else radius)
            .setBottomLeftCornerSize(if (joinsBelow) 0f else radius)
            .setBottomRightCornerSize(if (joinsBelow) 0f else radius)
            .build()
        holder.itemView.updatePadding(
            top = if (joinsAbove) 0 else gap,
            bottom = if (joinsBelow) 0 else gap
        )
        val contact = post.contact
        val account = post.account
        holder.feedAvatar?.setAvatar(null)
        holder.feedAuthor?.text = contact?.primaryNumber
        if (contact != null && account != null) {
            holder.compositeDisposable.add(
                presenter.contactService.observeContact(account, contact, false)
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe { author ->
                        holder.feedAuthor?.text = author.displayName
                        holder.feedAvatar?.setAvatar(AvatarDrawable.Builder()
                            .withContact(author)
                            .withCircleCrop(true)
                            .withPresence(false)
                            .build(context))
                    }
            )
        }
        holder.compositeDisposable.add(timestampUpdateTimer
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe {
                val time = TextUtils.timestampToTime(context, formatter, post.timestamp)
                holder.feedTimestamp?.text = if (holder.isFeedComment) time else context.getString(
                    R.string.feed_post_timestamp,
                    TextUtils.timestampToDate(context, formatter, post.timestamp),
                    time
                )
            })
        val isDeleted = (post.type == Interaction.InteractionType.TEXT && post.body.isNullOrEmpty()) ||
            post.transferStatus == TransferStatus.FILE_REMOVED
        holder.itemView.setOnLongClickListener(if (isDeleted) null else View.OnLongClickListener { row ->
            openItemMenu(holder, row, post)
            true
        })
        holder.itemView.isLongClickable = !isDeleted
        holder.itemView.findViewById<View>(R.id.feed_post_react)?.apply {
            isVisible = presenter.hasPermission(Conversation.Permission.Reaction)
            setOnClickListener { openItemMenu(holder, it, post, showEmojiPicker = true) }
        }
        val id = post.messageId
        val canReply = id != null && (presenter.canSendText(id) || presenter.canSendFile(id))
        holder.itemView.findViewById<View>(R.id.feed_comment_reply)?.apply {
            isVisible = canReply
            setOnClickListener { presenter.startReplyTo(post) }
        }
        holder.threadReplies?.apply {
            isVisible = id != null && (row.expanded || row.replies > 0 || canReply)
            text = if (row.replies > 0) String.format(res.configuration.locales[0], "%d", row.replies) else ""
            contentDescription = if (row.replies == 0) context.getText(R.string.feed_comment)
                else res.getQuantityString(R.plurals.feed_comment_count, row.replies, row.replies)
            androidx.core.view.ViewCompat.setStateDescription(this, context.getText(
                if (row.expanded) R.string.feed_comments_expanded else R.string.feed_comments_collapsed
            ))
            setOnClickListener { conversationFragment.toggleFeedComments(post) }
        }
    }

    override fun onViewAttachedToWindow(holder: ConversationViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder.type == MessageType.COMPOSING_INDICATION) {
            typingHolders.add(holder)
            startTypingAnimation(holder)
        }
    }

    override fun onViewDetachedFromWindow(holder: ConversationViewHolder) {
        super.onViewDetachedFromWindow(holder)
        messageMotion.detach(holder.itemView)
        if (typingHolders.remove(holder))
            (holder.mIcon?.drawable as? Animatable)?.stop()
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        messageMotion.cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    /** Called by the fragment on start/stop, so the indicator never animates while not visible. */
    fun setTypingAnimationsActive(active: Boolean) {
        typingAnimationsActive = active
        for (holder in typingHolders) {
            if (active) startTypingAnimation(holder)
            else (holder.mIcon?.drawable as? Animatable)?.stop()
        }
    }

    override fun onViewRecycled(holder: ConversationViewHolder) {
        holder.itemView.setOnLongClickListener(null)
        holder.mImage?.setOnLongClickListener(null)

        holder.video?.let { video ->
            video.tag = null
            Glide.with(video.context.applicationContext).clear(video)
            video.setOnClickListener(null)
        }
        holder.surface?.release()
        holder.surface = null
        holder.player?.let { player ->
            try {
                if (player.isPlaying) player.stop()
                player.reset()
            } catch (e: Exception) {
                // left blank intentionally
            }
            player.release()
            holder.player = null
        }
        holder.mMsgTxt?.setOnLongClickListener(null)
        holder.mItem?.setOnClickListener(null)
        holder.feedAvatar?.setAvatar(null)
        // Stop any running animations (e.g. typing indicator, file download):
        // an AnimatedVectorDrawable keeps requesting frames until stopped explicitly.
        (holder.mIcon?.drawable as? Animatable)?.stop()
        holder.compositeDisposable.clear()
    }

    fun setComposingStatus(composingStatus: ComposingStatus) {
        val composing = composingStatus == ComposingStatus.Active
        if (isComposing != composing) {
            isComposing = composing
            if (composing)
                notifyItemInserted(mInteractions.size)
            else notifyItemRemoved(mInteractions.size)
        }
    }

    private fun configureImage(
        viewHolder: ConversationViewHolder,
        path: File,
        displayName: String?
    ) {
        val context = viewHolder.itemView.context
        val image = viewHolder.mImage ?: return
        image.clipToOutline = true
        Glide.with(context)
            .load(path)
            .transition(withCrossFade())
            .into(image)
        image.setOnClickListener { v: View ->
            try {
                val contentUri = getUriForFile(v.context, path, displayName)
                val i = Intent(context, MediaViewerActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .setDataAndType(contentUri, "image/*")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
                    conversationFragment.requireActivity(),
                    viewHolder.mImage,
                    "picture"
                )
                conversationFragment.startActivityForResult(i, 3006, options.toBundle())
            } catch (e: Exception) {
                Log.w(TAG, "Can't open picture", e)
            }
        }
    }

    private fun configureAudio(viewHolder: ConversationViewHolder, path: File, isOutgoing: Boolean, cacheKey: String?) {
        val context = viewHolder.itemView.context
        try {
            val playBtn = viewHolder.btnAccept as MaterialButton
            val waveform = viewHolder.mAudioWaveform
            playBtn.icon = ContextCompat.getDrawable(context, R.drawable.play_arrow_24px)
            // Match the player to the conversation tint color.
            if (convColorTint != 0) {
                val colors = MaterialColors.getColorRoles(context, convColor)
                playBtn.backgroundTintList = ColorStateList.valueOf(colors.accent)
                playBtn.iconTint = ColorStateList.valueOf(Color.WHITE)
            }
            val player = MediaPlayer.create(context, getUriForFile(context, path))
            viewHolder.player = player
            if (player == null) {
                playBtn.setOnClickListener(null)
                return
            }
            // Capture the total duration once: querying it again after completion can return 0.
            // Recorded clips sometimes report 0 from MediaPlayer until played, so fall back to the
            // container metadata to get a reliable value up front.
            var totalDurationMs = player.duration.coerceAtLeast(0)
            if (totalDurationMs <= 0) {
                totalDurationMs = readDurationMs(context, path)
            }

            waveform?.apply {
                fitMode = true
                progress = 0f
                clear()
                // Pick colors that stand out against the message bubble: on outgoing (tinted)
                // bubbles use white, on incoming (neutral) bubbles use the on-surface color.
                if (isOutgoing) {
                    setColors(
                        active = Color.WHITE,
                        inactive = (Color.WHITE and 0x00FFFFFF) or 0x59000000
                    )
                } else {
                    val onSurface = context.getColor(R.color.colorOnSurface)
                    setColors(
                        active = onSurface,
                        inactive = (onSurface and 0x00FFFFFF) or 0x40000000
                    )
                }
                onSeek = { fraction ->
                    if (totalDurationMs > 0) {
                        val positionMs = (fraction * totalDurationMs).toInt()
                        player.seekTo(positionMs)
                        // Show the dragged position live, even while paused.
                        updateAudioTime(viewHolder, player, totalDurationMs, positionMs)
                    }
                }
            }

            // Load the waveform from the in-memory cache, then the on-disk cache (keyed by the
            // message file hash), and only decode from scratch as a last resort. All off the main
            // thread.
            val key = path.absolutePath
            val cached = audioAmplitudeCache[key]
            if (cached != null) {
                waveform?.setAmplitudes(cached)
            } else if (waveform != null) {
                val extraction = if (cacheKey != null)
                    AudioWaveformExtractor.extractCached(path, context.cacheDir, cacheKey)
                else
                    AudioWaveformExtractor.extract(path)
                viewHolder.compositeDisposable.add(
                    extraction
                        .observeOn(DeviceUtils.uiScheduler)
                        .subscribe({ amps ->
                            if (amps.isNotEmpty()) {
                                audioAmplitudeCache[key] = amps
                                waveform.setAmplitudes(amps)
                            }
                        }, { e -> Log.w(TAG, "Waveform extraction failed", e) })
                )
            }

            // Idle: show the total duration.
            updateAudioTime(viewHolder, player, totalDurationMs)

            var ticker: Disposable? = null
            fun stopTicker() {
                ticker?.dispose()
                ticker = null
            }
            fun startTicker() {
                stopTicker()
                val t = Observable.interval(60L, TimeUnit.MILLISECONDS, DeviceUtils.uiScheduler)
                    .subscribe {
                        // Once playing, the player reports a reliable duration; keep the largest.
                        val d = player.duration
                        if (d > totalDurationMs) totalDurationMs = d
                        if (totalDurationMs > 0) waveform?.progress = player.currentPosition.toFloat() / totalDurationMs
                        updateAudioTime(viewHolder, player, totalDurationMs)
                    }
                ticker = t
                viewHolder.compositeDisposable.add(t)
            }

            player.setOnCompletionListener { mp: MediaPlayer ->
                stopTicker()
                mp.seekTo(0)
                waveform?.progress = 0f
                playBtn.icon = ContextCompat.getDrawable(context, R.drawable.play_arrow_24px)
                // Back to idle: always show the full duration.
                updateAudioTime(viewHolder, mp, totalDurationMs)
            }
            playBtn.setOnClickListener {
                if (player.isPlaying) {
                    player.pause()
                    stopTicker()
                    playBtn.icon = ContextCompat.getDrawable(context, R.drawable.play_arrow_24px)
                    updateAudioTime(viewHolder, player, totalDurationMs)
                } else {
                    player.start()
                    playBtn.icon = ContextCompat.getDrawable(context, R.drawable.pause_24px)
                    startTicker()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing player", e)
        }
    }

    /**
     * Shows [overrideMs] when provided (e.g. the live position while seeking), otherwise the
     * current position while playing, or the full [totalDurationMs] when idle.
     */
    private fun updateAudioTime(
        viewHolder: ConversationViewHolder,
        player: MediaPlayer,
        totalDurationMs: Int,
        overrideMs: Int? = null
    ) {
        val ms = overrideMs ?: if (player.isPlaying) player.currentPosition else totalDurationMs
        val totalSeconds = ms / 1000
        viewHolder.mMsgTxt?.text =
            String.format(Locale.getDefault(), "%d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    /** Reads a clip's duration (ms) from its container metadata; 0 if unavailable. */
    private fun readDurationMs(context: Context, path: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, getUriForFile(context, path))
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun configureVideo(viewHolder: ConversationViewHolder, path: File, displayName: String?) {
        val context = viewHolder.itemView.context
        val imageView = viewHolder.video ?: return
        val cardLayout = viewHolder.mLayout as? CardView ?: return
        var previewWidth = 0
        var previewHeight = 0
        imageView.tag = path
        val request = Glide.with(context)
            .asBitmap()
            .load(path)
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .placeholder(R.drawable.video_thumbnail_fallback)
            .error(R.drawable.video_thumbnail_fallback)
            .dontAnimate()
        if (viewHolder.isFeedPost) {
            request.centerCrop().into(imageView)
        } else {
            request
                .override(mPictureMaxSize)
                .listener(object : RequestListener<Bitmap> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Bitmap>,
                        isFirstResource: Boolean
                    ): Boolean = false

                    override fun onResourceReady(
                        resource: Bitmap,
                        model: Any,
                        target: Target<Bitmap>,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean {
                        if (imageView.tag != path) return false
                        previewWidth = resource.width
                        previewHeight = resource.height
                        val maxDim = max(resource.width, resource.height)
                        if (maxDim > 0) {
                            imageView.layoutParams = imageView.layoutParams.apply {
                                width = resource.width * mPictureMaxSize / maxDim
                                height = resource.height * mPictureMaxSize / maxDim
                            }
                        }
                        return false
                    }
                })
                .into(imageView)
        }

        ContextCompat.getDrawable(context, R.drawable.baseline_play_arrow_24)
            ?.mutate()?.let { drawable ->
            DrawableCompat.setTint(drawable, Color.WHITE)
            cardLayout.foreground = drawable
            cardLayout.foregroundGravity = Gravity.CENTER
        }

        imageView.setOnClickListener {
            if (!path.exists()) {
                Toast.makeText(context, R.string.video_not_found, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try {
                val contentUri = getUriForFile(context, path, displayName)
                val intent = Intent(context, MediaViewerActivity::class.java)
                    .setAction(Intent.ACTION_VIEW)
                    .setDataAndType(contentUri, "video/*")
                    .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra("video_width", if (previewWidth > 0) previewWidth else imageView.width)
                    .putExtra("video_height", if (previewHeight > 0) previewHeight else imageView.height)
                val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
                    conversationFragment.requireActivity(),
                    imageView,
                    "video"
                )
                conversationFragment.startActivityForResult(intent, 3006, options.toBundle())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open video in MediaViewerActivity", e)
            }
        }
    }

    /**
     * Display and manage the popup that allows user to react/reply/share/edit/delete message ...
     */
    private fun openItemMenu(
        viewHolder: ConversationViewHolder,
        view: View,
        interaction: Interaction,
        showEmojiPicker: Boolean = false
    ) {
        MenuConversationBinding.inflate(LayoutInflater.from(view.context)).apply {
            val history = interaction.historyObservable.blockingFirst()
            val isDeleted = interaction is TextMessage && interaction.body.isNullOrEmpty()
            val isFileMenu = interaction is DataTransfer && interaction.isComplete
            val reactionButtons = listOf(convActionEmoji1, convActionEmoji2, convActionEmoji3, convActionEmoji4)

            fun updateActions() {
                val canReact = presenter.hasPermission(Conversation.Permission.Reaction)
                val canRemoveReaction = presenter.hasPermission(Conversation.Permission.Delete)
                convActionEdit.isVisible = !isDeleted && !interaction.isIncoming && interaction is TextMessage &&
                    presenter.hasPermission(Conversation.Permission.Edit)
                convActionDelete.isVisible = !isDeleted && !interaction.isIncoming && presenter.canDeleteMessage(interaction)
                convActionReply.isVisible = presenter.canSendText(interaction.messageId) || presenter.canSendFile(interaction.messageId)
                convActionMore.isVisible = canReact
                reactionButtons.forEach { it.root.isVisible = canReact || (it.chip.isChecked && canRemoveReaction) }
                if (!canReact) {
                    emojiPicker.isVisible = false
                    menuActions.isVisible = true
                }
            }

            // Configure what should be displayed
            convActionFileOpen.isVisible = isFileMenu
            convActionFileSave.isVisible = isFileMenu
            convActionFileDelete.isVisible = isFileMenu
            convActionCopyText.isVisible = !isDeleted && interaction !is DataTransfer
            updateActions()
            if (showEmojiPicker && presenter.hasPermission(Conversation.Permission.Reaction)) {
                menuActions.isVisible = false
                emojiPicker.isVisible = true
            }
            convActionHistory.isVisible = !isDeleted && history.size > 1
            root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)

            // The popup that display all the buttons
            val popupWindow = PopupWindow(
                root, LinearLayout.LayoutParams.WRAP_CONTENT, root.measuredHeight, false
            )
            popupWindow.isOutsideTouchable = true
            popupWindow.elevation = view.context.resources.getDimension(R.dimen.call_preview_elevation)
            popupWindow.showAsDropDown(view)

            val textViews = reactionButtons.map { it.chip }

            convActionEmoji1.chip.text = view.context.getString(R.string.default_emoji_1)
            convActionEmoji2.chip.text = view.context.getString(R.string.default_emoji_2)
            convActionEmoji3.chip.text = view.context.getString(R.string.default_emoji_3)
            convActionEmoji4.chip.text = view.context.getString(R.string.default_emoji_4)

            // Subscribe on reactions to allows user to see which reaction he already selected.
            val disposable = Observable.combineLatest(
                interaction.reactionObservable, presenter.messagingPermissions
            ) { reactions, _ -> reactions }
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe { reactions ->
                    textViews.forEach { textView ->
                        // Set checked reactions already sent.
                        textView.isChecked = reactions.any {
                            (textView.text == it.body) && (it.contact?.isUser == true)
                        }
                    }
                    updateActions()
                    root.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
                    popupWindow.update(root.measuredWidth, root.measuredHeight)
                }
            viewHolder.compositeDisposable.add(disposable)

            popupWindow.setOnDismissListener {
                if (!viewHolder.isFeedPost) {
                    val type = viewHolder.type.transferType
                    if (convColor != 0 && (interaction.type == Interaction.InteractionType.TEXT
                                || type == MessageType.TransferType.FILE
                                || type == MessageType.TransferType.AUDIO ) && !interaction.isIncoming
                    ) {
                        view.background?.setTint(convColor)
                    } else view.background?.setTintList(null)
                }

                viewHolder.compositeDisposable.remove(disposable)
            }

            // Callback executed when emoji is clicked.
            // We want to know if the reaction is already set.
            // If set we want to remove, else we want to append.
            val emojiCallback = View.OnClickListener { view ->
                // Subscribe to know which are the current reactions.
                viewHolder.compositeDisposable.add(interaction.reactionObservable
                    .observeOn(DeviceUtils.uiScheduler)
                    .firstOrError()
                    .subscribe { reactions ->
                        // Try to find a reaction having corresponding to the one clicked.
                        val reaction = reactions.firstOrNull {
                            (it.body == (view as TextView).text) && (it.contact?.isUser == true)
                        }
                        if (reaction != null)
                        // Previously, it was not forbidden to send multiple times the same
                        // reaction. Hence, we only remove the first one.
                            presenter.removeReaction(reaction)
                        else // If null, it means we didn't find anything. So let's send it.
                            presenter.sendReaction(interaction, (view as TextView).text)
                        popupWindow.dismiss()
                    }
                )
            }
            textViews.forEach { it.setOnClickListener(emojiCallback) } // Set callback

            // Configure reply
            convActionReply.setOnClickListener {
                presenter.startReplyTo(interaction)
                popupWindow.dismiss()
            }
            emojiPicker.setOnEmojiPickedListener {
                presenter.sendReaction(interaction, it.emoji)
                popupWindow.dismiss()
            }
            convActionMore.setOnClickListener {
                val newState = menuActions.isVisible
                menuActions.isVisible = !newState
                emojiPicker.isVisible = newState
                popupWindow.let {
                    root.measure(root.width, View.MeasureSpec.UNSPECIFIED)
                    it.height = root.measuredHeight
                    it.dismiss()
                    it.showAsDropDown(view)
                }
            }

            // Open file
            convActionFileOpen.setOnClickListener {
                presenter.openFile(interaction)
            }

            // Save file
            convActionFileSave.setOnClickListener {
                presenter.saveFile(interaction)
            }

            // Manage copy
            convActionCopyText.setOnClickListener {
                conversationFragment.requireContext()
                    .let { copyAndShow(it, it.getString(R.string.clip_message), interaction.body) }
                popupWindow.dismiss()
            }

            convActionFileDelete.setOnClickListener {
                presenter.deleteConversationFile(interaction)
            }

            // Manage Edit and Delete actions
            if (!interaction.isIncoming) {
                // Edit
                convActionEdit.setOnClickListener {
                    try {
                        val i = Intent(it.context, MessageEditActivity::class.java)
                            .setData(
                                Uri.withAppendedPath(
                                    ConversationPath.toUri(
                                        interaction.account!!,
                                        interaction.conversationId!!
                                    ), interaction.messageId
                                )
                            )
                            .setAction(Intent.ACTION_EDIT)
                            .putExtra(
                                Intent.EXTRA_TEXT,
                                viewHolder.mMessageBubble!!.getText().toString()
                            )
                        val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
                            conversationFragment.requireActivity(),
                            viewHolder.mMessageBubble!!,
                            "messageEdit"
                        )
                        conversationFragment.startActivityForResult(
                            i,
                            ConversationFragment.REQUEST_CODE_EDIT_MESSAGE,
                            options.toBundle()
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Can't open picture", e)
                    }
                    popupWindow.dismiss()
                }

                // Delete
                convActionDelete.setOnClickListener {
                    presenter.deleteConversationItem(interaction)
                    popupWindow.dismiss()
                }
            } else {
                convActionEdit.setOnClickListener(null)
                convActionDelete.setOnClickListener(null)
            }

            // Share
            convActionShare.setOnClickListener {
                if (interaction is DataTransfer)
                    presenter.shareFile(interaction)
                else if (interaction is TextMessage)
                    presenter.shareText(interaction)
                popupWindow.dismiss()
            }

            // Message history
            if (convActionHistory.isVisible)
                convActionHistory.setOnClickListener {
                    viewHolder.compositeDisposable.add(
                        interaction.historyObservable.firstOrError().subscribe { c ->
                            Log.w(TAG, "Message history ${c.size}")
                            c.forEach {
                                Log.w(TAG, "Message ${it.type} ${it.body} $it")
                            }
                            MaterialAlertDialogBuilder(it.context)
                                .setTitle(it.context.getString(R.string.menu_message_history))
                                .setItems(c.filterIsInstance<TextMessage>().map { it.body!! }
                                    .toTypedArray())
                                { dialog, _ -> dialog.dismiss() }
                                .create()
                                .show()
                        }
                    )
                    popupWindow.dismiss()
                }
        }
    }

    private fun configureForFileInfo(
        viewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int
    ) {
        val context = viewHolder.itemView.context
        val file = interaction as DataTransfer
        val path = presenter.deviceRuntimeService.getConversationPath(file)
        val timeString = TextUtils.timestampToTime(context, formatter, file.timestamp)
        viewHolder.mFileTime?.apply {
            text = timeString
            isVisible = !viewHolder.isFeedPost
        }

        if (interaction.transferStatus == TransferStatus.FILE_REMOVED) {
            // handle in the same way as removed text
            configureForTextMessage(viewHolder, interaction, position)
            return
        }

        viewHolder.compositeDisposable.add(timestampUpdateTimer
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe {
            viewHolder.mFileSize?.text = when (val status = file.transferStatus) {
                TransferStatus.TRANSFER_FINISHED -> Formatter.formatFileSize(context, file.totalSize)
                TransferStatus.TRANSFER_ONGOING -> String.format("%s / %s - %s",
                    Formatter.formatFileSize(context, file.bytesProgress),
                    Formatter.formatFileSize(context, file.totalSize),
                    TextUtils.getReadableFileTransferStatus(context, status)
                )
                else -> String.format(Formatter.formatFileSize(context, file.totalSize))
            }
        })

        val isDateShown = !viewHolder.isFeedPost && hasPermanentDateString(file, position)
        val msgSequenceType = if (viewHolder.isFeedPost) SequenceType.SINGLE else getMsgSequencing(position, isDateShown)
        configureTimestamp(viewHolder, file, isDateShown)
        configureSender(viewHolder, interaction, position, msgSequenceType)
        val type = viewHolder.type.transferType
        val longPressView = when (type) {
            MessageType.TransferType.IMAGE -> viewHolder.mImage
            MessageType.TransferType.VIDEO -> viewHolder.video
            MessageType.TransferType.AUDIO -> viewHolder.mAudioInfoLayout
            else -> viewHolder.mFileInfoLayout
        } ?: return

        val usesChatBubble = !viewHolder.isFeedPost &&
            (type == MessageType.TransferType.AUDIO || type == MessageType.TransferType.FILE)
        if (usesChatBubble) {
            longPressView.applyMessageBubbleCorners(
                msgBGLayouts[msgSequenceType.ordinal + (if (file.isIncoming) 4 else 0)],
                uniformCorners = msgSequenceType == SequenceType.SINGLE
            ).setTintList(null)
        }

        longPressView.setOnLongClickListener { v: View ->
            if (usesChatBubble) {
                if (file.isIncoming) {
                    longPressView.background.setTint(context.getColor(R.color.grey_500))
                } else {
                    longPressView.background.setTint(convColorTint)
                }
            }
            openItemMenu(viewHolder, v, file)
            true
        }

        val isMessageSeparationNeeded = !viewHolder.isFeedPost && isMessageSeparationNeeded(isDateShown, position)
        when (type) {
            MessageType.TransferType.IMAGE -> {
                // Add margin if message need to be separated.
                viewHolder.mAnswerLayout?.updateLayoutParams<MarginLayoutParams> {
                    topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                        .getDimensionPixelSize(R.dimen.conversation_message_separation)
                }
                configureImage(viewHolder, path, file.body)
            }

            MessageType.TransferType.VIDEO -> {
                // Add margin if message need to be separated.
                viewHolder.mAnswerLayout?.updateLayoutParams<MarginLayoutParams> {
                    topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                        .getDimensionPixelSize(R.dimen.conversation_message_separation)
                }
                configureVideo(viewHolder, path, file.body)
            }

            MessageType.TransferType.AUDIO -> {
                // Add margin if message need to be separated.
                viewHolder.mAudioLayout?.updateLayoutParams<MarginLayoutParams> {
                    topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                        .getDimensionPixelSize(R.dimen.conversation_message_separation)
                }
                viewHolder.mAudioInfoLayout?.setOnClickListener(null)
                val tint = if (file.isOutgoing) convColor
                    else context.getColor(R.color.conversation_secondary_background)
                viewHolder.mAudioInfoLayout?.background?.setTint(tint)
                if (viewHolder.isFeedPost)
                    viewHolder.mMsgTxt?.setTextColor(context.getColor(
                        if (file.isOutgoing) R.color.white else R.color.colorOnSurface
                    ))
                configureAudio(viewHolder, path, file.isOutgoing, file.fileId)
            }

            MessageType.TransferType.FILE -> {
                // Add margin if message need to be separated.
                viewHolder.mLayout?.updateLayoutParams<MarginLayoutParams> {
                    topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                        .getDimensionPixelSize(R.dimen.conversation_message_separation)
                }

                val status = file.transferStatus
                (viewHolder.mIcon?.drawable as? Animatable)?.stop()
                viewHolder.mIcon?.setPadding(res.getDimensionPixelSize(R.dimen.padding_large))
                viewHolder.mIcon?.setClipToOutline(true)
                viewHolder.mIcon?.imageTintList = if (viewHolder.isFeedPost)
                    ColorStateList.valueOf(MaterialColors.getColor(longPressView, com.google.android.material.R.attr.colorOnSurfaceVariant))
                else context.getColorStateList(R.color.file_icon_out)
                if (!viewHolder.isFeedPost)
                    viewHolder.mIcon?.backgroundTintList = context.getColorStateList(if (file.isOutgoing) R.color.file_icon_background_out else R.color.file_icon_background_in)
                viewHolder.mFileTitle?.text = file.displayName
                viewHolder.mFileInfoLayout?.setOnClickListener(null)
                // Set the tint of the file background
                if (!viewHolder.isFeedPost && file.isOutgoing)
                    viewHolder.mFileInfoLayout?.background?.setTint(convColor)

                when {
                    !file.hasExactContent && (status == TransferStatus.TRANSFER_AWAITING_HOST ||
                        status == TransferStatus.FILE_AVAILABLE || status.isError) -> {
                        viewHolder.progress?.hide()
                        viewHolder.mIcon?.setImageResource(
                            if (status.isError) R.drawable.baseline_warning_24
                            else R.drawable.download_24px
                        )
                        viewHolder.mFileInfoLayout?.setOnClickListener { presenter.acceptFile(file) }
                    }

                    status == TransferStatus.TRANSFER_ONGOING -> {
                        val anim = (viewHolder.mIcon?.drawable as? AnimatedVectorDrawableCompat)
                            ?: AnimatedVectorDrawableCompat.create(
                                context, R.drawable.ic_file_download_anim
                            )?.also { viewHolder.mIcon?.setImageDrawable(it) }
                        if (anim != null && !anim.isRunning) {
                            anim.start()
                        }
                        viewHolder.progress?.max = (file.totalSize / 1024).toInt()
                        viewHolder.progress?.setProgress((file.bytesProgress / 1024).toInt(), true)
                        viewHolder.progress?.show()
                        viewHolder.mFileInfoLayout?.setOnClickListener(null)
                    }

                    else -> {
                        viewHolder.progress?.hide()
                        viewHolder.mIcon?.setImageResource(
                            if (status.isError) R.drawable.baseline_warning_24
                            else R.drawable.baseline_attach_file_24
                        )
                        val uri = try { getUriForFile(context, path) } catch (e: Exception) { return }
                        if (context.contentResolver.getType(uri) == "application/pdf") {
                            val size = res.getDimensionPixelSize(R.dimen.conversation_file_preview)
                            viewHolder.compositeDisposable.add(Single
                                .fromCallable { BitmapUtils.documentToBitmap(context, uri, size, size)!! }
                                .subscribeOn(Schedulers.computation())
                                .observeOn(DeviceUtils.uiScheduler)
                                .subscribe({ bitmap ->
                                    viewHolder.mIcon?.setPadding(0)
                                    viewHolder.mIcon?.imageTintList = null
                                    viewHolder.mIcon?.backgroundTintList = context.getColorStateList(R.color.white)
                                    viewHolder.mIcon?.setImageBitmap(bitmap)
                                }) {
                                    Log.w(TAG, "Error loading PDF preview", it)
                                })
                        }
                        viewHolder.mFileInfoLayout?.setOnClickListener { presenter.openFile(file) }
                    }
                }
            }
        }
    }

    private fun configureForTypingIndicator(viewHolder: ConversationViewHolder) {
        // Set the alignment of the typing indicator.
        val layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        if (presenter.isGroup()) {
            layoutParams.setMargins(
                res.getDimensionPixelSize(R.dimen.margin_with_avatar), 0, 0, 0
            )
        } else {
            layoutParams.setMargins(
                res.getDimensionPixelSize(R.dimen.conditional_left_conversation_margin), 0, 0, 0
            )
        }
        viewHolder.mTypingIndicatorLayout?.layoutParams = layoutParams
        // Attach starts the animation; a rebind of a row that is already attached keeps it going.
        startTypingAnimation(viewHolder)
    }

    /**
     * Animates the typing indicator of [holder] for as long as the row is attached and the
     * conversation is visible, and not a frame longer.
     *
     * The bounce animators are plain objectAnimators inside <set>s; an AnimatorSet ignores
     * repeatCount, so the drawable plays ONE bounce (~0.8 s) and stops. It must be restarted from
     * onAnimationEnd -- without that the dots freeze after the first bounce.
     *
     * The restart is what used to leak (one never-ending animator per indicator ever shown, still
     * requesting Choreographer frames in the background), because an AnimatedVectorDrawable is only
     * stopped by an explicit stop(). So: one drawable and one callback per view holder, created
     * once; the callback restarts only while the holder is in [typingHolders] and
     * [typingAnimationsActive]; detach and the fragment's onStop stop it, and nothing restarts it.
     */
    private fun startTypingAnimation(holder: ConversationViewHolder) {
        val icon = holder.mIcon ?: return
        val anim = icon.drawable as? AnimatedVectorDrawableCompat
            ?: AnimatedVectorDrawableCompat.create(icon.context, R.drawable.typing_indicator_animation)
                ?.also { avd ->
                    icon.setImageDrawable(avd)
                    avd.registerAnimationCallback(object : Animatable2Compat.AnimationCallback() {
                        override fun onAnimationEnd(drawable: Drawable?) {
                            // Posted: restarting from inside the end callback of the same set is
                            // re-entrant. Re-checked when it runs, as stop() also ends the set.
                            icon.post {
                                if (typingAnimationsActive && holder in typingHolders
                                    && icon.drawable === avd && !avd.isRunning)
                                    avd.start()
                            }
                        }
                    })
                }
            ?: return
        if (typingAnimationsActive && holder in typingHolders && !anim.isRunning)
            anim.start()
    }

    /**
     * Configures the background of the message bubble.
     * It changes if it's an incoming/outgoing message, it position or if it's an emoji.
     * ResIndex indicates how is considered the message (first, single, last, etc.).
     */
    private fun updateMessageBackground(
        context: Context, messageBubble: MessageBubble,
        messageSequenceType: SequenceType,
        isOnlyEmoji: Boolean, isReplying: Boolean, isDeleted: Boolean, isIncoming: Boolean,
    ) {
        if (isOnlyEmoji && !isReplying)
            messageBubble.background = null
        else {
            // Manage layout for standard message. Index refers to msgBGLayouts array.
            val resIndex = if (isReplying && !isDeleted) {
                // Reply message incoming, first or single.
                if (isIncoming)
                    if (messageSequenceType == SequenceType.FIRST) 11 else 10
                // Reply message outgoing, first or single
                else if (messageSequenceType == SequenceType.FIRST) 9 else 8
            } else {
                // Standard message, incoming or outgoing and first, single or last.
                messageSequenceType.ordinal + (if (isIncoming) 1 else 0) * 4
            }

            messageBubble.background = ContextCompat.getDrawable(context, msgBGLayouts[resIndex])

            if (isReplying && convColor != 0 && !isDeleted && !isIncoming) {
                // Drawable is a layer list. Only need to change the color of the main bubble.
                (messageBubble.background as LayerDrawable).apply {
                    (findDrawableByLayerId(R.id.main_bubble) as GradientDrawable)
                        .setColor(convColor)
                }
            } else if (convColor != 0 && !isIncoming) messageBubble.setBubbleColor(convColor)
        }
    }

    /** Configures the background of the LinkPreview to follow shape of MessageBubble. */
    private fun updateLinkPreviewBackground(
        linkPreviewLayout: ViewGroup,
        messageSequenceType: SequenceType,
    ) {
        when (messageSequenceType) {
            SequenceType.FIRST, SequenceType.MIDDLE -> {
                linkPreviewLayout.setBackgroundResource(R.drawable.linkpreview_bg_out_first_or_middle)
            }
            SequenceType.LAST, SequenceType.SINGLE -> {
                linkPreviewLayout.setBackgroundResource(R.drawable.linkpreview_bg_out_last_or_single)
            }
        }
    }

    /**
     * Configures the viewHolder to display a classic text message, ie. not a call info text message
     *
     * @param viewHolder The conversation viewHolder
     * @param interaction    The conversation element to display
     * @param position       The position of the viewHolder
     */
    private fun configureForTextMessage(
        viewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int
    ) {
        val context = viewHolder.itemView.context
        val account = interaction.account ?: return
        val contact = interaction.contact ?: return
        val isDeleted = interaction.body.isNullOrEmpty() || interaction.transferStatus == TransferStatus.FILE_REMOVED
        val isEdited = interaction.history.size > 1
        val isReplying = !viewHolder.isFeedPost && showsReplyPreview(interaction.replyToId, threadRootId)

        val messageBubble = viewHolder.mMessageBubble ?: return
        val replyBubble = viewHolder.mReplyBubble
        val answerLayout = viewHolder.mAnswerLayout

        val isDateShown = !viewHolder.isFeedPost && hasPermanentDateString(interaction, position)
        val msgSequenceType = if (viewHolder.isFeedPost) SequenceType.SINGLE else getMsgSequencing(position, isDateShown)

        val message = interaction.body?.trim() ?: ""
        val messageTime = if (viewHolder.isFeedPost) null
            else TextUtils.timestampToTime(context, formatter, interaction.timestamp)

        // Add margin if message need to be separated.
        val isMessageSeparationNeeded = isMessageSeparationNeeded(isDateShown, position)
        viewHolder.mMessageLayout?.updateLayoutParams<MarginLayoutParams> {
            topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                .getDimensionPixelSize(R.dimen.conversation_message_separation)
        }

        messageBubble.setBubbleColor(null)
        // Manage the update of the timestamp
        configureTimestamp(viewHolder, interaction, isDateShown)

        // If in a replying bubble, we need to overlap the message bubble
        // with the answered message bubble.
        if (isReplying && !isDeleted)
            messageBubble.updateLayoutParams<MarginLayoutParams> {
                topMargin = context.resources.getDimensionPixelSize(R.dimen.conversation_reply_overlap)
            }
        else messageBubble.updateLayoutParams<MarginLayoutParams> { topMargin = 0 }

        // Manage the background of the message bubble.
        if (!viewHolder.isFeedPost) updateMessageBackground(
            context, messageBubble, msgSequenceType,
            isOnlyEmoji = StringUtils.isOnlyEmoji(message),
            isReplying = isReplying,
            isDeleted = isDeleted,
            isIncoming = interaction.isIncoming
        )

        // Manage long press.
        messageBubble.setOnLongClickListener { v: View ->
            openItemMenu(viewHolder, v, interaction)
            if (!viewHolder.isFeedPost) {
                if (interaction.isIncoming)
                    messageBubble.setBubbleColor(context.getColor(R.color.grey_500))
                else messageBubble.setBubbleColor(convColor)
            }
            true
        }

        // Manage the message content.
        answerLayout?.visibility = View.GONE
        if (StringUtils.isOnlyEmoji(message) && !isReplying) {
            messageBubble.updateEmoji(message, messageTime, isEdited)
        } else {
            val markdown = try {
                markwon.toMarkdown(message)
            } catch (_: Exception) {
                message
            }
            messageBubble.updateStandard(markdown, messageTime, isEdited)

            // Manage layout for message with a link inside.
            if (showLinkPreviews && !isDeleted) {
                val cachedPreview = interaction.preview as? Maybe<PreviewData> ?: LinkPreview
                        .getFirstUrl(message)
                        .flatMap { url -> LinkPreview.load(url) }
                        .cache()
                        .apply { interaction.preview = this }

                viewHolder.compositeDisposable.add(cachedPreview
                    .observeOn(DeviceUtils.uiScheduler)
                    .subscribe({ data ->
                        val linkPreviewLayout = viewHolder.mAnswerLayout ?: return@subscribe
                        Log.w(TAG, "got preview $data")
                        val image = viewHolder.mImage ?: return@subscribe
                        if (data.imageUrl.isNotEmpty()) {
                            Glide.with(context)
                                .load(data.imageUrl)
                                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                                .centerCrop()
                                .into(image)
                            image.visibility = View.VISIBLE
                        } else {
                            image.visibility = View.GONE
                        }
                        viewHolder.mHistTxt?.text = data.title
                        if (data.description.isNotEmpty()) {
                            viewHolder.mHistDetailTxt?.visibility = View.VISIBLE
                            viewHolder.mHistDetailTxt?.text = data.description
                        } else {
                            viewHolder.mHistDetailTxt?.visibility = View.GONE
                        }
                        updateLinkPreviewBackground(
                            linkPreviewLayout = linkPreviewLayout,
                            messageSequenceType = msgSequenceType
                        )
                        linkPreviewLayout.visibility = View.VISIBLE
                        val url = data.baseUrl.toUri()
                        viewHolder.mPreviewDomain?.text = url.host
                        linkPreviewLayout.setOnClickListener {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, url))
                            } catch (_: Exception) {
                                Toast.makeText(context, R.string.conversation_open_file_error, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) { e -> Log.e(TAG, "Can't load preview", e) })
            } else answerLayout?.visibility = View.GONE
        }

        configureSender(viewHolder, interaction, position, msgSequenceType)

        // Manage deleted message.
        if (isDeleted) {
            replyBubble?.visibility = View.GONE
            if (interaction.isIncoming) {
                viewHolder.compositeDisposable.add(
                    presenter.contactService
                        .observeContact(account, contact, false)
                        .observeOn(DeviceUtils.uiScheduler)
                        .subscribe { username ->
                            messageBubble.updateDeleted(messageTime, username.displayName)
                        }
                )
            } else {
                messageBubble.updateDeleted(
                    messageTime,
                    context.getString(R.string.conversation_info_contact_you)
                )
            }
            messageBubble.setOnLongClickListener(null)
        }
    }

    /**
     * The announcement of a document the conversation writes together.
     *
     * The commit only says a document was created, so the name shown is asked
     * of the daemon rather than read from the commit: a document renamed since
     * would otherwise keep its first name here for ever.
     */
    private fun configureForCollabDocument(
        viewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int
    ) {
        val context = viewHolder.itemView.context
        val document = interaction as CollabDocument
        val card = viewHolder.itemView.findViewById<View>(R.id.collab_doc_card)
        val nameView = viewHolder.itemView.findViewById<TextView>(R.id.collab_doc_name)
        val subtitleView = viewHolder.itemView.findViewById<TextView>(R.id.collab_doc_subtitle)

        viewHolder.mMsgDetailTxtPerm?.apply {
            if (hasPermanentDateString(document, position)
                || getPreviousInteractionFromPosition(position) == null) {
                isVisible = true
                text = TextUtils.timestampToDate(context, formatter, document.timestamp)
            } else isVisible = false
        }

        val fallback = document.name.ifEmpty { context.getString(R.string.collab_untitled) }
        nameView?.text = fallback

        // An announcement can only ever be edited to retire the document, so an
        // edited one means the document is gone. Read from the message itself:
        // this runs for every row that scrolls by, and asking the daemon would
        // walk the whole conversation log each time.
        var removed = document.history.size > 1
        fun showRemoval() {
            nameView?.apply {
                paintFlags = if (removed) paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                else paintFlags and Paint.STRIKE_THRU_TEXT_FLAG.inv()
                alpha = if (removed) DIMMED_ALPHA else 1f
            }
            subtitleView?.text = context.getString(
                if (removed) R.string.collab_document_removed
                else R.string.collab_editable_document)
            // A retired announcement opens nothing, so it stops answering taps
            // rather than answer them with silence.
            card?.isEnabled = !removed
        }
        showRemoval()

        val accountId = document.account
        val conversationId = document.conversationId
        if (accountId == null || conversationId == null) {
            card?.setOnClickListener(null)
            return
        }

        val conversationUri = net.jami.model.Uri.fromId(conversationId)
        val collaboration = presenter.collaborationService
        viewHolder.compositeDisposable.add(collaboration
            .name(accountId, conversationUri, document.documentId)
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe({ name -> nameView?.text = name.ifEmpty { fallback } },
                { nameView?.text = fallback }))
        viewHolder.compositeDisposable.add(collaboration.documentsRenamed
            .filter {
                it.accountId == accountId && it.conversationId == conversationId
                        && it.documentId == document.documentId
            }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe { nameView?.text = it.name.ifEmpty { fallback } })
        viewHolder.compositeDisposable.add(collaboration
            .removalsFor(accountId, conversationUri, document.documentId)
            // Only a removal for every member retires the announcement. One that
            // took the document off this device alone leaves it announced and
            // leaves this card live: tapping it is what fetches it back.
            .filter { it }
            .observeOn(DeviceUtils.uiScheduler)
            .subscribe {
                removed = true
                showRemoval()
            })

        card?.setOnClickListener {
            if (removed) return@setOnClickListener
            context.startActivity(CollabEditorActivity.intent(
                context, accountId, conversationUri, document.documentId,
                nameView?.text?.toString()
            ))
        }
    }

    private fun configureForContactEvent(
        viewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int
    ) {
        val context = viewHolder.itemView.context
        val event = interaction as ContactEvent
        Log.w(TAG,
            "configureForContactEvent ${event.account} ${event.event} ${event.contact} ${event.author} "
        )
        // Manage the date of the event.
        val isDateShown = hasPermanentDateString(event, position)
        viewHolder.mMsgDetailTxt?.apply {
            if (isDateShown || getPreviousInteractionFromPosition(position) == null) {
                visibility = View.VISIBLE
                text = TextUtils.timestampToDate(context, formatter, event.timestamp)
            } else {
                visibility = View.GONE
            }
        }
        val timestamp = TextUtils.timestampToTime(context, formatter, event.timestamp)

        if (event.event == ContactEvent.Event.FEED_CREATED) {
            viewHolder.mMsgTxt?.text = context.getString(R.string.feed_created_at, timestamp)
        } else if (interaction.isSwarm) {
            viewHolder.compositeDisposable.add(
                presenter.contactService.observeContact(event.account!!, event.contact!!, false)
                    .observeOn(DeviceUtils.uiScheduler)
                .subscribe { vm ->
                    val eventString = context.getString(when (event.event) {
                        ContactEvent.Event.ADDED -> R.string.conversation_contact_added
                        ContactEvent.Event.INVITED -> R.string.conversation_contact_invited
                        ContactEvent.Event.REMOVED -> R.string.conversation_contact_left
                        ContactEvent.Event.BLOCKED -> R.string.conversation_contact_blocked
                        ContactEvent.Event.UNBLOCKED -> R.string.conversation_contact_unblocked
                        else -> R.string.hist_contact_added
                    }, vm.displayName)
                    viewHolder.mMsgTxt?.text = "$eventString, $timestamp"
                })
        } else {
            val eventString = context.getString(when (event.event) {
                ContactEvent.Event.ADDED -> R.string.hist_contact_added
                ContactEvent.Event.INVITED -> R.string.hist_contact_invited
                ContactEvent.Event.REMOVED -> R.string.hist_contact_left
                ContactEvent.Event.BLOCKED -> R.string.hist_contact_blocked
                ContactEvent.Event.UNBLOCKED -> R.string.hist_contact_unblocked
                ContactEvent.Event.INCOMING_REQUEST -> R.string.hist_invitation_received
                else -> R.string.hist_contact_added
            })
            viewHolder.mMsgTxt?.text = "$eventString, $timestamp"
        }
    }

    private fun configureSender(
        viewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int,
        sequenceType: SequenceType,
    ) {
        val avatar = viewHolder.mAvatar
        val peerDisplayName = viewHolder.mPeerDisplayName
        if (!viewHolder.isFeedPost && presenter.isGroup() && interaction.isIncoming) {
            val contact = interaction.contact ?: return
            val account = interaction.account ?: return
            val endOfSeq = sequenceType == SequenceType.LAST || sequenceType == SequenceType.SINGLE
            avatar?.let {
                if (endOfSeq) {
                    avatar.setAvatar(conversationFragment.getConversationAvatar(contact.primaryNumber))
                    avatar.visibility = View.VISIBLE
                } else if (position == lastMsgPos - 1) {
                    ActionHelper.startFadeOutAnimation(avatar)
                } else {
                    avatar.setAvatar(null)
                    avatar.visibility = View.INVISIBLE
                }
            }
            val startOfSeq = sequenceType == SequenceType.FIRST || sequenceType == SequenceType.SINGLE
            peerDisplayName?.apply {
                if (startOfSeq) {
                    visibility = View.VISIBLE
                    viewHolder.compositeDisposable.add(
                        presenter.contactService
                            .observeContact(account, contact, false)
                            .observeOn(DeviceUtils.uiScheduler)
                            .subscribe { text = it.displayName }
                    )
                } else {
                    visibility = View.GONE
                    text = null
                }
            }
        } else {
            avatar?.visibility = View.GONE
            peerDisplayName?.visibility = View.GONE
        }
    }

    /**
     * Message Separation is used to highlight two groups of messages.
     * Text, calls and transfers share groups with gaps of at most one hour.
     * We don't need message separation if:
     * - The message is the first of the conversation
     * - The message is the first of the day (date already shown)
     */
    private fun isMessageSeparationNeeded(
        isDateShown: Boolean,
        messagePosition: Int,
    ): Boolean = getPreviousInteractionFromPosition(messagePosition)?.let { firstInteraction ->
        val secondInteraction = mInteractions[messagePosition]
        !isDateShown && isSeqBreak(firstInteraction, secondInteraction)
    } ?: false

    /**
     * Configures the viewHolder to display a call info text message, ie. not a classic text message
     *
     * @param convViewHolder The conversation viewHolder
     * @param interaction    The conversation element to display
     */
    private fun configureForCallInfo(
        convViewHolder: ConversationViewHolder,
        interaction: Interaction,
        position: Int
    ) {
        val context = convViewHolder.itemView.context
        // Reset the scale of the icon
        convViewHolder.mIcon?.scaleX = 1f

        // In the case were it is not a swarm (legacy call or SIP?)
        if (!interaction.isSwarm) {
            convViewHolder.mCallInfoLayout?.apply {
                background?.setTintList(null) // Remove the tint

                //TODO define popup menu to invoke in onLongClickListener
//                setOnLongClickListener {
//                    background?.setTint(context.getColor(R.color.grey_500))
//                    false
//                }
            }
        }

        val callHistory = interaction as CallHistory

        val peerDisplayName = convViewHolder.mPeerDisplayName
        val avatar = convViewHolder.mAvatar

        val account = interaction.account ?: return
        val contact = callHistory.contact ?: return
        val isDateShown = hasPermanentDateString(callHistory, position)
        val msgSequenceType = getMsgSequencing(position, isDateShown)

        val endOfSeq = msgSequenceType == SequenceType.LAST
                || msgSequenceType == SequenceType.SINGLE
        val startOfSeq = msgSequenceType == SequenceType.FIRST
                || msgSequenceType == SequenceType.SINGLE
        val resIndex = msgSequenceType.ordinal + (if (callHistory.isIncoming) 1 else 0) * 4

        // Add margin if message need to be separated.
        val isMessageSeparationNeeded = isMessageSeparationNeeded(isDateShown, position)
        convViewHolder.mCallLayout?.updateLayoutParams<MarginLayoutParams> {
            topMargin = if (!isMessageSeparationNeeded) 0 else context.resources
                .getDimensionPixelSize(R.dimen.conversation_message_separation)
        }

        // Only show the avatar if it is a group conversation
        if (presenter.isGroup()) {
            // Manage animation for avatar.
            // To only display the avatar of the last message.
            if (endOfSeq) {
                avatar?.setAvatar(conversationFragment.getConversationAvatar(contact.primaryNumber))
                avatar?.visibility = View.VISIBLE
            } else {
                if (position == lastMsgPos - 1) {
                    avatar?.let { ActionHelper.startFadeOutAnimation(avatar) }
                } else {
                    avatar?.setAvatar(null)
                    avatar?.visibility = View.INVISIBLE
                }
            }
        } else avatar?.visibility = View.GONE

        // Show the name of the contact if it is a group conversation
        peerDisplayName?.apply {
            if (presenter.isGroup() && startOfSeq) {
                visibility = View.VISIBLE
                convViewHolder.compositeDisposable.add(
                    presenter.contactService
                        .observeContact(account, contact, false)
                        .observeOn(DeviceUtils.uiScheduler)
                        .subscribe { text = it.displayName }
                )
            } else visibility = View.GONE
        }

        // Manage the update of the timestamp
        configureTimestamp(convViewHolder, interaction, isDateShown)

        convViewHolder.mCallTime?.text = TextUtils.timestampToTime(context, formatter, callHistory.timestamp)
        // When a group call is occurring but you are not in it, a message is displayed
        // in conversation to inform the user about the call and invite him to join.
        if (callHistory.isGroupCall) {
            val callAcceptLayout = convViewHolder.mCallAcceptLayout ?: return
            val callInfoText = convViewHolder.mCallInfoText ?: return
            val acceptCallAudioButton =
                convViewHolder.mAcceptCallAudioButton ?: return
            val acceptCallVideoButton =
                convViewHolder.mAcceptCallVideoButton ?: return

            acceptCallAudioButton.isVisible = presenter.canCall()
            acceptCallVideoButton.isVisible = presenter.canCall()
            convViewHolder.compositeDisposable.add(presenter.messagingPermissions
                .observeOn(DeviceUtils.uiScheduler)
                .subscribe {
                    acceptCallAudioButton.isVisible = presenter.canCall()
                    acceptCallVideoButton.isVisible = presenter.canCall()
                })

            callAcceptLayout.apply {
                // Accept with audio only
                convViewHolder.mAcceptCallAudioButton?.setOnClickListener {
                    callHistory.confId?.let { presenter.goToSwarmCall(callHistory, false) }
                }
                // Accept call with video
                convViewHolder.mAcceptCallVideoButton?.setOnClickListener {
                    callHistory.confId?.let { presenter.goToSwarmCall(callHistory, true) }
                }
            }

            // Set the background to the call started message.
            callAcceptLayout.background = ContextCompat.getDrawable(context, msgBGLayouts[resIndex])

            if (callHistory.isIncoming) {
                // Show the avatar of the caller if last or single.

                // We can call ourselves in a group call with different devices.
                // Set the message to the left when it is incoming.
                convViewHolder.mGroupCallLayout?.gravity = Gravity.START
                // Show the name of the contact.
                peerDisplayName?.apply {
                    if (startOfSeq) {
                        visibility = View.VISIBLE
                        convViewHolder.compositeDisposable.add(
                            presenter.contactService
                                .observeContact(account, contact, false)
                                .observeOn(DeviceUtils.uiScheduler)
                                .subscribe {
                                    text = it.displayName
                                }
                        )
                    } else visibility = View.GONE
                }
                // Use the original color of the icons.
                callInfoText.setTextColor(context.getColor(R.color.colorOnSurface))
                acceptCallAudioButton.setColorFilter(context.getColor(R.color.accept_call_button))
                acceptCallVideoButton.setColorFilter(context.getColor(R.color.accept_call_button))
                callAcceptLayout.background.setTint(
                    context.getColor(R.color.conversation_secondary_background)
                )
            } else {
                // Set the message to the right because it is outgoing.
                convViewHolder.mGroupCallLayout?.gravity = Gravity.END
                // Hide the name of the contact.
                peerDisplayName?.visibility = View.GONE
                // Set the color to the call started message.
                if (convColor != 0) {
                    callAcceptLayout.background.setTint(convColor)
                    callInfoText.setTextColor(
                        context.getColor(R.color.text_color_primary_dark)
                    )
                    acceptCallAudioButton.setColorFilter(
                        context.getColor(R.color.white)
                    )
                    acceptCallVideoButton.setColorFilter(
                        context.getColor(R.color.white)
                    )
                    callAcceptLayout.background.setTint(convColor)
                }
            }
            callAcceptLayout.setPadding(callPadding)
        } else {
            val typeCall = convViewHolder.mHistTxt ?: return
            val callInfoLayout = convViewHolder.mCallInfoLayout ?: return
            val detailCall = convViewHolder.mHistDetailTxt ?: return
            val callIcon = convViewHolder.mIcon ?: return

            val typeCallTxt: String

            callInfoLayout.background = ContextCompat.getDrawable(context, msgBGLayouts[resIndex])
            callInfoLayout.setPadding(callPadding)
            // Manage background to convColor if it is outgoing and not missed.
            if (convColor != 0 && !callHistory.isIncoming) {
                callInfoLayout.background.setTint(convColor)
            } else {
                callInfoLayout.background.setTintList(null)
            }
            // Add the call duration if not null.
            detailCall.text = if (callHistory.duration != 0L) {
                String.format(
                        context.getString(R.string.call_duration),
                        DateUtils.formatElapsedTime(null, callHistory.duration!! / 1000)
                ).let { " - $it" }
            } else null

            // After a call, a message is displayed with call information.
            // Manage the call message layout.
            if (callHistory.isIncoming) {
                // Set the color of the time duration.
                detailCall.setTextColor(context.getColor(R.color.colorOnSurface))

                // Set the call message color.
                typeCall.setTextColor(context.getColor(R.color.colorOnSurface))

                if (callHistory.isMissed) { // Call incoming missed.
                    callIcon.setImageResource(R.drawable.baseline_missed_call_16)
                    // Set the drawable color to red because it is missed.
                    callIcon.drawable.setTint(context.getColor(R.color.call_missed))
                    typeCallTxt = context.getString(R.string.notif_missed_incoming_call)
                } else { // Call incoming not missed.
                    callIcon.setImageResource(R.drawable.baseline_incoming_call_16)
                    callIcon.drawable.setTint(context.getColor(R.color.colorOnSurface))
                    typeCallTxt = context.getString(R.string.notif_incoming_call)
                }
            } else {
                // Set the call message color.
                typeCall.setTextColor(context.getColor(R.color.call_text_outgoing_message))

                // Set the color of the time duration.
                detailCall.setTextColor(context.getColor(R.color.call_text_outgoing_message))

                if (callHistory.isMissed) { // Outgoing call missed.
                    callIcon.setImageResource(R.drawable.baseline_missed_call_16)
                    // Set the drawable color to red because it is missed.
                    callIcon.drawable.setTint(context.getColor(R.color.call_missed))
                    typeCallTxt = context.getString(R.string.notif_missed_outgoing_call)
                    // Flip the photo upside down to show a "missed outgoing call".
                    callIcon.scaleX = -1f
                } else { // Outgoing call not missed.
                    callIcon.setImageResource(R.drawable.baseline_outgoing_call_16)
                    callIcon.drawable.setTint(context.getColor(R.color.call_drawable_color))
                    typeCallTxt = context.getString(R.string.notif_outgoing_call)
                }
            }

            typeCall.text = typeCallTxt
        }
    }

    private fun configureSearchResult(convViewHolder: ConversationViewHolder, interaction: Interaction) {
        disableClicking(convViewHolder.itemView)
        val messageId = interaction.messageId ?: return
        val clickView = convViewHolder.primaryClickableView ?: convViewHolder.itemView
        clickView.setOnClickListener { conversationFragment.goToSearchMessage(messageId) }
    }

    private fun disableClicking(v: View) {
        v.isClickable = false
        v.isLongClickable = false
        v.isFocusable = false
        if (v is ViewGroup) {
            v.children.forEach {
                disableClicking(it)
            }
        }
    }

    /**
     * Helper method to return the previous Interaction relative to an initial position.
     * @param position The initial position
     * @return the previous Interaction if any, null otherwise
     */
    private fun getPreviousInteractionFromPosition(position: Int): Interaction? {
        val startIndex = if (position > mInteractions.size) mInteractions.size - 1 else position
        for (i in startIndex - 1 downTo 0) {
            if (mInteractions[i].type != Interaction.InteractionType.INVALID) {
                return mInteractions[i]
            }
        }
        return null
    }

    /**
     * Helper method to return the next Interaction relative to an initial position.
     * @param position The initial position
     * @return the next Interaction if any, null otherwise
     */
    private fun getNextInteractionFromPosition(position: Int): Interaction? {
        val startIndex = if (position < 0) 0 else position
        for (i in startIndex + 1 ..< mInteractions.size) {
            if (mInteractions[i].type != Interaction.InteractionType.INVALID) {
                return mInteractions[i]
            }
        }
        return null
    }

    /**
     * Returns a SequenceType object which tell what type is the Interaction.
     * @param position             index of the interaction to analyse from interactions array.
     * @param isTimeShown   meta data of the interaction telling if the time is shown.
     * @return              the SequenceType of the analyzed interaction.
     */
    private fun getMsgSequencing(position: Int, isTimeShown: Boolean): SequenceType {
        val msg = mInteractions[position]

        // Manage specific interaction which are always single (ex : emoji).
        if (isAlwaysSingleMsg(msg)) {
            return SequenceType.SINGLE
        }

        val prevMsg = getPreviousInteractionFromPosition(position)
        val nextMsg = getNextInteractionFromPosition(position)

        // Check for extremes (first or last or only one interaction).
        if (prevMsg == null) {
            // Get the next interaction (if null it means there is only one interaction).
            if (nextMsg == null)
                return SequenceType.SINGLE
            // Check if sequence break needed.
            return if (isSeqBreak(msg, nextMsg) || hasPermanentDateString(nextMsg, position + 1))
                SequenceType.SINGLE
            else SequenceType.FIRST
        } else if (nextMsg == null) {
            // Get the previous interaction and if exists check if sequence break needed.
            return if (isSeqBreak(prevMsg, msg) || isTimeShown)
                SequenceType.SINGLE
            else SequenceType.LAST
        }

        // If not the first, nor the last and if there is not only one interaction.
        // Get the next and previous interactions and if exists check if sequence break needed.
        val nextMsgHasDate = hasPermanentDateString(nextMsg, position + 1)
        return if ((isSeqBreak(prevMsg, msg) || isTimeShown) && !(isSeqBreak(msg, nextMsg) || nextMsgHasDate)) {
            SequenceType.FIRST
        } else if (!isSeqBreak(prevMsg, msg) && !isTimeShown && isSeqBreak(msg, nextMsg)) {
            SequenceType.LAST
        } else if (!isSeqBreak(prevMsg, msg) && !isTimeShown && !isSeqBreak(msg, nextMsg)) {
            if (nextMsgHasDate) SequenceType.LAST else SequenceType.MIDDLE
        } else {
            SequenceType.SINGLE
        }
    }

    // Used to show the date between messages.
    private fun hasPermanentDateString(message: Interaction, position: Int): Boolean {
        val previousMessageTimestamp =
            getPreviousInteractionFromPosition(position)?.timestamp ?: return false

        // Create Calendar instances for each timestamp
        val calendar1 = Calendar.getInstance().apply { timeInMillis = message.timestamp }
        val calendar2 = Calendar.getInstance().apply { timeInMillis = previousMessageTimestamp }

        // Compare the year, month, and day of year to check if they are different days
        return calendar1.get(Calendar.YEAR) != calendar2.get(Calendar.YEAR)
                || calendar1.get(Calendar.DAY_OF_YEAR) != calendar2.get(Calendar.DAY_OF_YEAR)
    }

    private fun updateSuccess(view: ConversationViewHolder) {
        if(view.mStatusIcon == null)
            return
        if(successView?.mStatusIcon?.iconState == MessageStatusView.IconState.SUCCESS)
            successView?.mStatusIcon?.updateNone()
        view.mStatusIcon.updateSuccess()
        successView = view
    }

    private enum class SequenceType { FIRST, MIDDLE, LAST, SINGLE }

    private fun isSeqBreak(first: Interaction, second: Interaction): Boolean =
        MessageGrouping.isSeqBreak(first, second, threadRootId)

    companion object {
        internal fun showsReplyPreview(replyToId: String?, threadRootId: String?): Boolean =
            replyToId != null && replyToId != threadRootId

        private val TAG = ConversationAdapter::class.simpleName!!

        /** How far the name of a retired document is faded. */
        private const val DIMMED_ALPHA = 0.5f
        private val msgBGLayouts = intArrayOf(
            R.drawable.textmsg_bg_out_first,
            R.drawable.textmsg_bg_out_middle,
            R.drawable.textmsg_bg_out_last,
            R.drawable.textmsg_bg_out,
            R.drawable.textmsg_bg_in_first,
            R.drawable.textmsg_bg_in_middle,
            R.drawable.textmsg_bg_in_last,
            R.drawable.textmsg_bg_in,
            R.drawable.textmsg_bg_out_reply,
            R.drawable.textmsg_bg_out_reply_first,
            R.drawable.textmsg_bg_in_reply,
            R.drawable.textmsg_bg_in_reply_first
        )

    }

}