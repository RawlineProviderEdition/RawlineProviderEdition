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

@RunWith(AndroidJUnit4::class)
class TransportRegressionTest {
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
        fail("MRTT editor did not appear")
    }
    private fun screenshot(name: String) {
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(context.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }


    @Test fun xraysBundledParserAcceptsMigratedVlessXhttp() {
        val raw="""{"outbounds":[{"protocol":"vless","tag":"proxy","settings":{"vnext":[{"address":"example.org","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000001","encryption":"none"}]}]},"streamSettings":{"network":"xhttp","security":"tls","xhttpSettings":{"path":"/test"}}}]}"""
        assertNull(app.rawline.mobile.bg.ProfileValidator.xrayFullConfigError(raw))
    }

    @Test fun mrttEditorPreservesRenameAndWorkers() {
        val group = ProxyGroup(name = "Editor regression")
        group.id = SagerDatabase.groupDao.insert(group)
        val profile = app.rawline.mobile.outbound.types.Mrtt().apply {
            name="old-name";server="vpn.example.org";password="fixture";workers=9
        }
        val id = SagerDatabase.proxyDao.insert(listOf(ProxyEntity(groupId=group.id,userOrder=1L).putOutbound(profile))).first()
        val editorClass = app.rawline.mobile.ui.profile.NativeTransportSettingsActivity::class.java
        val editor = instrumentation.startActivitySync(Intent(context,editorClass).putExtra("id",id)
            .putExtra("qmobileProfileType","mrtt").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            as app.rawline.mobile.ui.profile.NativeTransportSettingsActivity
        try {
            await { ui { descendants(editor.window.decorView).any { it is android.widget.SeekBar } } }
            instrumentation.waitForIdleSync()
            screenshot("mrtt-editor.png")
            ui {
                val screen=(editor.supportFragmentManager.findFragmentById(R.id.settings) as androidx.preference.PreferenceFragmentCompat).preferenceScreen
                val slider=requireNotNull(screen.findPreference<androidx.preference.SeekBarPreference>("native.workers"))
                assertEquals(9,slider.value)
                assertTrue(slider.callChangeListener(37))
                slider.value=37
                val name=requireNotNull(screen.findPreference<androidx.preference.EditTextPreference>("native.name"))
                assertTrue(name.callChangeListener("changed-name"))
                name.text="changed-name"
            }
            kotlinx.coroutines.runBlocking { editor.saveAndExit() }
            val saved=SagerDatabase.proxyDao.getById(id)!!.outbound as app.rawline.mobile.outbound.types.Mrtt
            assertEquals("changed-name",saved.name)
            assertEquals(37,saved.workers)
        } finally {
            ui { editor.finish() }
            SagerDatabase.groupDao.deleteById(group.id)
        }
    }
}
