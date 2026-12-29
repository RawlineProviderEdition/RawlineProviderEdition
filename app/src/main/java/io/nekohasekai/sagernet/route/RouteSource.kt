package app.rawline.mobile.route

import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.group.ProviderApps
import app.rawline.mobile.outbound.json.JsonInput

/**
 * Which routing a server of [ProxyGroup] runs with, in the order CoreConfigs.buildMainWith decides it: the group's own
 * routing profile, else the subscription's Happ / Incy routing, else the global routing profile. The apps the
 * subscription sends ([ProviderApps]) apply whichever routing it is.
 */
object RouteSource {
    enum class Kind { GROUP, PROVIDER, PROVIDER_OFF, CLIENT }

    /** [provider]: the routing the subscription brought, on or not, while no routing profile of its own decides; null without one. */
    data class Info(val kind: Kind, val name: String, val apps: ProviderApps?, val provider: String? = null) {
        /** The provider's routing decides; picking a client profile turns it off (RouteQuickSwitch.leaveProvider). */
        val providerLocked: Boolean get() = kind == Kind.PROVIDER || kind == Kind.PROVIDER_OFF
    }

    fun of(group: ProxyGroup?): Info {
        // Rows without their rules: the home screen asks this for every card on each refresh.
        val global = RouteManager.header(DataStore.currentRouteId)?.takeUnless { it.isRaw }
            ?: RouteManager.current().let { RouteManager.header(it.id) } ?: return Info(Kind.CLIENT, "", null)
        if (group == null) return Info(Kind.CLIENT, global.name, null)
        // A raw group profile is skipped by buildMainWith (RouteManager.routeFor), so it does not decide the routing either.
        val own = RouteManager.groupRouteId(group).takeIf { it > 0L && it != global.id }?.let { RouteManager.header(it) }?.takeUnless { it.isRaw }
        return app.rawline.mobile.policy.ManagedRuntimePolicy.resolveRouteSource(group, global.name, own?.name)
    }

    internal fun kind(provider: String, enabled: Boolean, routing: String, globalName: String, apps: ProviderApps?): Info {
        if (provider.isBlank()) return Info(Kind.CLIENT, globalName, apps)
        val name = JsonInput.parseObjectOrNull(routing)?.string("Name").orEmpty().ifBlank { provider }
        if (!enabled) return Info(Kind.CLIENT, globalName, apps, name.takeIf { routing.isNotBlank() && routing != "off" })
        if (routing == "off") return Info(Kind.PROVIDER_OFF, provider, apps, provider)
        return Info(Kind.PROVIDER, name, apps, name)
    }
}
