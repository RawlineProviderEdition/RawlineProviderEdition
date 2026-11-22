package app.rawline.mobile.update

import org.junit.Assert.*
import org.junit.Test

class SemverTagTest {
    @Test fun onlyRawlineTagsAreReleases() {
        assertNull(Semver.ofTag("v3.3.0"))
        assertNull(Semver.ofTag("v1.0.0"))
        val first = Semver.ofTag("rawline-1.0.0")!!
        assertTrue(Semver.compare(Semver.ofTag("rawline-1.0.1")!!, first) > 0)
        assertTrue(Semver.compare(Semver.ofTag("rawline-1.1.0-beta.1")!!, first) > 0)
        val providerTag = Semver.ofTag("provider-v1.1.6-03bdb6c")!!
        assertEquals(0, Semver.compare(providerTag, Semver.parse("1.1.6")!!))
        assertTrue(Semver.compare(Semver.ofTag("provider-v1.1.7-abcdef1")!!, providerTag) > 0)
    }
}
