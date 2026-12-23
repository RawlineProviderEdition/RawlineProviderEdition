package app.rawline.mobile.ui.profile

import app.rawline.mobile.bg.proto.CoreConfigs
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.ktx.toStringPretty
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import org.json.JSONObject

/** "Export configuration" of the profile share menu: the core configs the profile would start with, as pretty JSON. */
object ProfileConfigExport {

    /**
     * The config text and a file name for it: sing-box, then the Xray config and every Xray full config instance
     * (on_menu_export_config_triggered, mainwindow_profiles.cpp:182-229). All come from one build, because the
     * sing-box <-> Xray bridge ports and credentials are generated per build. Reads the database: call it off the
     * main thread.
     */
    fun export(entity: ProxyEntity): Pair<String, String> {
        val group = GroupRepo.get(entity.groupId)
        SubscriptionAccessPolicy.requireExportAllowed(group, "export configuration")
        val referencedIds = LinkedHashSet<Long>()
        group?.frontProxyId?.takeIf { it > 0L }?.let(referencedIds::add)
        group?.landingProxyId?.takeIf { it > 0L }?.let(referencedIds::add)
        when (val outbound = entity.outbound) {
            is app.rawline.mobile.outbound.types.Chain -> referencedIds.addAll(outbound.list)
            is app.rawline.mobile.outbound.types.AutoSelector -> {
                for (gid in outbound.gids) {
                    SubscriptionAccessPolicy.requireExportAllowed(GroupRepo.get(gid), "export referenced managed group")
                }
            }
        }
        for (refId in referencedIds) {
            val refProfile = app.rawline.mobile.database.SagerDatabase.proxyDao.getById(refId) ?: continue
            SubscriptionAccessPolicy.requireExportAllowed(GroupRepo.get(refProfile.groupId), "export referenced managed server")
        }
        val result = CoreConfigs.buildMain(entity, resolveServerAddresses = false)

        val xrayConfigs = ArrayList<String>()
        result.xrayConfig?.takeIf { it.isNotBlank() }?.let(xrayConfigs::add)
        xrayConfigs.addAll(result.xrayFullConfigs.filter { it.isNotBlank() })

        val text = StringBuilder(JSONObject(result.coreConfig).toStringPretty())
        xrayConfigs.forEachIndexed { i, xray ->
            val label = if (xrayConfigs.size == 1) "xray" else "xray ${i + 1}"
            text.append("\n\n// ").append(label).append('\n').append(JSONObject(xray).toStringPretty())
        }
        val name = if (xrayConfigs.isEmpty()) "${entity.displayName()}.json" else "${entity.displayName()}.txt"
        return text.toString() to name
    }
}
