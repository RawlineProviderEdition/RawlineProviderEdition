package app.rawline.mobile.ui

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import kotlinx.coroutines.Job

/**
 * A screen whose stored data comes from the database or a file a moment after it opens: its first frame waits for them,
 * so it never shows empty and fills in afterwards. The wait is short, a slow read shows the screen as it is.
 */
object FirstFrame {
    private const val LIMIT_MS = 300L

    fun hold(view: View, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + LIMIT_MS
        var observer = view.viewTreeObserver
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                // The window's own observer takes the listeners over once the view is attached to it.
                if (!observer.isAlive) observer = view.viewTreeObserver
                if (view.isAttachedToWindow && !ready() && SystemClock.uptimeMillis() < until) return false
                if (observer.isAlive) observer.removeOnPreDrawListener(this)
                return true
            }
        })
    }
}

/**
 * Puts the rows added or removed since the list was built on the screen now. The list itself only posts that update, and
 * a posted message waits behind a held frame. The second time takes the rows' listeners back from that late update.
 */
fun PreferenceFragmentCompat.showRowsNow() {
    val list = listView ?: return
    fun put() { list.adapter = PreferenceGroupAdapter(preferenceScreen ?: return) }
    put()
    list.post { if (view != null) put() }
}

/** Holds [view]'s first frame while this loading runs. */
fun Job.holdFirstFrame(view: View): Job = also { if (!isCompleted) FirstFrame.hold(view) { isCompleted } }
