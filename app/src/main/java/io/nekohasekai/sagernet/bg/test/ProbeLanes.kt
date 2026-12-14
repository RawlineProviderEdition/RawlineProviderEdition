package app.rawline.mobile.bg.test

import android.app.ActivityManager
import app.rawline.mobile.ktx.app
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Probes of one plain outbound at once: a box without Xray, a full config or a carrier costs a few MB in this
 * process, and three at a time made a subscription with dead servers take minutes where other clients take seconds.
 */
internal const val LIGHT_PARALLEL_PROBES = 16
private const val LOW_RAM_LIGHT_PROBES = 6

internal fun lightParallelProbes(): Int =
    if (runCatching { app.getSystemService(ActivityManager::class.java).isLowRamDevice }.getOrDefault(false)) LOW_RAM_LIGHT_PROBES
    else LIGHT_PARALLEL_PROBES

/** Native authorization can wait for captcha without taking ordinary HTTP probe slots. */
internal class ProbeLanes(concurrency: Int, lightConcurrency: Int = concurrency) {
    private val regular = Semaphore(concurrency)
    private val native = Semaphore(concurrency)
    private val light = Semaphore(lightConcurrency.coerceAtLeast(1))

    suspend fun <T> run(hasCarrier: Boolean, light: Boolean = false, block: suspend () -> T): T =
        (if (hasCarrier) native else if (light) this.light else regular).withPermit { block() }
}
