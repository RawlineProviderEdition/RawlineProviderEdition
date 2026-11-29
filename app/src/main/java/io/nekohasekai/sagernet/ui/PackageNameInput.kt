package app.rawline.mobile.ui

import android.content.Context
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import app.rawline.mobile.ui.MobileAlertDialogBuilder as MobileAlertDialogBuilder

import com.google.android.material.snackbar.Snackbar
import app.rawline.mobile.R
import app.rawline.mobile.ktx.dp2px
import app.rawline.mobile.outbound.config.AppPackageMatcher

/**
 * "Add package name…" of the package pickers, for apps the list cannot show (hidden, not installed yet, restored from
 * a backup). Several names may be entered, separated by spaces, commas or new lines.
 */
object PackageNameInput {

    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*$")

    fun isPackageName(name: String, allowWildcards: Boolean = false): Boolean =
        PACKAGE_NAME.matches(name) || (allowWildcards && AppPackageMatcher.isWildcard(name))

    /** A clipboard import's names that are no package (a URL, a sentence): the import is refused, not cleaned up. */
    fun rejectInvalid(view: View, names: List<String>, allowWildcards: Boolean = false): Boolean {
        val invalid = names.filterNot { isPackageName(it, allowWildcards) }
        if (invalid.isEmpty()) return false
        Snackbar.make(
            view, view.context.getString(R.string.picker_invalid_package, invalid.take(3).joinToString(", ")),
            Snackbar.LENGTH_LONG,
        ).show()
        return true
    }

    fun show(context: Context, allowWildcards: Boolean = false, onResult: (List<String>) -> Unit) {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = if (allowWildcards) "com.example.app, ru.*" else "com.example.app"
        }
        val container = FrameLayout(context).apply {
            setPadding(dp2px(24), dp2px(8), dp2px(24), 0)
            addView(input)
        }
        MobileAlertDialogBuilder(context)
            .setTitle(R.string.picker_add_package_title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val names = input.text.toString().split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
                val invalid = names.filterNot { isPackageName(it, allowWildcards) }
                if (invalid.isNotEmpty()) {
                    Toast.makeText(
                        context, context.getString(R.string.picker_invalid_package, invalid.joinToString(", ")),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                val valid = names.filter { isPackageName(it, allowWildcards) }.distinct()
                if (valid.isNotEmpty()) onResult(valid)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
