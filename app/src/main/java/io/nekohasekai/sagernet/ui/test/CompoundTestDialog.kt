package app.rawline.mobile.ui.test

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.NestedScrollView
import androidx.core.widget.TextViewCompat
import app.rawline.mobile.R
import app.rawline.mobile.bg.CoreServiceClient
import app.rawline.mobile.bg.test.ServiceTestRunner
import app.rawline.mobile.bg.test.TestSpec
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.dp2px
import app.rawline.mobile.ktx.runOnMainDispatcher
import app.rawline.mobile.ui.MobileAlertDialogBuilder
import app.rawline.mobile.ui.MobilePalette
import com.google.android.material.checkbox.MaterialCheckBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The compound test's steps (TestRunner::CompoundPlan); [removeUnavailable] is only set with [url]. */
data class CompoundPlan(
    val url: Boolean,
    val removeUnavailable: Boolean,
    val services: Boolean,
    val speed: Boolean,
    val serviceIds: List<String>,
) {
    fun applyTo(spec: TestSpec): TestSpec = spec.copy(
        kind = TestSpec.KIND_COMPOUND,
        compoundUrl = url,
        compoundRemoveUnavailable = removeUnavailable,
        compoundServices = services,
        compoundSpeed = speed,
        compoundServiceIds = serviceIds,
    )
}

/**
 * DialogCompoundTest: the compound test's steps and the services its service check must reach, as last started; Start
 * saves them and starts the test of [show]'s profiles.
 */
internal object CompoundTestDialog {

    private const val DISABLED_ALPHA = 0.38f

    @Volatile
    private var known: ServiceTestRunner.Catalog? = null

    /** The services the core checks, asked for once: this process has no core. */
    private suspend fun catalog(): ServiceTestRunner.Catalog? {
        known?.let { return it }
        return try {
            withContext(Dispatchers.IO) { CoreServiceClient.call { it.describeServiceChecks() } }
                ?.let(ServiceTestRunner::parseCatalog)?.takeIf { it.checks.isNotEmpty() }?.also { known = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
            null
        }
    }

    /** The compound test of [ids], refused with a message when its service check could not take them all; [onBusy] when another test runs. */
    fun start(context: Context, ids: List<Long>, groupId: Long, onBusy: () -> Unit) {
        if (ids.isEmpty()) return
        show(context) { plan ->
            // Without a URL test first every profile goes on to the service check.
            if (plan.services && !plan.url && ids.size > TestSpec.SERVICE_MAX_PROFILES) {
                MobileAlertDialogBuilder(context)
                    .setTitle(R.string.compound_test)
                    .setMessage(context.getString(R.string.service_check_too_many, TestSpec.SERVICE_MAX_PROFILES))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            } else if (!TestSessionClient.startCompound(ids, groupId, plan)) {
                onBusy()
            }
        }
    }

    private fun show(context: Context, onStart: (CompoundPlan) -> Unit) {
        val store = DataStore.configurationStore
        var chosen = SettingsRegistry.COMPOUND_TEST_SERVICE_IDS.read(store)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(20), dp2px(8), dp2px(20), dp2px(4))
        }

