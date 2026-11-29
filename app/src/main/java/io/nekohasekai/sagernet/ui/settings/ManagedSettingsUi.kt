package app.rawline.mobile.ui.settings

import android.content.Context
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Fail-closed lock state for settings screens whose managed status is resolved asynchronously. */
internal enum class ManagedLockState {
    /** Async active-group lookup has not resolved yet: managed-restricted controls must stay disabled. */
    PENDING,
    /** Active group is confirmed provider-managed: controls stay disabled with provider-managed labels. */
    MANAGED,
    /** Active group is confirmed unmanaged: controls are interactive. */
    UNMANAGED,
}

/**
 * Tracks fail-closed managed lock state for a [PreferenceFragmentCompat] and snapshots original
 * persistence/summary metadata before locking so transitioning managed -> unmanaged restores cleanly.
 */
internal class ManagedPreferenceGate {

    private data class Snapshot(
        val persistent: Boolean,
        val summary: CharSequence?,
        val summaryProvider: Preference.SummaryProvider<Preference>?,
    )

    private val snapshots = HashMap<String, Snapshot>()

    var state: ManagedLockState = ManagedLockState.PENDING
        private set

    /** True while pending or confirmed managed (fail-closed). */
    val isLocked: Boolean
        get() = state != ManagedLockState.UNMANAGED

    /** True only after the active group is confirmed provider-managed. */
    val isConfirmedManaged: Boolean
        get() = state == ManagedLockState.MANAGED

    /** True only after the active group is confirmed unmanaged. */
    val isConfirmedUnmanaged: Boolean
        get() = state == ManagedLockState.UNMANAGED

    fun markPending() {
        state = ManagedLockState.PENDING
    }

    fun markManaged() {
        state = ManagedLockState.MANAGED
    }

    fun markUnmanaged() {
        state = ManagedLockState.UNMANAGED
    }

    /** Synchronously disables [keys] before an async managed-state lookup starts (fail-closed). */
    fun disablePending(fragment: PreferenceFragmentCompat, keys: Iterable<String>) {
        markPending()
        for (key in keys) {
            fragment.findPreference<Preference>(key)?.isEnabled = false
        }
    }

    fun lockSwitch(pref: TwoStatePreference?, checked: Boolean, label: CharSequence) {
        if (pref == null) return
        snapshotIfNeeded(pref)
        pref.isPersistent = false
        if (pref.isChecked != checked) pref.isChecked = checked
        pref.isEnabled = false
        pref.summaryProvider = null
        pref.summary = label
    }

    fun lockPreference(pref: Preference?, label: CharSequence) {
        if (pref == null) return
        snapshotIfNeeded(pref)
        pref.isEnabled = false
        pref.summaryProvider = null
        pref.summary = label
    }

    fun unlock(
        pref: Preference?,
        enabled: Boolean = true,
        restoredChecked: Boolean? = null,
    ) {
        if (pref == null) return
        val key = pref.key
        val snapshot = if (key != null) snapshots.remove(key) else null
        if (snapshot != null) {
            pref.summaryProvider = snapshot.summaryProvider
            if (snapshot.summaryProvider == null) {
                pref.summary = snapshot.summary
            }
            if (pref is TwoStatePreference && restoredChecked != null && pref.isChecked != restoredChecked) {
                pref.isPersistent = false
                pref.isChecked = restoredChecked
            }
            pref.isPersistent = snapshot.persistent
        }
        pref.isEnabled = enabled
    }

    @Suppress("UNCHECKED_CAST")
    private fun snapshotIfNeeded(pref: Preference) {
        val key = pref.key ?: return
        if (key in snapshots) return
        val provider = pref.summaryProvider as? Preference.SummaryProvider<Preference>
        snapshots[key] = Snapshot(
            persistent = pref.isPersistent,
            summary = if (provider == null) pref.summary else null,
            summaryProvider = provider,
        )
    }
}

/** Shared helper for read-only "Managed by provider" UI locks on security-critical settings screens. */
internal object ManagedSettingsUi {

    /**
     * Resolves on [Dispatchers.IO] whether the active running/selected profile's group (falling back
     * to the current group tab) is provider-managed.
     */
    suspend fun isActiveProfileGroupManaged(): Boolean = withContext(Dispatchers.IO) {
        val activeGroupId = listOf(DataStore.currentProfile, DataStore.selectedProxy)
            .firstOrNull { it > 0L }
            ?.let { runCatching { ProfileManager.getProfile(it)?.groupId }.getOrNull() }
            ?: DataStore.currentGroupId()
        val activeGroup = activeGroupId.takeIf { it > 0L }?.let { runCatching { GroupRepo.get(it) }.getOrNull() }
        SubscriptionAccessPolicy.isManaged(activeGroup)
    }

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
