package app.rawline.mobile.bg.test

import app.rawline.mobile.bg.CoreRuntime
import app.rawline.mobile.bg.proto.CoreConfig
import app.rawline.mobile.bg.proto.exitsThroughVpn
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.bg.carrier.CarrierPlan
import app.rawline.mobile.bg.carrier.NativeCarrier
import app.rawline.mobile.bg.carrier.QwdttPing
import app.rawline.core.mobile.Mobile
import app.rawline.core.mobile.TestRequest
import app.rawline.core.mobile.URLTestHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import app.rawline.mobile.outbound.types.Qwdtt

/**
 * URL latency tests (runUrlProbe, TestRunner.cpp:159-232): results stream as the core reports them, then a failed
 * OpenVPN/OpenConnect profile whose tunnel the core reports up is reported again as Connect OK.
 */
internal class UrlTestRunner(session: TestSession) : LatencySweep(session) {

    override suspend fun run(profiles:List<ProxyEntity>) = coroutineScope {
        val (all,regular)=profiles.partition { it.type in NATIVE_TYPES }
        // qWDTT and CSQTT both ask VK for credentials: one budget for the two, so a sweep stays below VK's limits.
        val (vk,native)=all.partition { it.type in listOf("qwdtt","csqtt","mrtt","wdttplus","freeturn") }
        launch {
            // As in Throne and on the desktop: plain outbounds go to the core in batches of one box each, and the core
            // runs test_concurrent of them at once. One box per profile, at most 16 at a time, ignored the setting and
            // made a subscription of a few thousand servers take many minutes. A box that cannot start is split in
            // halves down to the profile at fault (LatencySweep.runBuild).
            super.run(regular)
        }
        launch {
            runIndependentProbes(vk,MAX_PARALLEL_PROBES,{ session.cancelled },{ (it.outbound as? Qwdtt)?.probeSessionKey() },{ (it.outbound as? Qwdtt)?.vkCallKey() }) { profile ->
                // Another MRTT profile of the connected server: its own TURN and handshake, the running tunnel stays.
                val connected=if(profile.type=="mrtt") CarrierPlan.connectedWithOtherSettings(profile.outbound as NativeCarrier) else null
                if(connected!=null) report(listOf(ping(profile,connected)))
                else if(profile.type=="qwdtt") report(listOf(ping(profile))) else runRelay(profile)
            }
        }
        // Each carrier gets its own HTTP probe: one slow start cannot stall a batch,
        // and one unreachable room cannot fail the shared box of its neighbours.
        runIndependentProbes(native,MAX_PARALLEL_PROBES,{ session.cancelled }) { profile ->
            runRelay(profile)
        }
    }

    private val relayTimeoutMs = DataStore.relayTestTimeoutMs.toLong()

    /** A batch is at least as wide as the user's concurrency, so a setting of 300 runs 300 profiles at once. */
    override val batchSize: Int get() = session.options.concurrency.coerceIn(TEST_BATCH_SIZE, MAX_TEST_CONCURRENCY)

    private suspend fun runRelay(profile: ProxyEntity) {
        // Every carrier has its own startup deadline (CarrierPool's, with account and VK negotiation), and measure()
        // applies the relay timeout to the HTTP probe once it reports ready. One 10 s limit over both failed carriers
        // that start in 15-60 s, and every profile queued behind a sibling of the same VK call.
        super.run(listOf(profile))
    }

    override suspend fun measure(probe: TestProbe, batch: List<ProxyEntity>, emit: (ProbeResult) -> Unit) {
        // A single, independent HTTP retry after transient DNS/connection failures.
        // Never repeat account negotiation or turn a successful TCP dial into a latency result.
        if (probe.profileIds.size == 1 && probe.carrierPlans.isEmpty() && batch.none { it.isVpnProfile() }) {
            val first = AtomicReference<ProbeResult?>()
            measureOnce(probe, batch) { first.set(it) }
            val result = first.get() ?: return
            if (!session.cancelled && retryUrlFailure(result.error)) {
                kotlinx.coroutines.delay(250)
                if (!session.cancelled) measureOnce(probe, batch) { first.set(it) }
            }
            if (!session.cancelled) emit(first.get() ?: result)
            return
        }
        measureOnce(probe, batch, emit)
    }

