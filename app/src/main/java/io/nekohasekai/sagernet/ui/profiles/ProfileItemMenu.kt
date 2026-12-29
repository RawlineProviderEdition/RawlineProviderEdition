package app.rawline.mobile.ui.profiles

import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import app.rawline.mobile.ui.SaveDocument
import androidx.appcompat.widget.PopupMenu
import app.rawline.mobile.R
import app.rawline.mobile.SagerNet
import app.rawline.mobile.bg.test.TestSpec
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.GroupSort
import app.rawline.mobile.database.GroupSortAction
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.group.SubscriptionClient
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.confirmAction
import app.rawline.mobile.ktx.isIpAddress
import app.rawline.mobile.ktx.needReload
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.ktx.showAllowingStateLoss
import app.rawline.mobile.ktx.snackbar
import app.rawline.mobile.ktx.startFilesForResult
import app.rawline.mobile.ui.ConfigurationFragment
import app.rawline.mobile.ui.MainActivity
import app.rawline.mobile.ui.PinnedServers
import app.rawline.mobile.ui.profile.ProfileConfigExport
import app.rawline.mobile.ui.profile.ProfileSettingsActivity
import app.rawline.mobile.ui.profile.profileSettingsIntent
import app.rawline.mobile.ui.test.ServiceCheckDialog
import app.rawline.mobile.widget.QRCodeDialog

/** The actions of one profile row: edit, share, the ⋮ menu (tests, resolve, clearing results / traffic, move up/down on TV, delete). */
class ProfileItemMenu(private val host: ConfigurationFragment) {

    private val exportConfig = host.registerForActivityResult(
        SaveDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolver = host.requireContext().contentResolver
        host.launchIo {
            try {
                resolver.openOutputStream(uri)!!.bufferedWriter().use { it.write(DataStore.serverConfig) }
                host.onUi { snackbar(R.string.action_export_msg).show() }
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
            }
        }
    }

