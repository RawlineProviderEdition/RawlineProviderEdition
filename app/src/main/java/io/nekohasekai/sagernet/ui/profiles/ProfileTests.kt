package app.rawline.mobile.ui.profiles

import android.content.Context
import app.rawline.mobile.ui.MobileAlertDialogBuilder as MobileAlertDialogBuilder
import app.rawline.mobile.R
import app.rawline.mobile.bg.test.TestSpec
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.ktx.snackbar
import app.rawline.mobile.ui.ConfigurationFragment
import app.rawline.mobile.ui.test.CompoundTestDialog
import app.rawline.mobile.ui.test.TestSessionClient

/**
 * The test entry points of the profiles screen (desktop TestRunner scopes: group, selection, one profile); the
 * running connection's speed test is on the stats bar's long-press menu (MainActivity).
 */
internal object ProfileTests {

    /** Url Test / Speedtest / Resolve out IP for the group, in list order. */
    fun startGroup(host: ConfigurationFragment, kind: Int, groupId: Long) {
        confirmSpeed(host, kind, many = true) { TestSessionClient.startGroup(kind, groupId) }
    }

    /** Selected profiles (or one); [groupId] lets the panel offer "Sort" afterwards. */
    fun startProfiles(host: ConfigurationFragment, kind: Int, ids: List<Long>, groupId: Long) {
        if (ids.isEmpty()) return
        confirmSpeed(host, kind, many = ids.size > 1) { TestSessionClient.startProfiles(kind, ids, groupId) }
    }

    /** Speed tests of more than one profile ask first: they move a lot of data. */
    private fun confirmSpeed(host: ConfigurationFragment, kind: Int, many: Boolean, start: () -> Boolean) {
        if (kind != TestSpec.KIND_SPEED || !many) return report(host, start())
        MobileAlertDialogBuilder(host.requireContext())
            .setTitle(R.string.speed_test_confirm_title)
            .setMessage(R.string.speed_test_confirm_message)
            .setPositiveButton(R.string.profiles_test_start) { _, _ -> report(host, start()) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Service Check Group: the group's members, counted like the selection (desktop group->Profiles()). */
    fun startServiceGroup(host: ConfigurationFragment, groupId: Long) {
        host.launchIo {
            val count = ProfileManager.memberIds(groupId).size
            host.onUi {
                confirmService(requireContext(), count) {
                    report(this, TestSessionClient.startGroup(TestSpec.KIND_SERVICE, groupId))
                }
            }
        }
    }

    /** Service Check of the selected profiles (or one). */
    fun startServiceProfiles(host: ConfigurationFragment, ids: List<Long>, groupId: Long) {
        if (ids.isEmpty()) return
        confirmService(host.requireContext(), ids.size) {
            report(host, TestSessionClient.startProfiles(TestSpec.KIND_SERVICE, ids, groupId))
        }
    }

    /** Compound Test of the group's members. */
    fun startCompoundGroup(host: ConfigurationFragment, groupId: Long) {
        host.launchIo {
            val ids = ProfileManager.memberIds(groupId)
            host.onUi { startCompoundProfiles(this, ids, groupId) }
        }
    }

    /** Compound Test of the selected profiles (or one). */
    fun startCompoundProfiles(host: ConfigurationFragment, ids: List<Long>, groupId: Long) =
        CompoundTestDialog.start(host.requireContext(), ids, groupId) { report(host, false) }

    /** startServiceChecks (mainwindow_setup.cpp): refused above the runner's limit, asked first above 20 profiles. */
    fun confirmService(context: Context, count: Int, start: () -> Unit) {
        when {
            count > TestSpec.SERVICE_MAX_PROFILES -> MobileAlertDialogBuilder(context)
                .setTitle(R.string.service_check)
                .setMessage(context.getString(R.string.service_check_too_many, TestSpec.SERVICE_MAX_PROFILES))
                .setPositiveButton(android.R.string.ok, null)
                .show()

            count > TestSpec.SERVICE_CONFIRM_ABOVE -> MobileAlertDialogBuilder(context)
                .setTitle(R.string.service_check)
                .setMessage(context.getString(R.string.service_check_confirm, count))
                .setPositiveButton(R.string.profiles_test_start) { _, _ -> start() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()

            else -> start()
        }
    }

    private fun report(host: ConfigurationFragment, started: Boolean) {
        if (!started) host.snackbar(R.string.profiles_test_busy).show()
    }
}
