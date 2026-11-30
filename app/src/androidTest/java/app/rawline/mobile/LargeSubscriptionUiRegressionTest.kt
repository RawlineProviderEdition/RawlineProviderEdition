package app.rawline.mobile

import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.outbound.types.Socks
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.RouteLabel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Keeps a 2,200-server subscription bounded and responsive without network traffic. */
@RunWith(AndroidJUnit4::class)
class LargeSubscriptionUiRegressionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun <T> ui(block: () -> T): T {
        val result = AtomicReference<T>()
        instrumentation.runOnMainSync { result.set(block()) }
        return result.get()
    }
    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
    private fun await(check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (check()) return
            Thread.sleep(100)
        }
        fail("Large subscription did not reach the expected UI state")
    }
    private fun screenshot(name: String) {
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    @Test fun focusedLargeSubscriptionKeepsTheUiBoundedAndResponsive() {
        val previousMode=DataStore.mobileListMode
        DataStore.mobileListMode="list"
        val group = ProxyGroup(name = "Large subscription regression", url = "https://example.invalid/subscription")
        group.id = SagerDatabase.groupDao.insert(group)
        val profiles = (1..2200).map { index ->
            ProxyEntity(groupId = group.id, userOrder = index.toLong()).putOutbound(Socks().apply {
                name = "large-sub-fixture-$index"; server = "192.0.2.1"; serverPort = 1080
            })
        }
        val ids = SagerDatabase.proxyDao.insert(profiles)
        val routingLabel = RouteLabel.of(context, group, profiles.first())
        val previousGroup = GroupRepo.currentId()
        GroupRepo.setCurrent(group.id)
        var activity: MainActivity? = null
        try {
            val launched = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)) as MainActivity
            activity = launched
            fun texts() = descendants(launched.window.decorView).filterIsInstance<TextView>()
            fun fixtureRows() = texts().filter { it.text.toString().startsWith("large-sub-fixture-") }
            await { ui { fixtureRows().isNotEmpty() } }
            ui { assertTrue("Expanded groups must bound the number of inflated server rows", fixtureRows().size <= 101) }
            await { ui { texts().any { it.isShown && it.text.toString() == routingLabel } } }
            ui {
                val route = texts().single { it.isShown && it.text.toString() == routingLabel }
                val title = descendants(route.parent as ViewGroup).filterIsInstance<TextView>()
                    .single { it.text.toString() == group.displayName() }
                fun start(view: View): Int {
                    val position = IntArray(2)
                    view.getLocationOnScreen(position)
                    return position[0] + if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) view.width else 0
                }
                assertEquals("Routing control must start at the subscription title", start(title), start(route))
                assertTrue(route.isClickable)
                assertNotNull(route.compoundDrawablesRelative[0])
            }
            screenshot("large-subscription-expanded.png")
            ui { texts().single { it.text.toString() == context.getString(R.string.dashboard_next_servers) }.performClick() }
            await { ui { fixtureRows().any { it.text.toString() == "large-sub-fixture-101" } } }
            ui { assertTrue("Changing pages must replace, rather than accumulate server views", fixtureRows().size <= 101) }
            fun profileScroll(): ScrollView = generateSequence(fixtureRows().first().parent) { it.parent }
                .filterIsInstance<ScrollView>().first()
            await { ui { profileScroll().canScrollVertically(1) } }
            val position = ui {
                val scroll = profileScroll()
                scroll.scrollTo(0, scroll.height)
                scroll.scrollY.also { assertTrue("Fixture must scroll down", it > 0) }
            }
            // Each write invalidates Room while the screen is visible, like arriving latency results.
            repeat(40) { iteration ->
                val index = 100 + iteration
                SagerDatabase.proxyDao.updateLatency(ids[index], index + 20, 1L, null)
                val heartbeat = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                assertTrue("Latency refresh blocked Android's main thread", heartbeat.await(4, TimeUnit.SECONDS))
            }
            instrumentation.waitForIdleSync()
            ui {
                assertTrue("Latency refresh must keep the rendered page bounded", fixtureRows().size <= 101)
                assertEquals("Latency refresh must preserve scroll position", position, profileScroll().scrollY)
            }
            assertEquals(2200, SagerDatabase.proxyDao.getByGroup(group.id).size)
        } finally {
            activity?.let { ui { it.finish() } }
            DataStore.mobileListMode=previousMode
            GroupRepo.setCurrent(previousGroup)
            SagerDatabase.groupDao.deleteById(group.id)
        }
    }
}
