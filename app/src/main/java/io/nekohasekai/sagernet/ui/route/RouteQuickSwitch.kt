package app.rawline.mobile.ui.route

import android.content.Intent
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import app.rawline.mobile.ui.MobileAlertDialogBuilder as MobileAlertDialogBuilder
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.ktx.snackbar
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.route.RouteProfile
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.ProviderRoutingActivity
import app.rawline.mobile.ui.settings.WarpSettingsFragment
import app.rawline.mobile.ui.warp.WarpClient
import app.rawline.mobile.utils.ru
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The routing-profile quick switch (the desktop Routing menu's profile list and its "Enable Warp" toggle). */
object RouteQuickSwitch {

    /**
     * Pure target resolution for managed groups: returns `(groupId, openDetails)` so clicking
     * "Current routing profile" opens read-only provider routing rules directly when a routing
     * document is stored (or the provider routing overview otherwise), and `null` for unmanaged groups.
     */
    internal fun managedRoutingTarget(group: ProxyGroup?): Pair<Long, Boolean>? {
        if (group == null || group.id <= 0L || !SubscriptionAccessPolicy.isManaged(group)) return null
        val raw = group.subOptions.providerRouting.trim()
        val hasDocument = raw.isNotEmpty() && !raw.equals("off", ignoreCase = true)
        return group.id to hasDocument
    }

    /** A single-choice list of the route profiles; picking another one makes it current. */
    fun show(fragment: Fragment, onSwitched: ((RouteProfile) -> Unit)? = null) {
        fragment.lifecycleScope.launch {
            val managedTarget = withContext(Dispatchers.IO) {
                val activeGroupId = listOf(DataStore.currentProfile, DataStore.selectedProxy)
                    .firstOrNull { it > 0L }
                    ?.let { ProfileManager.getProfile(it)?.groupId }
                    ?: DataStore.currentGroupId()
                val activeGroup = activeGroupId.takeIf { it > 0L }?.let { GroupRepo.get(it) }
                managedRoutingTarget(activeGroup)
            }
            if (managedTarget != null) {
                val context = fragment.context
                if (context != null) {
                    val (gid, openDetails) = managedTarget
                    context.startActivity(
                        Intent(context, ProviderRoutingActivity::class.java)
                            .putExtra("groupId", gid)
                            .putExtra("details", openDetails)
                    )
                } else {
                    fragment.snackbar(R.string.managed_by_provider).show()
                }
                return@launch
            }
            val (profiles, currentId, warp) = withContext(Dispatchers.IO) {
                Triple(RouteManager.usable(), RouteManager.current().id, DataStore.enableWarp)
            }
            val context = fragment.context ?: return@launch
            val names = Array<CharSequence>(profiles.size) { profiles[it].name.ifBlank { "#" + profiles[it].id } }
            MobileAlertDialogBuilder(context)
                .setTitle(R.string.route_profile_quick_switch)
                .setSingleChoiceItems(names, profiles.indexOfFirst { it.id == currentId }) { dialog, which ->
                    dialog.dismiss()
                    val picked = profiles[which]
                    if (picked.id == currentId) return@setSingleChoiceItems
                    fragment.lifecycleScope.launch {
                        val kept = switchTo(picked.id)
                        fragment.snackbar(switchedMessage(fragment, names[which], kept)).show()
                        onSwitched?.invoke(picked)
                    }
                }
                .setNeutralButton(if (warp) R.string.warp_disable else R.string.warp_enable) { _, _ ->
                    setWarpEnabled(fragment, !warp)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    /**
     * D15: current_route_id is global; a running service reloads at once, as the desktop restarts the profile, unless
     * the running profile's group keeps its own routing profile (ConnectionModes.cpp:220-226). Returns that group's
     * name, null when it does not apply.
     */
    suspend fun switchTo(id: Long): String? = withContext(Dispatchers.IO) {
        val runningGroup = DataStore.currentProfile.takeIf { it > 0L }
            ?.let { ProfileManager.getProfile(it)?.groupId }
            ?.let { GroupRepo.get(it) }
        if (SubscriptionAccessPolicy.isManaged(runningGroup)) {
            return@withContext runningGroup?.displayName()
        }
        DataStore.currentRouteId = id
        if (!DataStore.serviceState.started) return@withContext null
        RouteManager.groupKeepingRunningRoute()?.let { return@withContext it.displayName() }
        SagerNet.reloadService()
        null
    }

    /** Picks [id] for the subscription [gid] too: its provider's routing goes off, as the user's own choice. */
    suspend fun leaveProvider(gid: Long, id: Long): String? {
        val left = withContext(Dispatchers.IO) {
            val options = GroupRepo.get(gid)?.subOptions
            val used = options != null && options.providerRoutingEnabled && options.routingProvider.isNotBlank() &&
                ProfileManager.runningProfileId().let { SagerDatabase.proxyDao.getById(it)?.groupId } == gid
            setProvider(gid, false)
            used
        }
        val kept = switchTo(id)
        // The running server's group keeps its own profile, but until now the provider's routing could stand over it.
        if (kept != null && left) SagerNet.reloadService()
        return kept
    }

    /** The provider's routing of the subscription [gid] again; a running server of it reloads. */
    suspend fun useProvider(gid: Long) = withContext(Dispatchers.IO) {
        setProvider(gid, true)
        if (DataStore.serviceState.started && ProfileManager.runningProfileId().let { SagerDatabase.proxyDao.getById(it)?.groupId } == gid)
            SagerNet.reloadService()
    }

    private fun setProvider(gid: Long, enabled: Boolean) = SagerDatabase.instance.runInTransaction {
        val group = GroupRepo.get(gid) ?: return@runInTransaction
        group.subOptions.providerRoutingEnabled = enabled
        group.subOptions.providerRoutingManual = true
        SagerDatabase.groupDao.update(group)
    }

    /** route_switched, followed by why the running profile did not follow when a group [kept] its own. */
    fun switchedMessage(fragment: Fragment, name: CharSequence, kept: String?): String {
        val switched = fragment.getString(R.string.route_switched, name)
        return if (kept == null) switched else switched + "\n" + fragment.getString(R.string.route_group_keeps_own, kept)
    }

    /** "Enable Warp" (mainwindow_setup.cpp:893-903): saves enable_warp and reloads a running service. */
    fun setWarpEnabled(fragment: Fragment, enabled: Boolean, onDone: (() -> Unit)? = null) {
        fragment.lifecycleScope.launch {
            val ready = !enabled || withContext(Dispatchers.IO) { WarpClient.isGenerated() }
            if (!fragment.isAdded) return@launch
            applyWarp(fragment, enabled, ready)
            onDone?.invoke()
        }
    }

    private fun applyWarp(fragment: Fragment, enabled: Boolean, ready: Boolean) {
        val activity = fragment.activity as? MainActivity
        if (!ready) {
            DataStore.enableWarp = false
            fragment.snackbar(ru("Сначала добавьте WARP")).apply {
                if (activity != null) setAction(R.string.settings) {
                    val screen = WarpSettingsFragment::class.java.name
                    activity.openSettingsScreen(screen, activity.getString(R.string.warp_settings))
                }
            }.show()
        } else {
            DataStore.enableWarp = enabled
            if (DataStore.serviceState.started) SagerNet.reloadService()
            fragment.snackbar(fragment.getString(if (enabled) R.string.warp_enabled else R.string.warp_disabled)).show()
        }
    }
}
