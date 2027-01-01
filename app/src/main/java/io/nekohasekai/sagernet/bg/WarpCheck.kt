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
        jobs[checkId]?.cancel()
    }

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
            if (server.isExtraCore() || server.isXrayFullConfig() || server.type == "chain" || server.type == "autoselector")
                return jsonObjectOf("unsupported" to true).toCompact()
            testId = nextId.getAndDecrement()
            overrides[testId] = Chain().apply { list = arrayListOf(serverId, warpId) }
        }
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
                return@use failed(build.error.orEmpty().ifEmpty { build.skipped.values.firstOrNull().orEmpty() })
            val request = TestRequest()
            CoreConfig.from(build).applyTo(request)
            request.useDefaultOutbound = false
            request.url = DataStore.testUrl
            request.maxConcurrency = 1
            request.timeoutMs = DataStore.urlTestTimeoutMs.coerceAtLeast(8000)
            request.traceColo = true
            val result = runBlocking {
                jobs[checkId] = coroutineContext.job
                try { TestTags.holding(build.outboundTags) {
                    withPreparedTransports(build.carrierPlans, { plan -> CarrierPool.acquire(plan, interactive = true) }) {
                        ScanBinding.urlTest(session(checkId), request, build.outboundTags.map { "WARP" }, warmLatency = false)
                    }
                } } finally { jobs.remove(checkId) }
            }.firstOrNull() ?: return@use failed("")
            jsonObjectOf(
                "latency" to result.latencyMs,
                "node" to result.colo.takeIf { colo -> colo.length == 3 && colo.all { it in 'A'..'Z' } }.orEmpty(),
                "error" to result.error,
            ).toCompact()
        }
    }
}
