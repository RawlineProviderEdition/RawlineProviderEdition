package app.rawline.mobile.ui

import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import kotlinx.coroutines.Job
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * A screen whose stored data comes from the database or a file a moment after it opens waits for them, so it never shows
 * empty and fills in afterwards. A window waits with its first frame. A screen inside a window gets ready unseen while
 * the old one stays as it is, then moves in: a held frame there would eat the start of the movement.
 * The wait is short, a slow read shows the screen as it is.
 */
object FirstFrame {
    private const val LIMIT_MS = 300L
    /** The managers whose screens move in, and what each screen being opened still waits for. Main thread only. */
    private val animated: MutableSet<FragmentManager> = Collections.newSetFromMap(WeakHashMap())
    private val waits = WeakHashMap<Fragment, MutableList<() -> Boolean>>()
    /** Screens getting ready, with what has to change in the same moment they move in. */
    private val opening = WeakHashMap<Fragment, MutableList<() -> Unit>>()

    fun hold(view: View, ready: () -> Boolean) {
        val screen = screenOf(view)
        if (screen != null) waits.getOrPut(screen) { mutableListOf() } += ready else holdWindow(view, ready)
    }

    /**
     * Screens of [manager] move in only once they are laid out with their data. A fragment gets onResume after the
     * movement, so what a screen shows from the start has to be read in onViewCreated.
     */
    fun animate(manager: FragmentManager) {
        if (!animated.add(manager)) return
        manager.registerFragmentLifecycleCallbacks(object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentViewCreated(manager: FragmentManager, fragment: Fragment, view: View, state: android.os.Bundle?) {
                // The window's first screen has nothing to move over.
                if ((view.parent as? ViewGroup)?.isLaidOut != true) {
                    waits.remove(fragment)?.let { list -> holdWindow(view) { list.all { it() } } }
                    return
                }
                opening[fragment] = mutableListOf()
                fragment.postponeEnterTransition(LIMIT_MS + 200, TimeUnit.MILLISECONDS)
                val until = SystemClock.uptimeMillis() + LIMIT_MS
                view.postOnAnimation(object : Runnable {
                    override fun run() {
                        if (fragment.view !== view) return
                        val ready = waits[fragment].orEmpty().all { it() } && view.isLaidOut && !view.isLayoutRequested
                        if (!ready && SystemClock.uptimeMillis() < until) return view.postOnAnimation(this)
                        waits -= fragment
                        opening.remove(fragment)?.forEach { it() }
                        fragment.startPostponedEnterTransition()
                    }
                })
            }
            override fun onFragmentViewDestroyed(manager: FragmentManager, fragment: Fragment) {
                waits -= fragment; opening -= fragment
            }
        }, false)
    }

    /** A second tap while the screen gets ready must not open it twice. */
    fun isOpening(fragment: Fragment?) = fragment != null && fragment in opening

    /** Runs [change] as [fragment] moves in: a title over the screen changes with it, not before. */
    fun withOpening(fragment: Fragment?, change: () -> Unit) { opening[fragment]?.add(change) ?: change() }

    private fun screenOf(view: View): Fragment? {
        var fragment: Fragment? = try { FragmentManager.findFragment<Fragment>(view) } catch (_: IllegalStateException) { null }
        while (fragment != null && (!fragment.isAdded || fragment.parentFragmentManager !in animated)) fragment = fragment.parentFragment
        return fragment
    }

    private fun holdWindow(view: View, ready: () -> Boolean) {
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

/** Holds the opening of [view]'s screen while this loading runs. */
fun Job.holdFirstFrame(view: View): Job = also { if (!isCompleted) FirstFrame.hold(view) { isCompleted } }