        /** One step: a card with its box and whatever belongs to it. */
        fun card(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = MobilePalette.rowShape(context)
            setPadding(dp2px(8), dp2px(2), dp2px(12), dp2px(6))
        }.also {
            layout.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp2px(8) })
        }

        fun LinearLayout.put(view: View, start: Int = 0) =
            addView(view, LinearLayout.LayoutParams(-1, -2).apply { marginStart = start })

        fun box(@StringRes label: Int, checked: Boolean, strong: Boolean = false) = MaterialCheckBox(context).apply {
            setText(label)
            isChecked = checked
            if (strong) setTypeface(typeface, Typeface.BOLD)
        }

        fun caption(@StringRes label: Int) = TextView(context).apply {
            TextViewCompat.setTextAppearance(this, CAPTION)
            setTextColor(TestFormat.themeColor(context, android.R.attr.textColorSecondary, Color.GRAY))
            setText(label)
        }

        layout.addView(TextView(context).apply {
            TextViewCompat.setTextAppearance(this, BODY)
            setText(R.string.compound_test_intro)
        })
        val url = box(R.string.test_panel_kind_url, SettingsRegistry.COMPOUND_TEST_URL.read(store), strong = true)
        // The nested rows line up with the text of the box above them.
        val indent = url.compoundPaddingLeft.takeIf { it > 0 } ?: dp2px(32)
        val removeUnavailable = box(
            R.string.compound_test_remove_unavailable, SettingsRegistry.COMPOUND_TEST_REMOVE_UNAVAILABLE.read(store),
        )
        card().apply {
            put(url)
            put(removeUnavailable, indent)
            put(caption(R.string.compound_test_remove_unavailable_tip), indent * 2)
        }
        val services = box(R.string.service_check, SettingsRegistry.COMPOUND_TEST_SERVICES.read(store), strong = true)
        val picker = TextView(context).apply {
            TextViewCompat.setTextAppearance(this, BODY)
            setTextColor(TestFormat.themeColor(context, R.attr.colorAccent, Color.BLUE))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp2px(48)
            val ripple = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
                setBackgroundResource(ripple.resourceId)
            }
        }
        card().apply {
            put(services)
            put(caption(R.string.compound_test_services_tip), indent)
            put(picker, indent)
        }
        val speed = box(R.string.test_panel_kind_speed, SettingsRegistry.COMPOUND_TEST_SPEED.read(store), strong = true)
        card().put(speed)

        val dialog = MobileAlertDialogBuilder(context)
            .setTitle(R.string.compound_test)
            .setView(NestedScrollView(context).apply {
                addView(layout)
                MobilePalette.showScrollIndicator(this)
            })
            .setPositiveButton(R.string.profiles_test_start) { _, _ ->
                SettingsRegistry.COMPOUND_TEST_URL.write(store, url.isChecked)
                SettingsRegistry.COMPOUND_TEST_REMOVE_UNAVAILABLE.write(store, removeUnavailable.isChecked)
                SettingsRegistry.COMPOUND_TEST_SERVICES.write(store, services.isChecked)
                SettingsRegistry.COMPOUND_TEST_SPEED.write(store, speed.isChecked)
                SettingsRegistry.COMPOUND_TEST_SERVICE_IDS.write(store, chosen)
                onStart(
                    CompoundPlan(
                        url = url.isChecked,
                        removeUnavailable = url.isChecked && removeUnavailable.isChecked,
                        services = services.isChecked,
                        speed = speed.isChecked,
                        serviceIds = chosen,
                    )
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        fun update() {
            removeUnavailable.isEnabled = url.isChecked
            picker.isEnabled = services.isChecked
            picker.alpha = if (services.isChecked) 1f else DISABLED_ALPHA
            // The ids stand in while the services are unknown.
            val names = known?.checks?.filter { it.id in chosen }?.map { it.name } ?: chosen
            picker.text = names.joinToString(", ").ifEmpty { context.getString(R.string.compound_test_choose_services) }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled =
                (url.isChecked || services.isChecked || speed.isChecked) && (!services.isChecked || names.isNotEmpty())
        }

        for (step in listOf(url, services, speed)) step.setOnCheckedChangeListener { _, _ -> update() }
        picker.setOnClickListener {
            runOnMainDispatcher {
                val services = catalog()
                if (!dialog.isShowing) return@runOnMainDispatcher
                if (services == null) {
                    MobileAlertDialogBuilder(context)
                        .setMessage(R.string.service_check_services_unknown)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                } else {
                    pick(context, services, chosen) {
                        chosen = it
                        update()
                    }
                }
            }
        }
        dialog.show()
        update()
        if (known == null) runOnMainDispatcher { if (catalog() != null && dialog.isShowing) update() }
    }

    /** The service list, a section per category, ticked with [chosen]; ids the core no longer lists stay chosen. */
    private fun pick(
        context: Context, catalog: ServiceTestRunner.Catalog, chosen: List<String>, onPicked: (List<String>) -> Unit,
    ) {
        val boxes = LinkedHashMap<String, CheckBox>()
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(24), dp2px(4), dp2px(24), dp2px(8))
        }
        val listed = catalog.categories.mapTo(HashSet()) { it.id }
        val sections = catalog.categories.map { it.id to it.name } + ("" to "")
        for ((id, title) in sections) {
            val members = catalog.checks.filter { (if (it.category in listed) it.category else "") == id && it.id !in boxes }
            if (members.isEmpty()) continue
            if (title.isNotEmpty()) layout.addView(TextView(context).apply {
                TextViewCompat.setTextAppearance(this, HEADING)
                text = title
                setPadding(0, dp2px(12), 0, dp2px(2))
            })
            for (check in members) {
                val box = MaterialCheckBox(context).apply {
                    text = check.name
                    isChecked = check.id in chosen
                }
                boxes[check.id] = box
                layout.addView(box, LinearLayout.LayoutParams(-1, -2))
            }
        }
        MobileAlertDialogBuilder(context)
            .setTitle(R.string.compound_test_choose_services)
            .setView(NestedScrollView(context).apply {
                addView(layout)
                MobilePalette.showScrollIndicator(this)
            })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                onPicked(boxes.filterValues { it.isChecked }.keys.toList() + chosen.filter { it !in boxes })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private val BODY = com.google.android.material.R.style.TextAppearance_MaterialComponents_Body2
    private val CAPTION = com.google.android.material.R.style.TextAppearance_MaterialComponents_Caption
    private val HEADING = com.google.android.material.R.style.TextAppearance_MaterialComponents_Subtitle2
}
