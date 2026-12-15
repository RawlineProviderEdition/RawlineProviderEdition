package app.rawline.mobile.bg.carrier

internal class FreeTurnRetry(private val slot: String?) {
    companion object {
        fun replacement(rejected: String, web: () -> String?, http: () -> String?): String? =
            VkRelayOAuth.obtainToken("", 0L, System.currentTimeMillis(),
                { web()?.takeUnless { it == rejected } },
                { http()?.takeUnless { it == rejected } },
                { null })

        const val EXPIRED = "VK_SESSION_EXPIRED"

        fun isExpired(error: Throwable) =
            error.javaClass == IllegalStateException::class.java && error.message == EXPIRED
    }

    private var attempted = false

    inline fun retry(error: IllegalStateException, refresh: (String) -> String): String {
        if (slot == null || attempted || !isExpired(error)) throw error
        attempted = true
        return refresh(slot)
    }
}
