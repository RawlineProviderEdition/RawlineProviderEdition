package app.rawline.mobile.bg

import app.rawline.mobile.outbound.config.AppPackageMatcher

/** Native probe subprocesses cannot protect their sockets; exclude the app UID from every TUN. */
internal object TunApplicationPolicy {
    data class Packages(val included: List<String>, val excluded: List<String>)
    fun resolve(
        app: String,
        included: List<String>,
        excluded: List<String>,
        installedPackages: Collection<String> = emptyList(),
    ): Packages {
        if (included.isEmpty()) {
            val expandedExcluded = AppPackageMatcher.expand(excluded, installedPackages)
            return Packages(emptyList(), (expandedExcluded + app).distinct())
        }
        val expandedIncluded = AppPackageMatcher.expand(included, installedPackages)
        val effective = expandedIncluded.filter { it != app }.distinct()
        require(effective.isNotEmpty()) { "Select at least one application other than Rawline" }
        return Packages(effective, emptyList())
    }
}