    private suspend fun measureOnce(probe: TestProbe, batch: List<ProxyEntity>, emit: (ProbeResult) -> Unit) {
        val accepting = AtomicBoolean(true)
        val timeout = if (probe.carrierPlans.isNotEmpty()) relayTimeoutMs.toInt() else session.options.timeoutMs
        try {
            awaitScopedUrlProbe(urlProbeBudgetMs(probe.profileIds.size, session.options.concurrency, timeout)) { done ->
                startScoped(probe, batch, { if (accepting.get()) emit(it) }, done)
            }
        } catch (_: ProbeDeadlineExceeded) {
            accepting.set(false)
            Logs.w("HTTP probe deadline exceeded for ${probe.profileIds.size} profiles")
            probe.profileIds.forEach { emit(ProbeResult(it, error = "HTTP test timed out")) }
        } finally {
            accepting.set(false)
        }
    }

    override fun start(probe: TestProbe, batch: List<ProxyEntity>, emit: (ProbeResult) -> Unit, done: () -> Unit) {
        startScoped(probe, batch, emit, done)
    }

    private fun startScoped(probe: TestProbe, batch: List<ProxyEntity>, emit: (ProbeResult) -> Unit, done: () -> Unit): AutoCloseable {
        val request = probe.request().apply {
            url = session.options.url
            // As on the desktop: the configured timeout, and the core gives the unmeasured first request 5 s more for the tunnel.
            timeoutMs = if (probe.carrierPlans.isNotEmpty()) relayTimeoutMs.toInt() else session.options.timeoutMs
            maxConcurrency = session.options.concurrency
        }
        // The probe box closes with the test, so the verdict is asked for up front (TestRunner.cpp:171-176).
        probe.tagsOf(batch.filter { it.isVpnProfile() }.mapTo(HashSet()) { it.id }).forEach(request::addVPNEndpointTag)
        val task = Mobile.startScopedURLTest(null, CoreRuntime.platform, request, Handler(probe::profileOf, emit, done))
        return AutoCloseable { task.cancel() }
    }

    override fun report(results: List<ProbeResult>) = session.reportUrl(results)

    /** qWDTT is measured by its own TURN/DTLS handshake, like the original app and the desktop client. */
    private suspend fun ping(profile: ProxyEntity, connected: CarrierPlan? = null): ProbeResult {
        if (session.cancelled) return ProbeResult(profile.id, error = ERROR_ABORTED, measured = false)
        // Detached so that a ping stuck in a blocking call cannot hold its probe slot past the deadline.
        // VK authorization is preparation with its own budget, as on the desktop (qwdttPingAuthBudget); the relay
        // timeout bounds the measured TURN/DTLS handshake. Under one 10 s limit a slow VK sign-in failed the server.
        val attempt = PING_SCOPE.async { QwdttPing.measure(profile.id, profile.outbound as NativeCarrier, QWDTT_PING_AUTH_BUDGET_MS, relayTimeoutMs, connected) }
        val outcome = try {
            withTimeoutOrNull(QWDTT_PING_AUTH_BUDGET_MS + relayTimeoutMs + 2_000) { attempt.await() } ?: run {
                attempt.cancel()
                QwdttPing.Outcome(0, "Relay test timed out")
            }
        } catch (e: CancellationException) {
            attempt.cancel()
            throw e
        } catch (e: Exception) {
            QwdttPing.Outcome(0, e.readableMessage)
        }
        return if (outcome.error.isEmpty()) ProbeResult(profile.id, latency = outcome.latency)
        // The handshake a restart killed says nothing about the server.
        else if (session.cancelled) ProbeResult(profile.id, error = ERROR_ABORTED, measured = false)
        else ProbeResult(profile.id, error = outcome.error)
    }

    /** BuildTestConfig marks it SetLatency(-1): a failed test with the generator's reason. */
    override fun invalid(profileId: Long, reason: String) = ProbeResult(profileId, error = reason)

