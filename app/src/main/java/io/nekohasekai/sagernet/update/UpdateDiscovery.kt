package app.rawline.mobile.update

import android.content.Context
import androidx.preference.PreferenceDataStore
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.Key
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.preference.OnPreferenceDataStoreChangeListener
import app.rawline.mobile.ktx.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Quiet automatic checks feed the updates menu; a manual check uses the same serialized request and cache. */
object UpdateDiscovery : OnPreferenceDataStoreChangeListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val _available = MutableStateFlow<UpdateChecker.Offer?>(null)
    val available: StateFlow<UpdateChecker.Offer?> get() = _available
    private var snapshot: UpdateOfferCache.Snapshot? = null
    private var initialized = false
    private var lastOpenedCheck = 0L
    private var lastAttemptViaProxy = false
    private var lastPromptedCode = 0L
    private var lastPromptedVersion = ""

    /**
     * Atomically checks and marks [offer] as auto-prompted for the current app session so the foreground
     * update popup appears once when a new fork release is discovered without repeating after "Later".
     */
    @Synchronized
    fun consumeAutoPrompt(offer: UpdateChecker.Offer, uiVisible: Boolean, managerBusy: Boolean): Boolean {
        if (!UpdateDiscoveryPolicy.shouldAutoPrompt(
                offerVersionCode = offer.versionCode,
                offerVersionName = offer.versionName,
                lastPromptedCode = lastPromptedCode,
                lastPromptedVersion = lastPromptedVersion,
                inAppUpdater = BuildConfig.IN_APP_UPDATER,
                autoCheckEnabled = DataStore.updateCheckAuto,
                uiVisible = uiVisible,
                managerBusy = managerBusy,
            )
        ) {
            return false
        }
        lastPromptedCode = offer.versionCode
        lastPromptedVersion = offer.versionName
        return true
    }

    fun onAppStart(context: Context) {
        DataStore.configurationStore.registerChangeListener(this)
        // The app is open now: its own discovery takes over from the background notification.
        UpdateScheduler.sync()
        UpdateNotifications.cancelAvailable(context)
    }

    override fun onPreferenceDataStoreChanged(store: PreferenceDataStore, key: String) {
        if (key != Key.UPDATE_CHECK_AUTO && key != "allow_beta_update" && key != Key.UPDATE_SKIPPED_VERSION_CODE) return
        if (key == Key.UPDATE_CHECK_AUTO) UpdateScheduler.sync()
        scope.launch {
            mutex.withLock {
                if (key == "allow_beta_update") { snapshot = null; initialized = false }
                loadCache()
                publishOffer()
                // Turning on checks or betas looks right away instead of at the next interval.
                if (BuildConfig.IN_APP_UPDATER && DataStore.updateCheckAuto && key != Key.UPDATE_SKIPPED_VERSION_CODE) performCheck()
            }
        }
    }

    /**
     * Called while the app is on screen; it checks when the 15-minute interval is due and feeds the foreground prompt.
     * [opened] (the window came up) checks at once, but at most once a minute, so switching apps sends nothing extra.
     */
    fun refresh(opened: Boolean = false) {
        if (!BuildConfig.IN_APP_UPDATER) return
        scope.launch {
            mutex.withLock {
                loadCache()
                publishOffer()
                if (!DataStore.updateCheckAuto) return@withLock
                val cached = snapshot
                val now = System.currentTimeMillis()
                val openedCheck = opened && now - lastOpenedCheck >= 60_000
                if (openedCheck || UpdateDiscoveryPolicy.shouldCheck(now, cached?.lastAttempt ?: 0L, cached?.lastSucceeded ?: false)) {
                    if (opened) lastOpenedCheck = now
                    performCheck()
                }
            }
        }
    }

    /**
     * Called when the VPN transitions to Connected (including when MainActivity finishes binding an already-running
     * tunnel). Cancels any hanging direct pre-VPN check and immediately retries through the tunnel if the previous
     * check failed or never succeeded yet.
     */
    fun onVpnConnected() {
        if (!BuildConfig.IN_APP_UPDATER) return
        UpdateChecker.cancelDirectCheck()
        scope.launch {
            mutex.withLock {
                loadCache()
                publishOffer()
                if (!DataStore.updateCheckAuto) return@withLock
                val cached = snapshot
                val now = System.currentTimeMillis()
                if (UpdateDiscoveryPolicy.shouldRecheckOnConnect(
                        now = now,
                        lastAttempt = cached?.lastAttempt ?: 0L,
                        lastSucceeded = cached?.lastSucceeded ?: false,
                        lastAttemptViaProxy = lastAttemptViaProxy,
                    )
                ) {
                    performCheck()
                }
            }
        }
    }

    /** The background worker's check: the version the updates menu would offer, or null. */
    suspend fun backgroundCheck(): UpdateChecker.Offer? = mutex.withLock {
        loadCache()
        performCheck()
        _available.value
    }

    /** The update dialog explicitly requests a fresh result, even while automatic checks are disabled. */
    suspend fun check(): UpdateChecker.Result = mutex.withLock {
        loadCache()
        performCheck()
    }

    private fun loadCache() {
        if (initialized && snapshot?.allowBeta == DataStore.allowBetaUpdate) return
        initialized = true
        snapshot = runCatching { UpdateOfferCache.decode(cacheFile().readText(), BuildConfig.VERSION_CODE.toLong(), DataStore.allowBetaUpdate) }.getOrNull()
    }

    private fun performCheck(): UpdateChecker.Result {
        val channel = DataStore.allowBetaUpdate
        val attemptedViaProxy = DataStore.serviceState.connected
        val result = UpdateChecker.check(app)
        lastAttemptViaProxy = attemptedViaProxy
        // A channel can change while a request is in flight. Its result must not become the new channel's cache.
        if (channel != DataStore.allowBetaUpdate) { snapshot = null; initialized = false; _available.value = null; return result }
        snapshot = UpdateOfferCache.Snapshot(
            BuildConfig.VERSION_CODE.toLong(), channel, System.currentTimeMillis(), result !is UpdateChecker.Result.Failed,
            when (result) {
                is UpdateChecker.Result.Available -> result.offer
                UpdateChecker.Result.UpToDate -> null
                is UpdateChecker.Result.Failed -> snapshot?.offer
            },
        )
        runCatching {
            val file = cacheFile()
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            temp.writeText(UpdateOfferCache.encode(snapshot!!))
            if (!temp.renameTo(file)) temp.delete()
        }
        publishOffer()
        return result
    }

    private fun publishOffer() {
        _available.value = snapshot?.offer?.takeIf {
            BuildConfig.IN_APP_UPDATER && DataStore.updateCheckAuto &&
                UpdateDiscoveryPolicy.acceptsOffer(
                    it.versionCode, it.versionName, it.release.prerelease, BuildConfig.VERSION_CODE.toLong(),
                    BuildConfig.VERSION_NAME, DataStore.allowBetaUpdate, DataStore.updateSkippedVersionCode,
                )
        }
    }

    private fun cacheFile() = File(app.cacheDir, "update/discovery.json")
}
