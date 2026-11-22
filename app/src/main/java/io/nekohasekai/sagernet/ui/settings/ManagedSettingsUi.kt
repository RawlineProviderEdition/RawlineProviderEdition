package app.rawline.mobile.ui.settings

import android.content.Context
import androidx.preference.Preference
import androidx.preference.TwoStatePreference
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.policy.SubscriptionAccessPolicy

/** Shared helper for read-only "Managed by provider" UI locks on security-critical settings screens. */
internal object ManagedSettingsUi {

    /**
     * Returns the active provider-managed [ProxyGroup] if the running/selected profile (or current group tab)
     * belongs to a managed subscription; returns null for unmanaged subscriptions and basic groups.
     */
    fun activeManagedGroup(): ProxyGroup? {
        val profileId = DataStore.currentProfile.takeIf { it > 0L }
            ?: DataStore.selectedProxy.takeIf { it > 0L }
            ?: 0L
        val profileGroup = if (profileId > 0L) {
            runCatching { ProfileManager.getProfile(profileId)?.groupId }.getOrNull()
                ?.takeIf { it > 0L }
                ?.let { runCatching { GroupRepo.get(it) }.getOrNull() }
        } else {
            null
        }
        if (SubscriptionAccessPolicy.isManaged(profileGroup)) return profileGroup
        val currentGroup = runCatching { GroupRepo.get(DataStore.currentGroupId()) }.getOrNull()
        return currentGroup?.takeIf { SubscriptionAccessPolicy.isManaged(it) }
    }

    /** True when the active managed group has a provider-controlled per-app routing policy. */
    fun hasManagedAppPolicy(group: ProxyGroup?): Boolean {
        if (!SubscriptionAccessPolicy.isManaged(group)) return false
        val opts = group!!.subOptions
        return opts.providerApps.isNotBlank() || opts.appPolicyRequired
    }

    fun lockToggle(
        pref: TwoStatePreference?,
        checked: Boolean,
        context: Context,
        summaryRes: Int = R.string.managed_by_provider_summary,
    ) {
        if (pref == null) return
        if (pref.isChecked != checked) pref.isChecked = checked
        pref.isEnabled = false
        pref.summaryProvider = null
        pref.summary = context.getString(summaryRes)
        pref.setOnPreferenceChangeListener { _, _ -> false }
    }

    fun lockPreference(
        pref: Preference?,
        context: Context,
        summaryRes: Int = R.string.managed_by_provider,
    ) {
        if (pref == null) return
        pref.isEnabled = false
        pref.summaryProvider = null
        pref.summary = context.getString(summaryRes)
        pref.setOnPreferenceChangeListener { _, _ -> false }
    }
}