    private val editor = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.data?.getBooleanExtra(ProfileSettingsActivity.EXTRA_RESTART_NEEDED, false) == true) host.needReload()
    }

    fun edit(profile: ProxyEntity, group: ProxyGroup?) {
        val context = host.context ?: return
        val resolvedGroup = group ?: GroupRepo.get(profile.groupId)
        if (!app.rawline.mobile.policy.SubscriptionAccessPolicy.canEditServerConfig(resolvedGroup)) {
            host.snackbar(R.string.managed_action_blocked).show()
            return
        }
        editor.launch(profile.profileSettingsIntent(context, resolvedGroup?.isSubscription == true))
    }

    internal fun showMenu(anchor: View, profile: ProxyEntity, adapter: ProfileListAdapter) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menuInflater.inflate(R.menu.double_column_item_menu, popup.menu)
        val menu = popup.menu
        if (profile.serviceChecks.isNotEmpty()) {
            menu.add(R.string.service_check_results).setOnMenuItemClickListener {
                host.launchIo {
                    val stored = ProfileManager.getProfile(profile.id) ?: return@launchIo
                    if (stored.serviceChecks.isNotEmpty()) host.onUi {
                        ServiceCheckDialog.show(requireContext(), stored.displayName(), stored.serviceChecks)
                    }
                }
                true
            }
        }
        val pinned = profile.id in PinnedServers.ids()
        menu.add(if (pinned) R.string.qmobile_unpin else R.string.qmobile_pin).setOnMenuItemClickListener {
            PinnedServers.toggle(profile.id)
            host.launchIo { GroupRepo.postReload(profile.groupId) }
            true
        }
        menu.add(R.string.connection_test_clear_results).setOnMenuItemClickListener {
            host.launchIo {
                ProfileManager.clearTestResults(listOf(profile.id))
                app.rawline.mobile.database.GroupRepo.postReload(profile.groupId)
            }
            true
        }
        menu.add(R.string.clear_traffic_statistics).setOnMenuItemClickListener {
            val service = (host.activity as? app.rawline.mobile.ui.MainActivity)?.connection?.service
            val ids = longArrayOf(profile.id)
            host.launchIo {
                runCatching { service?.resetTraffic(ids) }.onFailure { Logs.w(it) }
                ProfileManager.resetTraffic(ids)
            }
            true
        }
        // the compact card and the compact row have no edit / share buttons
        val noButtons = adapter.isCompact || adapter.isCompactRow
        val canEdit = app.rawline.mobile.policy.SubscriptionAccessPolicy.canEditServerConfig(adapter.group)
        val canShare = app.rawline.mobile.policy.SubscriptionAccessPolicy.canCopyOrShareServer(adapter.group)
        menu.findItem(R.id.action_edit).isVisible = noButtons && canEdit
        menu.findItem(R.id.action_share).isVisible = noButtons && canShare
        // TV only, where a D-pad cannot drag; a filtered list says nothing about the stored order
        val index = adapter.memberIds.indexOf(profile.id)
        val movable = SagerNet.isTv && !adapter.isFiltered && index >= 0
        fun canMove(step: Int) = index >= 0 && adapter.memberIds.getOrNull(index + step)?.let {
            PinnedServers.sameSection(profile.id, it)
        } == true
        menu.findItem(R.id.action_move_up).apply {
            isVisible = movable
            isEnabled = canMove(-1)
        }
        menu.findItem(R.id.action_move_down).apply {
            isVisible = movable
            isEnabled = canMove(1)
        }
        menu.findItem(R.id.action_delete).isEnabled = !host.isStartedProfile(profile.id)
        val address = profile.outbound.getAddress()
        menu.findItem(R.id.action_resolve_domain).isVisible =
            canEdit && !profile.outbound.invalid && address.isNotEmpty() && !address.isIpAddress()
        menu.findItem(R.id.action_clear_test_results).isVisible = profile.hasTestResults()
        menu.findItem(R.id.action_clear_traffic_statistics).isVisible = profile.tx != 0L || profile.rx != 0L
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_edit -> edit(profile, adapter.group)
                R.id.action_share -> showShare(anchor, profile)
                R.id.action_test_url -> test(profile, TestSpec.KIND_URL)
                R.id.action_test_ip -> test(profile, TestSpec.KIND_IP)
                R.id.action_test_speed -> test(profile, TestSpec.KIND_SPEED)
                R.id.action_test_service -> ProfileTests.startServiceProfiles(host, listOf(profile.id), profile.groupId)
                R.id.action_test_compound -> ProfileTests.startCompoundProfiles(host, listOf(profile.id), profile.groupId)
                R.id.action_resolve_domain -> resolve(profile)
                R.id.action_clear_test_results -> clearTestResults(profile)
                R.id.action_clear_traffic_statistics -> clearTraffic(profile, adapter)
                R.id.action_move_up -> move(profile, -1)
                R.id.action_move_down -> move(profile, 1)
                R.id.action_delete -> delete(profile, adapter)
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        popup.show()
    }

    private fun test(profile: ProxyEntity, kind: Int) {
        ProfileTests.startProfiles(host, kind, listOf(profile.id), profile.groupId)
    }

    /** on_menu_resolve_selected_triggered for one profile: no confirmation, like the desktop. */
    private fun resolve(profile: ProxyEntity) {
        host.launchIo {
            val group = GroupRepo.get(profile.groupId)
            if (!app.rawline.mobile.policy.SubscriptionAccessPolicy.canEditServerConfig(group)) {
                host.onUi { snackbar(R.string.managed_action_blocked).show() }
                return@launchIo
            }
            val report = SubscriptionClient.resolveProfiles(profile.groupId, listOf(profile.id))
            if (report.isNotBlank()) host.onUi { snackbar(report).show() }
        }
    }

    /** One profile's share of the group actions, without their confirmation (like resolve). */
    private fun clearTestResults(profile: ProxyEntity) {
        host.launchIo {
            ProfileManager.clearTestResults(listOf(profile.id))
            GroupRepo.postReload(profile.groupId)
        }
    }

    private fun clearTraffic(profile: ProxyEntity, adapter: ProfileListAdapter) {
        val service = (host.activity as? MainActivity)?.connection?.service
        val ids = longArrayOf(profile.id)
        adapter.clearTraffic(profile.id)
        host.launchIo {
            try {
                service?.resetTraffic(ids)
            } catch (e: Exception) {
                Logs.w(e)
            }
            ProfileManager.resetTraffic(ids)
        }
    }

    /** One step in the stored order through Group::EmplaceProfile (the D-pad alternative to dragging). */
    private fun move(profile: ProxyEntity, step: Int) {
        val groupId = profile.groupId
        host.launchIo {
            val ids = PinnedServers.first(ProfileManager.memberIds(groupId)) { it }.toMutableList()
            val from = ids.indexOf(profile.id)
            val to = from + step
            if (from < 0 || to !in ids.indices) return@launchIo
            if (!PinnedServers.sameSection(profile.id, ids[to])) return@launchIo
            java.util.Collections.swap(ids, from, to)
            GroupSort.setSort(groupId, GroupSortAction())
            ProfileManager.setOrder(groupId, ids)
        }
    }

    private fun delete(profile: ProxyEntity, adapter: ProfileListAdapter) {
        if (DataStore.skipDeleteConfirmation) {
            adapter.removeWithUndo(profile)
            return
        }
        val context = host.requireContext()
        context.confirmAction(
            context.resources.getQuantityString(R.plurals.confirm_remove_profiles, 1, 1),
            profile.displayName(),
            R.string.delete,
        ) { adapter.removeWithUndo(profile) }
    }

    fun showShare(anchor: View, profile: ProxyEntity) {
        if (host.select) return
        val group = host.listFor(profile.groupId)?.adapter?.group ?: GroupRepo.get(profile.groupId)
        if (!app.rawline.mobile.policy.SubscriptionAccessPolicy.canCopyOrShareServer(group)) {
            host.snackbar(R.string.managed_action_blocked).show()
            return
        }
        val popup = PopupMenu(anchor.context, anchor)
        popup.menuInflater.inflate(R.menu.profile_share_menu, popup.menu)
        popup.menu.findItem(R.id.action_wireguard_export).isVisible =
            (profile.outbound as? app.rawline.mobile.outbound.types.WireGuard)?.exportWireGuardConf() != null
        // a chain has no link of its own, only the config it starts (bf89f273)
        if (profile.isChain()) {
            popup.menu.removeItem(R.id.action_group_qr)
            popup.menu.removeItem(R.id.action_group_clipboard)
        } else if (profile.exportLink().isEmpty()) {
            popup.menu.findItem(R.id.action_group_qr).subMenu?.removeItem(R.id.action_standard_qr)
            popup.menu.findItem(R.id.action_group_clipboard).subMenu?.removeItem(R.id.action_standard_clipboard)
        }
        popup.setOnMenuItemClickListener { item ->
            try {
                when (item.itemId) {
                    R.id.action_standard_qr -> showCode(profile.exportLink(), profile.displayName())
                    R.id.action_standard_clipboard -> copy(profile.exportLink())
                    R.id.action_universal_qr -> showCode(profile.exportJsonLink(), profile.displayName())
                    R.id.action_universal_clipboard -> copy(profile.exportJsonLink())
                    R.id.action_config_export_clipboard -> exportConfiguration(profile, toFile = false)
                    R.id.action_config_export_file -> exportConfiguration(profile, toFile = true)
                    R.id.action_wireguard_export -> (host.requireActivity() as app.rawline.mobile.ui.MainActivity).exportWireGuard(profile.id)
                    else -> return@setOnMenuItemClickListener false
                }
            } catch (e: Exception) {
                Logs.w(e)
                host.snackbar(e.readableMessage).show()
            }
            true
        }
        popup.show()
    }

    /**
     * Export configuration: the config is built off the main thread, then copied or, through the DataStore, written
     * to the file the user picks. A text too large for the clipboard offers the file instead.
     */
    private fun exportConfiguration(profile: ProxyEntity, toFile: Boolean) {
        // A copy parses its own outbound, so the row's cached one is only ever touched on the main thread.
        val entity = profile.copy()
        host.launchIo {
            val (config, fileName) = try {
                ProfileConfigExport.export(entity)
            } catch (e: Exception) {
                Logs.w(e)
                host.onUi { snackbar(e.readableMessage).show() }
                return@launchIo
            }
            if (toFile) return@launchIo saveToFile(config, fileName)
            host.onUi {
                if (SagerNet.trySetPrimaryClip(config)) {
                    snackbar(R.string.action_export_msg).show()
                } else {
                    snackbar(R.string.action_export_err)
                        .setAction(R.string.action_export_file) { launchIo { saveToFile(config, fileName) } }
                        .show()
                }
            }
        }
    }

    private suspend fun saveToFile(config: String, fileName: String) {
        DataStore.serverConfig = config
        host.onUi { startFilesForResult(exportConfig, fileName) }
    }

    private fun showCode(link: String, name: String) {
        QRCodeDialog(link, name).showAllowingStateLoss(host.parentFragmentManager)
    }

    private fun copy(text: String) {
        val success = SagerNet.trySetPrimaryClip(text)
        host.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err).show()
    }
}
