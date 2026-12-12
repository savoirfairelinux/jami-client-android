package cx.ring.adapters

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.animation.PathInterpolator
import androidx.core.view.children
import androidx.core.view.doOnNextLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import net.jami.model.interaction.Interaction

internal class ConversationHistoryLayoutManager(
    context: Context, attrs: AttributeSet?, defStyleAttr: Int, defStyleRes: Int
) : LinearLayoutManager(context, attrs, defStyleAttr, defStyleRes) {
    var retainHistory = false

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
        // The translated stack still needs its outgoing rows at the top edge of the viewport.
        if (retainHistory) extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], height / 2)
    }
}

internal class ConversationMessageMotion(private val adapter: ConversationAdapter) {
    data class Anchor(val message: Interaction, val bottom: Float)
    private data class Batch(
        val list: RecyclerView,
        val root: String?,
        val anchor: Anchor?,
        val messages: MutableSet<Interaction>
    )
    private data class Start(val offset: Float, val alpha: Float)

    private var pending: Batch? = null
    private var animator: ValueAnimator? = null
    private var retainedLayout: ConversationHistoryLayoutManager? = null
    private val rows = mutableMapOf<View, Start>()

    fun captureAnchor(list: RecyclerView, position: Int): Anchor? {
        if (list.adapter !== adapter || position == RecyclerView.NO_POSITION ||
            !ValueAnimator.areAnimatorsEnabled()
        ) return null
        val row = list.findViewHolderForAdapterPosition(position)?.itemView ?: return null
        val message = adapter.getMessageFromPosition(position) ?: return null
        if (row.bottom <= list.paddingTop || row.bottom > list.height) return null
        return Anchor(message, list.top + row.bottom + row.translationY)
    }

    fun animateAfterLayout(list: RecyclerView, messages: List<Interaction>, anchor: Anchor?) {
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val root = adapter.threadRootId
        val batch = pending
        if (batch?.list === list && batch.root == root) {
            batch.messages.addAll(messages)
            return
        }
        val next = Batch(list, root, anchor, messages.toMutableSet())
        pending = next
        if (anchor != null) retainHistory(list)
        list.doOnNextLayout {
            if (pending !== next) return@doOnNextLayout
            pending = null
            if (list.adapter === adapter && adapter.threadRootId == root && list.isShown &&
                ValueAnimator.areAnimatorsEnabled()
            ) animate(next)
            if (animator == null) retainHistory(null)
        }
    }

    private fun animate(batch: Batch) {
        val list = batch.list
        val entering = batch.messages.map(adapter::getMessagePosition)
            .filter { it != RecyclerView.NO_POSITION }
            .mapNotNull { list.findViewHolderForAdapterPosition(it)?.itemView }
            .toSet()
        if (entering.isEmpty()) return

        // Anchor the entire stack to the previous last row's drawn edge, even if a send is still settling.
        val shift = batch.anchor?.let { anchor ->
            val position = adapter.getMessagePosition(anchor.message)
            if (position == RecyclerView.NO_POSITION) return@let 0f
            val row = list.findViewHolderForAdapterPosition(position)?.itemView
            if (row == null || entering.none { list.getChildAdapterPosition(it) > position }) 0f
            else (anchor.bottom - list.top - row.bottom).coerceIn(-list.height / 2f, list.height / 2f)
        } ?: 0f
        val fallbackRise = 32f * list.resources.displayMetrics.density
        val starts = list.children.mapNotNull { row ->
            val isEntering = row in entering
            val offset = if (isEntering && shift <= 0f) minOf(fallbackRise, row.height.toFloat()) else shift
            val alpha = if (isEntering) 0.4f else row.alpha
            if (offset == 0f && alpha == 1f) null else row to Start(offset, alpha)
        }.toMap()
        animator?.cancel()
        retainHistory(list.takeIf { shift > 0f })
        rows.putAll(starts)
        applyProgress(0f)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 340L
            interpolator = PathInterpolator(0.2f, 0f, 0.2f, 1f)
            addUpdateListener { applyProgress(it.animatedFraction) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    applyProgress(1f)
                    rows.clear()
                    animator = null
                    if (pending?.anchor == null) retainHistory(null)
                }
            })
        }
        animator?.start()
    }

    private fun applyProgress(progress: Float) {
        val remaining = 1f - progress
        for ((row, start) in rows) {
            row.translationY = start.offset * remaining
            row.alpha = 1f - (1f - start.alpha) * remaining
        }
    }

    fun detach(row: View) {
        if (rows.remove(row) == null) return
        row.translationY = 0f
        row.alpha = 1f
    }

    fun cancel() {
        pending = null
        animator?.cancel()
        retainHistory(null)
    }

    private fun retainHistory(list: RecyclerView?) {
        val layout = list?.layoutManager as? ConversationHistoryLayoutManager
        if (retainedLayout === layout) return
        retainedLayout?.retainHistory = false
        retainedLayout = layout
        layout?.retainHistory = true
    }
}
