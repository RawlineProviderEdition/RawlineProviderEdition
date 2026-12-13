package app.rawline.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test

class FreeTurnRetryTest {
    private fun failure(line: String) = IllegalStateException(NativeSessionPolicy.startupFailure(line))

    @Test fun retryUsesTheNativeCodeOnly() {
        val error = failure("FATAL_FREETURN: VK_SESSION_EXPIRED")
        assertEquals("VK_SESSION_EXPIRED", error.message)
        assertTrue(FreeTurnRetry.isExpired(error))
        for (text in listOf("FreeTurn: сессия VK истекла", "FreeTurn: Your VK session has expired")) {
            val localized = IllegalStateException(text, error)
            assertFalse(FreeTurnRetry.isExpired(localized))
            assertSame(localized, runCatching { FreeTurnRetry("account").retry(localized) { it } }.exceptionOrNull())
        }
    }

    @Test fun onlyRetryTheSelectedSlotOnce() {
        for (slot in listOf("account", "account-3")) {
            val retry = FreeTurnRetry(slot)
            val error = failure("FATAL_FREETURN: VK_SESSION_EXPIRED")
            assertEquals(slot, retry.retry(error) { it })
            assertSame(error, runCatching { retry.retry(error) { fail("second retry"); it } }.exceptionOrNull())
        }
    }

    @Test fun ignoreUnrelatedFailuresAndDirectMode() {
        for ((slot, line) in listOf(null to "FATAL_FREETURN: VK_SESSION_EXPIRED",
            "account" to "FATAL_FREETURN: no streams alive", "account" to "VK_SESSION_EXPIRED",
            "account" to "FATAL_FREETURN: VK_SESSION_REQUIRED")) {
            val error = failure(line)
            assertSame(error, runCatching { FreeTurnRetry(slot).retry(error) { it } }.exceptionOrNull())
        }
    }

    @Test fun neverReuseTheRejectedToken() {
        assertEquals("new", FreeTurnRetry.replacement("old", { "new" }, { error("unexpected fallback") }))
        assertEquals("new", FreeTurnRetry.replacement("old", { "old" }, { "new" }))
        assertNull(FreeTurnRetry.replacement("old", { "old" }, { "old" }))
        assertNull(FreeTurnRetry.replacement("old", { null }, { null }))
    }
}
