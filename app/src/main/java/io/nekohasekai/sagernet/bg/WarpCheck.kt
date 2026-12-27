package app.rawline.mobile.bg

import app.rawline.mobile.bg.carrier.CarrierPool
import app.rawline.mobile.bg.proto.CoreConfig
import app.rawline.mobile.bg.proto.applyTo
import app.rawline.mobile.bg.scan.ScanBinding
import app.rawline.mobile.bg.test.TestTags
import app.rawline.mobile.bg.test.withPreparedTransports
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.RouteManager
import app.rawline.mobile.database.SagerDatabase
import app.rawline.mobile.database.SettingsMapper
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.outbound.Outbound
import app.rawline.mobile.outbound.OutboundFactory
import app.rawline.mobile.outbound.config.ConfigGenerator
import app.rawline.mobile.outbound.config.GeneratedConfig
import app.rawline.mobile.outbound.config.PortLease
import app.rawline.mobile.outbound.config.ProfileProvider
import app.rawline.mobile.outbound.config.TestCandidate
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.mobile.outbound.json.jsonObjectOf
import app.rawline.mobile.outbound.types.Chain
import app.rawline.mobile.scan.EndpointSources
import app.rawline.core.mobile.TestRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The desktop's CheckWarp in :bg: opens a page through a WARP that is not saved yet, directly or behind a server. */
object WarpCheck {

    // Every check has ids of its own: the tags come from them, and the core's result buffers are process-wide.
    private val nextId = AtomicLong(-3_000_000L)

    /** Blocks the binder thread. Returns {"latency","node","error","unsupported"}; no "error" and not "unsupported" means it connected. */
    fun check(type: String, json: String, serverId: Long, checkId: String): String = try {
        run(type, json, serverId, checkId.ifEmpty { UUID.randomUUID().toString() })
    } catch (e: Throwable) {
        Logs.w(e)
        failed(e.readableMessage)
    }

    // The checks that run; a server's transport may start for a while before the core is asked.
    private val jobs = ConcurrentHashMap<String, Job>()

    fun stop(checkId: String) {
        if (checkId.isEmpty()) return
        // The core refuses a stopped session for good, so a check that is still preparing ends too.
        ScanBinding.stop(session(checkId))
        cancel(checkId)
    }

    /** Ends what [prepared] runs under [jobId]. */
    fun cancel(jobId: String) { jobs[jobId]?.cancel() }

    private fun session(checkId: String) = "warp-check-$checkId"

    private fun failed(error: String) = jsonObjectOf("error" to error.ifBlank { "no answer" }).toCompact()

    private fun run(type: String, json: String, serverId: Long, checkId: String): String {
        val warp = OutboundFactory.newByType(type)
        if (warp.invalid || !warp.parseFromJson(JsonInput.parseObject(json))) return failed("The WARP profile could not be built")
        val warpId = nextId.getAndDecrement()
        val overrides = hashMapOf<Long, Outbound>(warpId to warp)
        var testId = warpId
        if (serverId > 0) {
            val server = SagerDatabase.proxyDao.getById(serverId)?.outbound ?: return failed("The profile no longer exists")
            if (!testable(server))
                return jsonObjectOf("unsupported" to true).toCompact()
            testId = nextId.getAndDecrement()
            overrides[testId] = Chain().apply { list = arrayListOf(serverId, warpId) }
        }
        return prepared(testId, overrides, checkId) { build, request ->
            request.url = DataStore.testUrl
            request.maxConcurrency = 1
            request.timeoutMs = DataStore.urlTestTimeoutMs.coerceAtLeast(8000)
            request.traceColo = true
            val result = ScanBinding.urlTest(session(checkId), request, build.outboundTags.map { "WARP" }, warmLatency = false)
                .firstOrNull() ?: return@prepared failed("")
            jsonObjectOf(
                "latency" to result.latencyMs,
                "node" to result.colo.takeIf { colo -> colo.length == 3 && colo.all { it in 'A'..'Z' } }.orEmpty(),
                "error" to result.error,
            ).toCompact()
        }
    }

    // One in a program of its own cannot be tried in advance.
    private fun testable(server: Outbound) =
        !server.isExtraCore() && !server.isXrayFullConfig() && server.type != "chain" && server.type != "autoselector"

    /** Runs [block] with the test config of the saved server; [cancel] of [jobId] ends it. */
    fun <T> throughServer(serverId: Long, jobId: String, block: (TestRequest) -> T): T {
        val server = SagerDatabase.proxyDao.getById(serverId)?.outbound ?: error("The profile no longer exists")
        check(!server.isExtraCore()) { "The server runs in a program of its own and is not connected" }
        return prepared(serverId, emptyMap(), jobId) { _, request -> block(request) }
    }

    /** Builds the test config of [testId] and runs [block] while its ports, tags and transports are held. */
    private fun <T> prepared(testId: Long, overrides: Map<Long, Outbound>, jobId: String, block: suspend (GeneratedConfig, TestRequest) -> T): T {
        val profiles = ProfileProvider { id ->
            overrides[id] ?: if (id > 0) SagerDatabase.proxyDao.getById(id)?.let { EndpointSources.apply(it) } else null
        }
        val dns = RouteManager.customDns(RouteManager.resolveRouteId(-1L))
        // The bridge ports stay leased until the test is over.
        return PortLease().use { ports ->
            val build = EndpointSources.scope {
                ConfigGenerator(profiles, SettingsMapper.generatorSettings(dns), SettingsMapper.buildContext(dns))
                    .buildTest(listOf(TestCandidate(testId)), ports)
            }
            if (!build.ok || build.outboundTags.isEmpty())
                error(build.error.orEmpty().ifEmpty { build.skipped.values.firstOrNull().orEmpty() }.ifEmpty { "no answer" })
            val request = TestRequest()
            CoreConfig.from(build).applyTo(request)
            request.useDefaultOutbound = false
            runBlocking {
                jobs[jobId] = coroutineContext.job
                try { TestTags.holding(build.outboundTags) {
                    withPreparedTransports(build.carrierPlans, { plan -> CarrierPool.acquire(plan, interactive = true) }) { block(build, request) }
                } } finally { jobs.remove(jobId) }
            }
        }
    }
}
