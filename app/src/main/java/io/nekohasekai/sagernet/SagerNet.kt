package app.rawline.mobile

import android.annotation.SuppressLint
import android.app.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.os.StrictMode
import android.os.UserManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import app.rawline.mobile.appwidget.Widgets
import app.rawline.mobile.bg.CoreRuntime
import app.rawline.mobile.bg.SagerConnection
import app.rawline.mobile.bg.autoselector.AutoSelectorRuntime
import app.rawline.mobile.bg.root.RootExtras
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.SettingsMapper
import app.rawline.mobile.group.RemoteRouteUpdater
import app.rawline.mobile.group.SubscriptionScheduler
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.isOss
import app.rawline.mobile.ktx.runOnDefaultDispatcher
import app.rawline.mobile.policy.ManagedRuntimePolicy
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.update.UpdateManager
import app.rawline.mobile.utils.*
import kotlinx.coroutines.DEBUG_PROPERTY_NAME
import kotlinx.coroutines.DEBUG_PROPERTY_VALUE_ON
import java.io.File
import moe.matsuri.nb4a.utils.JavaUtil
import moe.matsuri.nb4a.utils.cleanWebview
import androidx.work.Configuration as WorkConfiguration

class SagerNet : Application(),
    WorkConfiguration.Provider {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)

        application = this
    }

    val process: String = JavaUtil.getProcessName()
    private val isMainProcess = process == BuildConfig.APPLICATION_ID
    val isBgProcess = process.endsWith(":bg")

    override fun onCreate() {
        super.onCreate()

        Thread.setDefaultUncaughtExceptionHandler(CrashHandler)
        // Android 7.0 lacks ISRG Root X1: Go code (core and helpers) gets it before its first TLS handshake.
        app.rawline.mobile.bg.carrier.NativeRoots.install(this)

        if (isMainProcess || isBgProcess) {
            runOnDefaultDispatcher {
                PackageCache.register()
            }
            SettingsMapper.installOutboundHooks()
            // 3.3.1 tests over HTTPS; an address the user picked stays as it is.
            if (DataStore.testUrl == "http://www.google.com/generate_204") DataStore.testUrl = "https://www.google.com/generate_204"
            if (isBgProcess) {
                // The tile, shortcuts, widgets and the boot receiver start the foreground service from here.
                updateNotificationChannels()
                // A new :bg process means no service runs: heal widgets left "Connected" by a killed one.
                Widgets.push(this)
                // The core (and its JNI library) is loaded in the :bg process only.
                CoreRuntime.setup(this)
                AutoSelectorRuntime.install()
                // Warm the default-network cache so a box's interface monitor gets its interface synchronously.
                runOnDefaultDispatcher {
                    DefaultNetworkListener.start(this@SagerNet) {
                        underlyingNetwork = it
                    }
                }
            }

            // fix multi process issue in Android 9+
            JavaUtil.handleWebviewDir(this)

            runOnDefaultDispatcher {
                cleanWebview()
            }
        }

        if (isMainProcess) {
            // Before MainActivity binds the mode's service: a disabled VpnService outlives a restore or a data clear.
            RootExtras.syncVpnServiceComponent(this)
            DataStore.migrateTunProtectionModes()
            DataStore.migrateQuicBlock()
            app.rawline.mobile.ui.MobileHomeLayout.migrateJoined()
            if (!DataStore.configurationStore.getBoolean("mobile_gray_300_color_migrated", false)) {
                DataStore.appTheme = app.rawline.mobile.utils.Theme.GREY
                DataStore.useSystemTheme = false
                DataStore.configurationStore.putBoolean("mobile_gray_300_color_migrated", true)
            }
            // 1.1.3 has one interface, Rawline, with three palettes: OLED, White and Pastel. The classic and the old
            // themes go; a palette that followed the system becomes the one in use now, Pastel stays as it was.
            if (!DataStore.configurationStore.getBoolean("rawline_only_113_migrated", false)) {
                if (DataStore.uiStyle !in setOf("pastel", "grey", "winter")) {
                    DataStore.uiStyle = "new"
                    if (DataStore.nightTheme == 0) DataStore.nightTheme = if (app.rawline.mobile.utils.Theme.usingNightMode()) 1 else 2
                }
                DataStore.amoledTheme = false
                DataStore.configurationStore.putBoolean("rawline_only_113_migrated", true)
            }
            // 2.6.2 sets the test defaults once: 32 profiles at a time, 5 s for a ping and for a speed test.
            if(!DataStore.testDefaults262Migrated) {
                DataStore.testConcurrent=32
                DataStore.urlTestTimeoutMs=5000
                DataStore.speedTestTimeoutMs=5000
                DataStore.testDefaults262Migrated=true
            }
            Theme.apply(this)
            Theme.applyNightTheme()
            AppLocale.apply()
            UpdateManager.onAppStart(this)
            runOnDefaultDispatcher {
                DefaultNetworkListener.start(this) {
                    underlyingNetwork = it
                }

                updateNotificationChannels()
            }
            // The icon pack of the removed custom icon feature; a no-op once it is gone.
            runOnDefaultDispatcher { File(filesDir, "custom_icon").deleteRecursively() }
            RemoteRouteUpdater.schedule()
            SubscriptionScheduler.schedule()
            app.rawline.mobile.scan.ScannerStartup.start()
            app.rawline.mobile.update.GeoAssetScheduler.start()
            Widgets.watchSelection(this)
            app.rawline.mobile.route.ProviderGeoAssets.listen()
        }

        if (BuildConfig.DEBUG) {
            System.setProperty(DEBUG_PROPERTY_NAME, DEBUG_PROPERTY_VALUE_ON)
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedSqlLiteObjects()
                    .detectLeakedClosableObjects()
                    .detectLeakedRegistrationObjects()
                    .penaltyLog()
                    .build()
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateNotificationChannels()
    }

    // Enqueueing (RemoteWorkManagerService) and SystemJobService live in the main process, so the reschedule after a
    // reboot, force-stop or update (ForceStopRunnable, default process only) must run there too; workers hop to :bg.
    override fun getWorkManagerConfiguration(): WorkConfiguration {
        return WorkConfiguration.Builder()
            .setDefaultProcessName(BuildConfig.APPLICATION_ID)
            .build()
    }

    @SuppressLint("InlinedApi")
    companion object {

        lateinit var application: SagerNet

        /** False only on the JVM of unit tests, where no Android application runs. */
        val hasApplication: Boolean get() = ::application.isInitialized

        val isTv by lazy {
            uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                application.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }

        val configureIntent: (Context) -> PendingIntent by lazy {
            {
                PendingIntent.getActivity(
                    it,
                    0,
                    Intent(
                        application, MainActivity::class.java
                    ).setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                )
            }
        }
        val activity by lazy { application.getSystemService<ActivityManager>()!! }
        val clipboard by lazy { application.getSystemService<ClipboardManager>()!! }
        val connectivity by lazy { application.getSystemService<ConnectivityManager>()!! }
        val notification by lazy { application.getSystemService<NotificationManager>()!! }
        val user by lazy { application.getSystemService<UserManager>()!! }
        val uiMode by lazy { application.getSystemService<UiModeManager>()!! }
        val power by lazy { application.getSystemService<PowerManager>()!! }

        fun getClipboardText(): String {
            return clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString() ?: ""
        }

        /** The clip travels as UTF-16 in one binder transaction, whose buffer (about 1 MB) the process shares. */
        const val MAX_CLIP_CHARS = 400_000

        /** False when the text is over [MAX_CLIP_CHARS] or the clipboard refused it. */
        fun trySetPrimaryClip(clip: String): Boolean {
            if (clip.length > MAX_CLIP_CHARS) return false
            return try {
                clipboard.setPrimaryClip(ClipData.newPlainText(null, clip))
                true
            } catch (e: RuntimeException) {
                Logs.w(e)
                false
            }
        }

        fun updateNotificationChannels() {
            if (Build.VERSION.SDK_INT >= 26) @RequiresApi(26) {
                notification.createNotificationChannels(
                    listOf(
                        // LOW, not MIN: a MIN channel hides the app icon from the status bar on many firmwares.
                        NotificationChannel(
                            "service-vpn-status",
                            application.getText(R.string.service_vpn),
                            NotificationManager.IMPORTANCE_LOW
                        ),
                        NotificationChannel(
                            "service-proxy",
                            application.getText(R.string.service_proxy),
                            NotificationManager.IMPORTANCE_LOW
                        ), NotificationChannel(
                            "service-subscription",
                            application.getText(R.string.service_subscription),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            "connection-test",
                            application.getText(R.string.connection_test),
                            NotificationManager.IMPORTANCE_DEFAULT
                        ), NotificationChannel(
                            PlatformNotifications.CHANNEL_WARNINGS,
                            application.getText(R.string.channel_warnings),
                            NotificationManager.IMPORTANCE_DEFAULT
                        )
                    )
                )
                // Importance cannot be raised on an existing channel; the old MIN one is replaced.
                notification.deleteNotificationChannel("service-vpn")
            }
        }

        fun isSelectedProfileManaged(): Boolean = runCatching {
            val id = DataStore.selectedProxy
            if (id <= 0L) return false
            val profile = app.rawline.mobile.database.SagerDatabase.proxyDao.getById(id) ?: return false
            val group = app.rawline.mobile.database.SagerDatabase.groupDao.getById(profile.groupId)
            app.rawline.mobile.policy.SubscriptionAccessPolicy.isManaged(group)
        }.getOrDefault(false)

        fun startService() {
            val selected = DataStore.selectedProxy
            if (selected > 0L) {
                val group = runCatching {
                    ProfileManager.getProfile(selected)?.let { GroupRepo.get(it.groupId) }
                }.getOrNull()
                if (ManagedRuntimePolicy.requiresLockedSecurity(group) && DataStore.serviceMode != Key.MODE_VPN) {
                    DataStore.serviceMode = Key.MODE_VPN
                }
            }
            RootExtras.syncVpnServiceComponent(application)
            ContextCompat.startForegroundService(
                application, Intent(application, SagerConnection.serviceClass)
            )
        }

        fun reloadService() =
            application.sendBroadcast(Intent(Action.RELOAD).setPackage(application.packageName))

        fun refreshNotification() =
            application.sendBroadcast(Intent(Action.REFRESH_NOTIFICATION).setPackage(application.packageName))

        fun stopService() =
            application.sendBroadcast(Intent(Action.CLOSE).setPackage(application.packageName))

        fun killSwitchRelease() =
            application.sendBroadcast(Intent(Action.KILL_SWITCH_RELEASE).setPackage(application.packageName))

        fun killSwitchOff() =
            application.sendBroadcast(Intent(Action.KILL_SWITCH_OFF).setPackage(application.packageName))

        var underlyingNetwork: Network? = null

        var appVersionNameForDisplay = {
            var n = BuildConfig.VERSION_NAME
            if (!isOss) {
                n += " ${BuildConfig.FLAVOR}"
            }
            if (BuildConfig.DEBUG) {
                n += " DEBUG"
            }
            n
        }()
    }

}
