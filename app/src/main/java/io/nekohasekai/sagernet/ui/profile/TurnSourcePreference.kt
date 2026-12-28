package app.rawline.mobile.ui.profile

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import app.rawline.mobile.R
import app.rawline.mobile.ui.MobileFeedback
import app.rawline.mobile.ui.MobilePalette
import app.rawline.mobile.utils.ru

/** The TURN source of a profile. The arrow at its right end opens, inside the same card, the rows that bind accounts. */
class TurnSourcePreference(context: Context, private var open: Boolean, private val opened: (Boolean) -> Unit,
    private val bind: (String) -> Unit) : Preference(context) {
    private var motion: ValueAnimator? = null

    init {
        layoutResource = R.layout.turn_source_block
        widgetLayoutResource = R.layout.turn_source_expand
        setIcon(R.drawable.ic_mobile_people)
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val rows = holder.findViewById(R.id.turn_source_rows) as ViewGroup
        val arrow = holder.findViewById(R.id.turn_source_expand) as ImageView
        motion?.cancel()
        motion = null
        rows.findViewById<View>(R.id.turn_source_line).setBackgroundColor(MobilePalette.outline)
        row(rows.findViewById(R.id.turn_source_bind_vk), ru("Привязать аккаунт VK"), R.drawable.ic_mobile_vk, "vk")
        row(rows.findViewById(R.id.turn_source_bind_max), ru("Привязать аккаунт MAX"), R.drawable.ic_mobile_max, "max")
        rows.layoutParams = rows.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
        rows.visibility = if (open) View.VISIBLE else View.GONE
        arrow.animate().cancel()
        arrow.rotation = turn()
        arrow.contentDescription = action()
        arrow.setOnClickListener {
            open = !open
            opened(open)
            arrow.contentDescription = action()
            arrow.animate().rotation(turn()).setDuration(MOTION).start()
            slide(rows)
        }
    }

    private fun turn() = if (open) -90f else 90f

    private fun action() = if (open) ru("Скрыть привязку аккаунтов") else ru("Показать привязку аккаунтов")

    private fun row(view: View, title: String, icon: Int, provider: String) {
        view.findViewById<TextView>(R.id.turn_source_bind_title).apply { text = title; setTextColor(MobilePalette.text) }
        view.findViewById<ImageView>(R.id.turn_source_bind_icon).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(MobilePalette.accent(context))
            background = GradientDrawable().apply { setColor(MobilePalette.well); cornerRadius = 12 * resources.displayMetrics.density }
        }
        MobileFeedback.apply(view)
        view.setOnClickListener { bind(provider) }
    }

    /** The card grows and shrinks instead of jumping; a tap in the middle of it turns it round from where it is. */
    private fun slide(rows: ViewGroup) {
        val from = if (rows.visibility == View.VISIBLE) rows.height else 0
        motion?.cancel()
        rows.visibility = View.VISIBLE
        rows.measure(View.MeasureSpec.makeMeasureSpec((rows.parent as View).let { it.width - it.paddingLeft - it.paddingRight }, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val showing = open
        motion = ValueAnimator.ofInt(from, if (showing) rows.measuredHeight else 0).apply {
            duration = MOTION
            addUpdateListener { rows.layoutParams = rows.layoutParams.apply { height = it.animatedValue as Int } }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    rows.visibility = if (showing) View.VISIBLE else View.GONE
                    rows.layoutParams = rows.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                }
            })
            start()
        }
    }

    private companion object {
        const val MOTION = 180L
    }
}
