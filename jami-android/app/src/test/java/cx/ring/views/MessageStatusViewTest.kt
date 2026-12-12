package cx.ring.views

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.graphics.drawable.AnimatedVectorDrawable
import android.view.View
import android.widget.ImageView
import android.widget.RelativeLayout
import cx.ring.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28, 34])
class MessageStatusViewTest {
    @Test
    fun rebindKeepsTheClockAndDeliveryClearsTheWaitingLabel() = withStatusView { status, _ ->
        status.updateAwaitingDelivery()
        val clock = clock(status)
        val label = status.context.getString(R.string.message_awaiting_delivery)
        assertEquals(label, status.contentDescription)
        assertEquals(label, status.tooltipText)

        status.updateAwaitingDelivery()
        assertSame(clock, clock(status))

        status.updateSuccess()
        assertFalse(clock.isRunning)
        assertNotSame(clock, (status.getChildAt(0) as ImageView).drawable)
        assertEquals(MessageStatusView.IconState.SUCCESS, status.iconState)
        assertNull(status.contentDescription)
        assertNull(status.tooltipText)
    }

    @Test
    fun detachedOrReducedMotionRowsKeepAStaticWaitingClock() = withStatusView { status, parent ->
        parent.removeView(status)
        status.updateAwaitingDelivery()
        val clock = clock(status)
        assertFalse(clock.isRunning)

        setAnimatorDurationScale(0f)
        try {
            assertFalse(ValueAnimator.areAnimatorsEnabled())
            parent.addView(status)
            assertFalse(clock.isRunning)
            assertEquals(View.VISIBLE, status.visibility)
            assertNotNull(status.contentDescription)
        } finally {
            setAnimatorDurationScale(1f)
        }
    }

    private fun withStatusView(test: (MessageStatusView, RelativeLayout) -> Unit) {
        Robolectric.buildActivity(Activity::class.java).use { controller ->
            val activity = controller.get()
            activity.setTheme(R.style.AppTheme)
            controller.setup()
            val parent = RelativeLayout(activity)
            val status = MessageStatusView(activity)
            parent.addView(status)
            activity.setContentView(parent)
            test(status, parent)
        }
    }

    private fun clock(status: MessageStatusView) =
        (status.getChildAt(0) as ImageView).drawable as AnimatedVectorDrawable

    private fun setAnimatorDurationScale(scale: Float) {
        ReflectionHelpers.callStaticMethod<Unit>(
            ValueAnimator::class.java, "setDurationScale",
            ReflectionHelpers.ClassParameter.from(Float::class.javaPrimitiveType, scale)
        )
    }
}