    /** url_test_current (mainwindow_view.cpp:405-433): the running instance's `proxy` exit, shown and never stored. */
    suspend fun runCurrent(running: CoreRuntime.RunningCore?) {
        if (running == null) {
            session.reportCurrentUrl(ProbeResult(0L, error = ERROR_NOT_RUNNING))
            return
        }
        val currentType=ProfileManager.getProfile(running.profileId)?.type
        val nativeCurrent=currentType in NATIVE_TYPES
        val request = TestRequest().apply {
            testCurrent = true
            url = session.options.url
            timeoutMs = if (nativeCurrent) relayTimeoutMs.toInt() else session.options.timeoutMs
            maxConcurrency = 1
            if (exitsThroughVpn(ProfileManager.getProfile(running.profileId))) addVPNEndpointTag(CoreConfig.TAG_PROXY)
        }
        // The last emitted result wins: the verdict comes after the failure it replaces.
        val result = AtomicReference(ProbeResult(running.profileId, error = ERROR_NO_RESULT))
        try {
            suspend fun measureCurrent() = TestTags.holding(listOf(TestTags.CURRENT)) {
                // Match the desktop native-current path: warm one HTTP connection,
                // then report the second request. Neither request reauthorizes VK.
                if (nativeCurrent) {
                    awaitScopedUrlProbe(urlProbeBudgetMs(1, 1, request.timeoutMs)) { done ->
                        val task = Mobile.startScopedURLTest(running.instance,CoreRuntime.platform,request,
                            Handler({ running.profileId },result::set,done))
                        AutoCloseable { task.cancel() }
                    }
                    if(result.get().error.isNotEmpty()) return@holding
                }
                awaitScopedUrlProbe(urlProbeBudgetMs(1, 1, request.timeoutMs)) { done ->
                    val task = Mobile.startScopedURLTest(
                        running.instance, CoreRuntime.platform, request,
                        Handler({ running.profileId }, result::set, done),
                    )
                    AutoCloseable { task.cancel() }
                }
            }
            if (nativeCurrent && currentType!="mrtt") {
                val completed = withTimeoutOrNull(relayTimeoutMs) { measureCurrent(); true }
                if (completed == null) result.set(ProbeResult(running.profileId, error = "Relay test timed out"))
            } else measureCurrent()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result.set(ProbeResult(running.profileId, error = e.readableMessage))
        }
        session.reportCurrentUrl(result.get())
    }

    /**
     * Emits every result; once they are in, a failed (not aborted) VPN profile whose tunnel is up is emitted again with
     * the verdict (applyUrlResult's vpnConnected, TestRunner.cpp:127-142).
     */
    private class Handler(
        private val profileOf: (String?) -> Long?,
        private val emit: (ProbeResult) -> Unit,
        private val done: () -> Unit,
    ) : URLTestHandler {
        // Results may land on another Go thread than the verdicts.
        private val failures = ConcurrentHashMap<String, ProbeResult>()

        override fun onResult(tag: String?, latencyMs: Int, error: String?) = guarded {
            val id = profileOf(tag) ?: return@guarded
            val result = ProbeResult(id, latency = latencyMs, error = error.orEmpty())
            if (tag != null && result.error.isNotEmpty() && !ProxyEntity.isTestAborted(result.error)) {
                failures[tag] = result
            }
            emit(result)
        }

        override fun onVPNStatus(tag: String?, connected: Boolean, state: String?, err: String?) = guarded {
            val failure = failures.remove(tag.orEmpty()) ?: return@guarded
            if (connected) {
                emit(ProbeResult(failure.profileId, failure.latency, error = failure.error, connectOnly = true))
            }
        }

        override fun onDone() = guarded(done)
    }

    companion object {
        /** The core's errInstanceNotRunning text. */
        const val ERROR_NOT_RUNNING = "instance is not running"

        /** Profiles backed by a native client process instead of a sing-box outbound. */
        val NATIVE_TYPES = listOf("qwdtt","csqtt","mrtt","wdttplus","freeturn","openflux","openfluxkey","olcrtc","dnstt","vaydns","slipstream","masterdns","cottendns","soar","s3bypass","aivpn","sstp")

        private val PING_SCOPE = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

        /** desktop qwdttPingAuthBudget: VK hashes and the helper's sign-in, before the handshake is timed. */
        private const val QWDTT_PING_AUTH_BUDGET_MS = 90_000L
    }
}
