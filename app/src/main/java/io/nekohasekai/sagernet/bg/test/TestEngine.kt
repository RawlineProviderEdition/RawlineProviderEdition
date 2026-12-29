package app.rawline.mobile.bg.test

import app.rawline.mobile.database.ProxyEntity
import app.rawline.mobile.aidl.ITestSessionCallback
import app.rawline.core.mobile.Mobile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicInteger

/**
 * The :bg test engine behind ICoreService.startTest (the desktop TestRunner): one session at a time under a lock held
 * for the whole sweep; interactive sessions are refused while it is held, [queueUrlTests] waits for it.
 */
object TestEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = Mutex()
    private val sessionIds = AtomicInteger()

    @Volatile
    private var current: TestSession? = null

    @Volatile
    private var exclusive: Job? = null

    internal fun startExclusive(finished: () -> Unit, block: suspend () -> Unit): Boolean {
        if (!session.tryLock()) return false
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        exclusive = job
        job.invokeOnCompletion {
            exclusive = null
            session.unlock()
            finished()
        }
        job.start()
        return true
    }

    fun stopExclusive() {
        val job = exclusive ?: return
        Mobile.stopTests()
        job.cancel()
    }

    /** Starts a session and returns its id, or -1 while another session runs. */
    fun start(spec: TestSpec, callback: ITestSessionCallback): Int {
        if (!session.tryLock()) return -1
        val test = TestSession(sessionIds.incrementAndGet(), spec, callback)
        var entered = false
        val job = scope.launch(start = CoroutineStart.LAZY) {
            entered = true
            test.run()
        }
        test.job = job
        // Cancellation can prevent the coroutine body from starting. The completion
        // handler releases the session even then, so a queued selector can still run.
        job.invokeOnCompletion {
            finish(test)
            if (!entered) runCatching { callback.onDone(test.id, true) }
        }
        current = test
        job.start()
        return test.id
    }

    /** TestRunner::stop: the core aborts what runs, the session starts nothing new and ends with onDone(cancelled). */
    fun stop() {
        val test = current
        if (test != null) stop(test)
        else if (exclusive != null) stopExclusive()
        else Mobile.stopTests()
    }

    /** profile_stop (mainwindow_profile_lifecycle.cpp:419-423): a test of the running box ends with the box. */
    fun onRunningClosed() {
        current?.takeIf { it.spec.testCurrent }?.let { stop(it) }
    }

    private fun stop(test: TestSession) {
        test.stop()
        test.job?.cancel()
    }

    /** A VPN start takes priority, but never reuses a transport before its probe has released it. */
    suspend fun stopAndJoin() {
        val test = current
        if (test == null) {
            val job = exclusive ?: return
            Mobile.stopTests()
            job.cancel()
            job.join()
            return
        }
        stop(test)
        test.job?.join()
    }

    /** The running session id, 0 when idle. */
    fun runningSession(): Int = current?.id ?: 0

    /**
     * Waits for a running session to finish, then URL-tests [ids] and persists the results (desktop queueUrlTests);
     * cancelling the caller stops the tests. [onResult] gets each stored result on a test thread, a profile possibly
     * twice (a failure, then its Connect OK verdict).
     */
    suspend fun queueUrlTests(ids: List<Long>, onResult: ((ProxyEntity) -> Unit)? = null) =
        queue(TestSpec.KIND_URL, ids, onResult)

    /** Waits for a running session to finish, then IP-tests [ids] and stores the results; cancelling the caller stops the tests. */
    suspend fun queueIpTests(ids: List<Long>) = queue(TestSpec.KIND_IP, ids, null)

    private suspend fun queue(kind: Int, ids: List<Long>, onResult: ((ProxyEntity) -> Unit)?) {
        if (ids.isEmpty()) return
        session.lock()
        val test = TestSession(sessionIds.incrementAndGet(), TestSpec(kind, ids.toLongArray()), null, onResult)
        try {
            coroutineScope {
                // Publish the session only once stopAndJoin can cancel its worker.
                val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) { test.run() }
                test.job = job
                current = test
                job.join()
            }
        } finally {
            finish(test)
        }
    }

    private fun finish(test: TestSession) {
        if (current === test) current = null
        session.unlock()
    }
}
