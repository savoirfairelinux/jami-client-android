package cx.ring.fragments

import android.app.Activity
import android.app.Application
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import androidx.core.view.children
import androidx.core.view.isVisible
import cx.ring.R
import cx.ring.adapters.ConversationAdapter
import cx.ring.databinding.FragConversationBinding
import net.jami.conversation.ConversationPresenter
import net.jami.model.Contact
import net.jami.model.Uri
import net.jami.model.interaction.Interaction
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class ConversationMotionTest {
    @Test
    fun sendsInTheSameFramePushAllVisibleRowsTogether() = withConversation { binding, adapter, layout ->
        var parentId: String? = null
        repeat(30) { position ->
            val older = message(position, "Earlier message $position", parentId)
            adapter.add(older)
            parentId = older.messageId
        }
        val previousPosition = adapter.itemCount - 1
        val sent = message(30, "Just sent", parentId)
        val secondSent = message(31, "One more", sent.messageId)
        layout()
        val initialBottom = row(binding, previousPosition).bottom.toFloat()

        val anchor = adapter.captureMessageAnchor(binding.histList)
        assertTrue(adapter.add(sent))
        adapter.animateNewMessages(binding.histList, listOf(sent), anchor)
        assertTrue(adapter.add(secondSent))
        adapter.animateNewMessages(binding.histList, listOf(secondSent), adapter.captureMessageAnchor(binding.histList))
        binding.histList.scrollToPosition(adapter.itemCount - 1)
        layout()

        val rows = (previousPosition - 1..previousPosition + 2).map { row(binding, it) }
        val shift = initialBottom - rows[1].bottom
        assertTrue(shift >= rows[3].height)
        rows.forEach { assertEquals(shift, it.translationY, 0.01f) }
        assertTrue(binding.histList.children.any { it.y <= 0f && it.y + it.height > 0f })
        val initialAlpha = rows[3].alpha
        assertTrue(initialAlpha < 1f)

        advanceFrames(9)
        val middleShift = rows[1].translationY
        assertTrue("Expected rows to be moving: $middleShift of $shift px", middleShift > 0f && middleShift < shift)
        rows.forEach { assertEquals(middleShift, it.translationY, 0.01f) }
        assertTrue(rows[3].alpha > initialAlpha && rows[3].alpha < 1f)

        advanceFrames(22)
        rows.forEach {
            assertEquals(0f, it.translationY, 0f)
            assertEquals(1f, it.alpha, 0f)
        }
    }

    @Test
    fun sentMessageEntersEvenWhenHistoryIsReboundAsTheComposerCollapses() = withConversation { binding, adapter, layout ->
        val previous = message(1, "Earlier message", null)
        val sent = message(2, "Just sent", previous.messageId)
        adapter.add(previous)
        binding.replyGroup.isVisible = true
        binding.replyMessage.text = previous.body
        binding.msgInputTxt.setText("First line\nSecond line\nThird line")
        layout()
        val expandedTop = binding.cvMessageInputGroup.top
        val initialBottom = row(binding, 0).bottom.toFloat()

        val anchor = adapter.captureMessageAnchor(binding.histList)
        binding.replyGroup.isVisible = false
        binding.msgInputTxt.setText("")
        assertTrue(adapter.add(sent))
        adapter.setPhoto()
        binding.histList.scrollToPosition(1)
        adapter.animateNewMessages(binding.histList, listOf(sent), anchor)
        layout()

        assertTrue(binding.cvMessageInputGroup.top > expandedTop)
        assertEquals(binding.cvMessageInputGroup.top, binding.histList.bottom)
        val latest = row(binding, 1)
        val earlier = row(binding, 0)
        assertEquals(binding.histList.height - binding.histList.paddingBottom, latest.bottom)
        assertEquals(initialBottom, earlier.bottom + earlier.translationY, 0.01f)
        assertTrue(latest.translationY > 0f && latest.alpha < 1f)

        adapter.remove(sent)
        layout()
        assertEquals(0f, latest.translationY, 0f)
        assertEquals(1f, latest.alpha, 0f)
    }

    private fun withConversation(test: (FragConversationBinding, ConversationAdapter, () -> Unit) -> Unit) {
        ShadowChoreographer.setPaused(true)
        Robolectric.buildActivity(Activity::class.java).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.AppTheme)
            controller.setup()
            val binding = FragConversationBinding.inflate(LayoutInflater.from(activity))
            activity.setContentView(binding.root)
            val fragment = mock(ConversationFragment::class.java)
            `when`(fragment.resources).thenReturn(activity.resources)
            `when`(fragment.requireContext()).thenReturn(activity)
            val adapter = ConversationAdapter(fragment, mock(ConversationPresenter::class.java))
            binding.histList.itemAnimator = null
            binding.histList.adapter = adapter
            binding.cvMessageInput.isVisible = true
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            val height = MeasureSpec.makeMeasureSpec(1000, MeasureSpec.EXACTLY)
            val width = MeasureSpec.makeMeasureSpec(600, MeasureSpec.EXACTLY)
            fun layout() {
                binding.root.measure(width, height)
                binding.root.layout(0, 0, 600, 1000)
            }
            test(binding, adapter, ::layout)
        }
    }

    private fun row(binding: FragConversationBinding, position: Int): View =
        requireNotNull(binding.histList.findViewHolderForAdapterPosition(position)).itemView

    private fun advanceFrames(count: Int) = repeat(count) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
    }

    private fun message(id: Int, text: String, parentId: String?) = Interaction("account").apply {
        this.id = id
        type = Interaction.InteractionType.TEXT
        body = text
        contact = Contact(Uri.fromId("a".repeat(40)))
        setSwarmInfo("conversation", "message-$id", parentId)
    }
}
