package app.rawline.mobile.bg.test

import org.junit.Assert.*
import org.junit.Test

class UrlRetryTest {
    @Test fun onlyTransientFailuresAreRetried() {
        assertTrue(retryUrlFailure("Get url: context deadline exceeded"))
        assertTrue(retryUrlFailure("Get url: EOF"))
        assertFalse(retryUrlFailure("context canceled"))
        assertFalse(retryUrlFailure("invalid certificate"))
        assertFalse(retryUrlFailure(""))
    }
}
