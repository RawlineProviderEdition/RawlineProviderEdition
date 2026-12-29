package app.rawline.mobile.bg.test

import app.rawline.mobile.R
import app.rawline.mobile.bg.CoreRuntime
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.ServiceTestHandler

/**
 * Service availability checks (runServiceChecks / runServiceProbe, TestRunner.cpp:387-455, 661-758): batches of
 * [SERVICE_BATCH_SIZE] through the core's embedded definitions; each result is stored as the desktop's
 * `profiles.service_checks` document. A compound test checks only the services of [only].
 */
internal class ServiceTestRunner(
    session: TestSession,
    private val only: List<String>? = null,
) : LatencySweep(session) {

    override val batchSize: Int get() = SERVICE_BATCH_SIZE

    /** The definitions' categories in their order (ServiceChecks::Prepare), read once per session. */
    @Volatile
    private var categories: List<Category> = emptyList()

    @Volatile
    private var checkIds: List<String> = emptyList()

    /** The ids of the checks it ran, empty when none could run. */
    suspend fun runChecks(profiles: List<ProxyEntity>): List<String> {
        if (profiles.size > TestSpec.SERVICE_MAX_PROFILES) {
            val reason = "A service check can test up to ${TestSpec.SERVICE_MAX_PROFILES} profiles at a time"
            Logs.w(reason)
            report(profiles.map { ProbeResult(it.id, error = reason, measured = false) })
            return emptyList()
        }
        val catalog = try {
            parseCatalog(Mobile.parseServiceChecks(""))
        } catch (e: Exception) {
            Logs.w("Service check failed: ${e.readableMessage}")
            report(profiles.map { ProbeResult(it.id, error = e.readableMessage, measured = false) })
            return emptyList()
        }
        categories = catalog.categories
        val chosen = only
        checkIds = catalog.checks.map { it.id }.filter { chosen == null || it in chosen }
        // The core runs every check when it is given none.
        if (checkIds.isEmpty()) {
            val reason = app.getString(R.string.compound_test_services_unlisted)
            Logs.w(reason)
            report(profiles.map { ProbeResult(it.id, error = reason, measured = false) })
            return emptyList()
        }
        run(profiles)
        return checkIds
    }

    override fun start(probe: TestProbe, batch: List<ProxyEntity>, emit: (ProbeResult) -> Unit, done: () -> Unit) {
        val request = probe.request().apply {
            timeoutMs = SERVICE_REQUEST_TIMEOUT_MS
            maxConcurrency = SERVICE_CONCURRENCY
            if (only != null) for (id in checkIds) addServiceCheck(id)
        }
        val known = categories
        Mobile.startServiceTest(CoreRuntime.platform, request, object : ServiceTestHandler {
            override fun onResult(tag: String?, resultJSON: String?, err: String?) = guarded {
                val id = probe.profileOf(tag) ?: return@guarded
                val error = err.orEmpty()
                // An aborted check says nothing about the profile, so its previous one stays.
                val document = if (ProxyEntity.isTestAborted(error)) {
                    ""
                } else {
                    resultDocument(resultJSON.orEmpty(), error, known, System.currentTimeMillis() / 1000)
                }
                emit(ProbeResult(id, error = error, service = document))
            }

            override fun onDone() = guarded(done)
        })
    }

    override fun report(results: List<ProbeResult>) = session.reportService(results)

    /** Nothing is stored for a candidate the generator rejected: it was never checked. */
    override fun invalid(profileId: Long, reason: String) = ProbeResult(profileId, error = reason, measured = false)

    class Category(val id: String, val name: String, val icon: String)

    class Check(val id: String, val name: String, val category: String)

    class Catalog(val categories: List<Category>, val checks: List<Check>)

    companion object {
        /** kTestRunnerServiceBatchSize / Concurrency / RequestTimeoutMs (TestRunner.cpp:88-90). */
        const val SERVICE_BATCH_SIZE = 25
        const val SERVICE_CONCURRENCY = 4
        const val SERVICE_REQUEST_TIMEOUT_MS = 10_000

        /** ParseServiceChecks' description of the core's definitions, "" when it fails. */
        fun describe(): String = try {
            Mobile.parseServiceChecks("").orEmpty()
        } catch (e: Exception) {
            Logs.w(e)
            ""
        }

        fun parseCatalog(description: String): Catalog = Catalog(
            parseCategories(description),
            JsonInput.parseObject(description).array("checks").mapNotNull { value ->
                (value as? JsonObject)?.let { Check(it.string("id"), it.string("name"), it.string("category")) }
            }.distinctBy { it.id },
        )

        /**
         * ServiceChecks::Reaches: the stored [document] is a check from [since] on (epoch seconds) that ran, and found
         * every one of [ids] available or partial.
         */
        fun reaches(document: String, ids: Collection<String>, since: Long): Boolean {
            val root = JsonInput.parseObjectOrNull(document) ?: return false
            if (root.integer("at") < since || root.string("error").isNotEmpty()) return false
            val reached = root.array("checks").mapNotNull { it as? JsonObject }
                .filter { it.string("status") == "available" || it.string("status") == "partial" }
                .mapTo(HashSet()) { it.string("id") }
            return ids.all { it in reached }
        }

        /** The categories of a ParseServiceChecks description ({version, revision, categories, checks}). */
        fun parseCategories(description: String): List<Category> =
            JsonInput.parseObject(description).array("categories").mapNotNull { value ->
                (value as? JsonObject)?.let { Category(it.string("id"), it.string("name"), it.string("icon")) }
            }

        /**
         * ServiceChecks::ResultJson (ServiceChecks.cpp:155-206): the core's {checks, ip_info} under the desktop's column
         * keys, with the definition categories the checks use in definition order, then any they name that the
         * definitions do not list.
         */
        fun resultDocument(resultJson: String, error: String, categories: List<Category>, checkedAt: Long): String {
            val root = jsonObjectOf("at" to checkedAt, "error" to error)
            if (error.isNotEmpty()) return root.toCompact()
            val result = JsonInput.parseObject(resultJson)
            val checks = JsonArray()
            val used = LinkedHashSet<String>()
            for (value in result.array("checks")) {
                val check = value as? JsonObject ?: continue
                val category = check.string("category")
                used.add(category)
                checks.add(
                    jsonObjectOf(
                        "id" to check.string("id"),
                        "name" to check.string("name"),
                        "cat" to category,
                        "status" to check.string("status"),
                        "region" to check.string("region"),
                        "note" to check.string("note"),
                    )
                )
            }
            val cats = JsonArray()
            for (category in categories) {
                if (!used.remove(category.id)) continue
                cats.add(jsonObjectOf("id" to category.id, "name" to category.name, "icon" to category.icon))
            }
            for (id in used) cats.add(jsonObjectOf("id" to id, "name" to id, "icon" to ""))
            val ip = JsonArray()
            for (value in result.array("ip_info")) {
                val info = value as? JsonObject ?: continue
                val flags = JsonArray()
                for (flag in info.array("flags").strings()) flags.add(flag)
                ip.add(
                    jsonObjectOf(
                        "provider" to info.string("provider"),
                        "ip" to info.string("ip"),
                        "cc" to info.string("country_code"),
                        "asn" to info.string("asn"),
                        "org" to info.string("org"),
                        "type" to info.string("type"),
                        "risk" to info.int("risk_score"),
                        "flags" to flags,
                        "error" to info.string("error"),
                    )
                )
            }
            root["cats"] = cats
            root["checks"] = checks
            root["ip"] = ip
            return root.toCompact()
        }
    }
}
