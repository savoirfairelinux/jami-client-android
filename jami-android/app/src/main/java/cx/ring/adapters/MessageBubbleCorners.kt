package cx.ring.adapters

import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat

internal fun View.applyMessageBubbleCorners(
    @DrawableRes templateResId: Int,
    uniformCorners: Boolean
): GradientDrawable {
    val template = ContextCompat.getDrawable(context, templateResId) as GradientDrawable
    val bubble = background.mutate() as GradientDrawable

    // Some Android versions try to clone a null array for uniform corners.
    val radii = if (uniformCorners) null else template.cornerRadii
    if (radii == null) {
        bubble.cornerRadius = template.cornerRadius
    } else {
        bubble.cornerRadii = radii
    }
    return bubble
}
