package app.rawline.mobile.ui

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.TextUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.widget.applyInsetMargin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class CurrentConnectionsFragment : ToolbarFragment(R.layout.layout_current_connections) {
    private lateinit var list: RecyclerView
    private lateinit var message: TextView
    private val processes = mutableMapOf<String, String>()
    private val expanded = mutableSetOf<String>()
    private var subscription: Job? = null
    private var activeRows = emptyList<ActiveConnection>()
    private var feedProfile = 0L
    private var profileName = ""
    private val actions = ConnectionActions(this)
    private val adapter = ConnectionAdapter({ key ->
        if (!expanded.add(key)) expanded.remove(key)
        render()
    }, ::openMenu)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar?.setTitle(R.string.home_connections)
        list = view.findViewById(R.id.current_connection_list)
        list.applyInsetMargin(bottom = true, horizontal = true)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        list.itemAnimator = null
        MobilePalette.showScrollIndicator(list)
        message = view.findViewById(R.id.current_connection_message)
        message.setTextColor(MobilePalette.muted)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                onServiceStateChanged()
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    subscription?.cancel()
                }
            }
        }
    }

    fun onServiceStateChanged() {
        if (view == null || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        if (!DataStore.serviceState.connected || !DataStore.apiDashboardEnabled) {
            subscription?.cancel()
            subscription = null
            activeRows = emptyList()
            adapter.submitList(emptyList())
            showStatus(if (DataStore.serviceState.connected) R.string.connections_unavailable else R.string.connections_stopped)
            return
        }
        val profile = DataStore.currentProfile
        if (subscription?.isActive == true && profile == feedProfile) return
        subscription?.cancel()
        feedProfile = profile
        showStatus(R.string.connecting)
        subscription = viewLifecycleOwner.lifecycleScope.launch {
            profileName = withContext(Dispatchers.IO) { ProfileManager.getProfile(profile)?.displayName().orEmpty() }
            ConnectionFeed.subscribe(DataStore.coreBoxApiPort, DataStore.coreBoxApiSecret)
                .conflate()
                .retryWhen { cause, _ ->
                    if (cause !is IOException) return@retryWhen false
                    showStatus(R.string.connections_unavailable)
                    delay(1500)
                    true
                }
                .collect {
                    activeRows = it
                    render()
                    delay(400)
                }
        }
    }

    /** For the UI test: the rows a feed update would bring. */
    @androidx.annotation.VisibleForTesting
    internal fun showConnections(rows: List<ActiveConnection>) {
        activeRows = rows
        render()
    }

    private fun showStatus(text: Int) {
        message.setText(text)
        message.visibility = View.VISIBLE
        list.visibility = View.GONE
    }

    private fun render() {
        if (activeRows.isEmpty()) {
            showStatus(R.string.connections_empty)
            return
        }
        message.visibility = View.GONE
        list.visibility = View.VISIBLE
        val groups = activeRows.groupBy { it.process }
        // A process's connections open inside its own row, not as rows of their own.
        val rows = groups.entries.sortedBy { displayProcess(it.key) }.map { (process, connections) ->
            val open = process in expanded
            val title = "${if (open) "▾" else "▸"}  ${displayProcess(process)} (${connections.size})"
            val route = connections.map { displayRoute(it.route) }.distinct().singleOrNull().orEmpty()
            val traffic = traffic(connections.sumOf { it.upload }, connections.sumOf { it.download })
            Line("group:$process", title, listOf(route, traffic).filter(String::isNotBlank).joinToString("  ·  "), process,
                if (open) connections.map {
                    Child(it.id, it.destination.ifEmpty { "—" }, listOf(it.protocol, displayRoute(it.route), traffic(it.upload, it.download))
                        .filter(String::isNotBlank).joinToString("  ·  "))
                } else emptyList())
        }
        adapter.submitList(rows)
    }

    /** [id] null: the whole app's row. */
    private fun openMenu(anchor: View, process: String, id: String?) {
        val rows = activeRows.filter { it.process == process }
        val connection = if (id == null) null else rows.firstOrNull { it.id == id } ?: return
        val installed = process.isNotBlank() && try {
            requireContext().packageManager.getApplicationInfo(process, 0); true
        } catch (_: PackageManager.NameNotFoundException) { false }
        actions.show(anchor, connection, if (installed) process else "", displayProcess(process),
            if (connection != null) listOf(connection.id) else rows.map { it.id }) { open ->
            expanded.clear()
            if (open) activeRows.mapTo(expanded) { it.process }
            render()
        }
    }

    private fun displayRoute(route: String): String =
        route.split(" → ").joinToString(" → ") {
            if (it == "proxy" && profileName.isNotBlank()) profileName else it
        }

    private fun displayProcess(process: String): String {
        if (process.isBlank()) return getString(R.string.connections_unknown_app)
        return processes.getOrPut(process) {
            val pm = requireContext().packageManager
            try { pm.getApplicationLabel(pm.getApplicationInfo(process, 0)).toString() }
            catch (_: PackageManager.NameNotFoundException) { process }
        }
    }

    private fun traffic(upload: Long, download: Long) =
        "↑ ${Formatter.formatShortFileSize(requireContext(), upload)}  ↓ ${Formatter.formatShortFileSize(requireContext(), download)}"

    private data class Child(val id: String, val title: String, val summary: String)
    private data class Line(val id: String, val title: String, val summary: String, val group: String, val children: List<Child>)

    private class ConnectionAdapter(private val toggle: (String) -> Unit, private val menu: (View, String, String?) -> Unit) : ListAdapter<Line, Row>(
        object : DiffUtil.ItemCallback<Line>() {
            override fun areItemsTheSame(oldItem: Line, newItem: Line) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: Line, newItem: Line) = oldItem == newItem
            // The row's own views take the new numbers, so an update does not end a long press.
            override fun getChangePayload(oldItem: Line, newItem: Line) = Unit
        },
    ) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Row(parent.context)
        override fun onBindViewHolder(holder: Row, position: Int) {
            val row = getItem(position)
            holder.title.text = row.title
            holder.summary.text = row.summary
            holder.itemView.setOnClickListener { toggle(row.group) }
            holder.itemView.setOnLongClickListener { menu(it, row.group, null); true }
            holder.bind(row.children, { toggle(row.group) }) { view, id -> menu(view, row.group, id) }
        }
    }

    private class Row(context: Context) : RecyclerView.ViewHolder(LinearLayout(context)) {
        val title = TextView(context)
        val summary = TextView(context)
        private val children = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private fun dp(value: Int) = (value * itemView.resources.displayMetrics.density).toInt()

        /** Each connection is a row of its own to touch: a long press lights and opens it alone, not the whole app. */
        fun bind(items: List<Child>, toggle: () -> Unit, menu: (View, String) -> Unit) {
            val context = itemView.context
            children.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            while (children.childCount > items.size) children.removeViewAt(children.childCount - 1)
            while (children.childCount < items.size) children.addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(7), dp(14), dp(7))
                isClickable = true
                isFocusable = true
                addView(TextView(context).apply {
                    setTextColor(MobilePalette.text); textSize = 14f
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                })
                addView(TextView(context).apply {
                    setTextColor(MobilePalette.muted); textSize = 12f
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                })
                layoutParams = LinearLayout.LayoutParams(-1, -2)
            })
            items.forEachIndexed { index, item ->
                val view = children.getChildAt(index) as LinearLayout
                (view.getChildAt(0) as TextView).text = item.title
                (view.getChildAt(1) as TextView).text = item.summary
                view.setOnClickListener { toggle() }
                view.setOnLongClickListener { menu(it, item.id); true }
            }
        }

        init {
            val row = itemView as LinearLayout
            row.orientation = LinearLayout.VERTICAL
            row.layoutParams = RecyclerView.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(6)) }
            row.background = MobilePalette.rowShape(context)
            row.setPadding(0, dp(9), 0, dp(9))
            title.setPadding(dp(14), 0, dp(14), 0)
            summary.setPadding(dp(14), 0, dp(14), 0)
            children.setPadding(0, dp(5), 0, 0)
            children.showDividers = LinearLayout.SHOW_DIVIDER_BEGINNING or LinearLayout.SHOW_DIVIDER_MIDDLE
            children.dividerDrawable = android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(MobilePalette.muted and 0x33FFFFFF); setSize(0, 1)
            }, dp(14), 0, dp(14), 0)
            title.setTextColor(MobilePalette.text)
            title.textSize = 15f
            title.setTypeface(null, android.graphics.Typeface.BOLD)
            title.maxLines = 1
            title.ellipsize = TextUtils.TruncateAt.END
            summary.setTextColor(MobilePalette.muted)
            summary.textSize = 12f
            summary.maxLines = 2
            summary.ellipsize = TextUtils.TruncateAt.END
            row.addView(title)
            row.addView(summary)
            row.addView(children)
            row.isClickable = true
            row.isFocusable = true
        }
    }
}
