package app.rawline.mobile.outbound.config

/**
 * Package-name matcher and expander for Per-App Proxy (split tunneling) lists.
 *
 * Supports exact Android package names (e.g. `ru.sberbankmobile`) and prefix wildcard patterns ending in `.*`
 * (e.g. `ru.*`, `com.yandex.*`). Wildcards are stored raw and expanded dynamically against currently installed
 * packages at VPN build time.
 */
object AppPackageMatcher {

    private val EXACT_PACKAGE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val WILDCARD_PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*\\.\\*$")

    @JvmStatic
    fun isExactPackage(entry: String): Boolean = EXACT_PACKAGE.matches(entry.trim())

    @JvmStatic
    fun isWildcard(entry: String): Boolean {
        val trimmed = entry.trim()
        return trimmed.endsWith(".*") && WILDCARD_PATTERN.matches(trimmed)
    }

    @JvmStatic
    fun isValidEntry(entry: String): Boolean {
        val trimmed = entry.trim()
        return EXACT_PACKAGE.matches(trimmed) || (trimmed.endsWith(".*") && WILDCARD_PATTERN.matches(trimmed))
    }

    /**
     * Matches [packageName] against a single exact name or `prefix.*` wildcard [pattern].
     * For example, `ru.*` matches `ru.sberbankmobile` and `ru.ozon.app.android`, but not `rust.app` or `com.ru.app`.
     */
    @JvmStatic
    fun matches(packageName: String, pattern: String): Boolean {
        val pkg = packageName.trim()
        val pat = pattern.trim()
        if (pkg.isEmpty() || pat.isEmpty()) return false
        return if (pat.endsWith(".*") && WILDCARD_PATTERN.matches(pat)) {
            val prefix = pat.removeSuffix("*")
            pkg.startsWith(prefix) && pkg.length > prefix.length
        } else {
            pkg == pat
        }
    }

    @JvmStatic
    fun matchesAny(packageName: String, patterns: Collection<String>): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || patterns.isEmpty()) return false
        if (pkg in patterns) return true
        return patterns.any { matches(pkg, it) }
    }

    /**
     * Pre-indexed matcher for repeated lookups against a fixed pattern set:
     * exact package names resolve in O(1) via HashSet and valid `prefix.*` wildcards
     * resolve via plain prefix checks with zero regex evaluation per lookup.
     */
    class Compiled internal constructor(
        private val exact: Set<String>,
        private val wildcardPrefixes: List<String>,
    ) {
        fun matches(packageName: String): Boolean {
            val pkg = packageName.trim()
            if (pkg.isEmpty()) return false
            if (pkg in exact) return true
            for (prefix in wildcardPrefixes) {
                if (pkg.startsWith(prefix) && pkg.length > prefix.length) return true
            }
            return false
        }
    }

    @JvmStatic
    fun compile(patterns: Iterable<String>): Compiled {
        val exact = HashSet<String>()
        val wildcards = LinkedHashSet<String>()
        for (raw in patterns) {
            val pat = raw.trim()
            if (pat.isEmpty()) continue
            if (pat.endsWith(".*") && WILDCARD_PATTERN.matches(pat)) {
                wildcards.add(pat.removeSuffix("*"))
            } else {
                exact.add(pat)
            }
        }
        return Compiled(exact, if (wildcards.isEmpty()) emptyList() else wildcards.toList())
    }

    /**
     * Resolves a stored list of exact names and `.*` wildcards against [installedPackages]:
     * - Wildcard entries expand to every currently installed package matching their prefix (sorted deterministically).
     * - Exact entries are passed through as-is (uninstalled exact packages are safely ignored by `VpnService.Builder`).
     * - The resulting package list is deduplicated while preserving insertion order.
     */
    @JvmStatic
    fun expand(patterns: Iterable<String>, installedPackages: Collection<String>): List<String> {
        val result = LinkedHashSet<String>()
        val sortedInstalled by lazy { installedPackages.asSequence().filter { it.isNotBlank() }.sorted().toList() }
        for (raw in patterns) {
            val entry = raw.trim()
            if (entry.isEmpty()) continue
            if (isWildcard(entry)) {
                val prefix = entry.removeSuffix("*")
                for (pkg in sortedInstalled) {
                    if (pkg.startsWith(prefix) && pkg.length > prefix.length) {
                        result.add(pkg)
                    }
                }
            } else {
                result.add(entry)
            }
        }
        return result.toList()
    }
}
