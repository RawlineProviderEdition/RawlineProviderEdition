package moe.matsuri.nb4a.utils

import android.content.Context
import android.os.Build
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.Key
import app.rawline.mobile.SagerNet
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.GroupRepo
import app.rawline.mobile.database.ProfileManager
import app.rawline.mobile.database.SettingsRegistry
import app.rawline.mobile.policy.SubscriptionAccessPolicy
import app.rawline.mobile.update.UpdateChecker
import java.io.File
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * "Share logs" / "Save logs…" and the crash report: one text file with an allowlisted header (after the desktop's
 * diagnostics client.json), core.log, the previous service session and the app's logcat, optionally redacted.
 */
object LogExport {

    private const val LOGCAT_LINES = 2000
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L

    // Non-secret settings only; values such as DNS URLs, inbound credentials or API secrets never leave the device.
    private val SETTINGS = listOf(
        SettingsRegistry.VPN_MTU, SettingsRegistry.VPN_IPV6,
        SettingsRegistry.ENABLE_TUN_ROUTING, SettingsRegistry.DISABLE_PRIVATE_RANGE_BYPASS,
        SettingsRegistry.DOMAIN_STRATEGY, SettingsRegistry.OUTBOUND_DOMAIN_STRATEGY, SettingsRegistry.FAKEDNS,
        SettingsRegistry.ENABLE_DNS_ROUTING, SettingsRegistry.USE_DNS_OBJECT, SettingsRegistry.ENABLE_STATS,
        SettingsRegistry.LOG_LEVEL, SettingsRegistry.XRAY_LOG_LEVEL, SettingsRegistry.MUX_DEFAULT_ON,
        SettingsRegistry.XRAY_MUX_DEFAULT_ON, SettingsRegistry.FRAGMENT_DEFAULT_ON,
        SettingsRegistry.FRAGMENT_IMPLEMENTATION, SettingsRegistry.TLS_TRICKS_DEFAULT_ON,
        SettingsRegistry.UTLS_FINGERPRINT, SettingsRegistry.NET_USE_PROXY, SettingsRegistry.ENABLE_WARP,
        SettingsRegistry.CURRENT_ROUTE_ID, SettingsRegistry.BLOCK_QUIC,
    ).map { it.key } + listOf(Key.PROXY_APPS, Key.BYPASS_MODE, Key.METERED_NETWORK, Key.ALLOW_BYPASS)

    fun fileName(): String = "Rawline-log-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"

    /** Writes cacheDir/log/<[fileName]> (shared through the FileProvider). Blocking: call it off the main thread. */
    fun build(context: Context, redact: Boolean, hideDestinations: Boolean): File {
        val managedGroups = runCatching {
            app.rawline.mobile.database.GroupRepo.all()
                .filter { SubscriptionAccessPolicy.isManaged(it) }
        }.getOrDefault(emptyList())
        val forceRedact = managedGroups.isNotEmpty()
        val effectiveRedact = redact || forceRedact
        val effectiveHideDestinations = hideDestinations || forceRedact
        val managedUrls = managedGroups.mapNotNull { it.url.trim().takeIf(String::isNotEmpty) }

        val dir = File(context.cacheDir, "log").apply { mkdirs() }
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { if (now - it.lastModified() > MAX_AGE_MS) it.delete() }
        // Sharing and saving may run concurrently; neither may overwrite or delete the other's snapshot.
        val file = File.createTempFile(fileName().removeSuffix(".txt") + "-", ".txt", dir)
        // A pattern the platform regex engine rejects fails the class init with an Error, which would bypass every
        // caller's catch and, through CrashHandler, crash the crash report too.
        val redactor = if (effectiveRedact) {
            try {
                LogRedactor(effectiveHideDestinations)
            } catch (e: LinkageError) {
                throw IllegalStateException("log redaction unavailable", e)
            }
        } else null
        // The logcat snapshot takes up to seconds; it runs while core.log is redacted.
        val logcat = java.util.concurrent.FutureTask { logcat() }
        Thread(logcat, "Rawline-logcat-export").apply { isDaemon = true; start() }
        file.bufferedWriter().use { out ->
            out.write(header(context, effectiveRedact, effectiveHideDestinations))
            section(out, "core.log", String(CoreLog.read(0)), redactor, managedUrls)
            if (CoreLog.previousFile.exists()) {
                section(out, "core.log.prev (previous service session)", String(CoreLog.readPrevious()), redactor, managedUrls)
            }
            // The core's own text of a fatal error: Android keeps only the signal it ends in.
            for (crash in listOf(CoreLog.crashFile, CoreLog.previousCrashFile)) {
                if (crash.length() == 0L) continue
                section(out, crash.name + " (written " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(crash.lastModified())) + ")", readHead(crash), redactor, managedUrls)
            }
            section(out, "logcat (this app, last $LOGCAT_LINES lines)", logcat.get(), redactor, managedUrls)
        }
        return file
    }

    /** The start of a crash dump: the panic and the goroutine that raised it come first. */
    private fun readHead(file: File): String = runCatching {
        java.io.RandomAccessFile(file, "r").use { input ->
            String(ByteArray(minOf(input.length(), CRASH_BYTES).toInt()).also { input.readFully(it) })
        }
    }.getOrElse { it.stackTraceToString() }

    private const val CRASH_BYTES = 1024L * 1024L

    private fun section(out: Writer, title: String, text: String, redactor: LogRedactor?, managedUrls: List<String>) {
        out.write("\n===== $title =====\n")
        text.lineSequence().forEach { line ->
            var sanitized = redactor?.redact(line) ?: line
            for (url in managedUrls) {
                if (sanitized.contains(url)) sanitized = sanitized.replace(url, "[redacted]")
            }
            out.write(sanitized)
            out.write("\n")
        }
    }

    private fun header(context: Context, redact: Boolean, hideDestinations: Boolean): String {
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val store = DataStore.configurationStore
        val settings = SETTINGS.joinToString(", ") { key ->
            "$key=${runCatching { store.getString(key) }.getOrNull() ?: SettingsRegistry.defaultOf(key) ?: ""}"
        }
        val profileType = runCatching { ProfileManager.getProfile(DataStore.selectedProxy)?.type }.getOrNull() ?: "none"
        val buildType = if (BuildConfig.DEBUG) "debug" else "release"
        val redaction = when {
            !redact -> "off"
            hideDestinations -> "on, destinations hidden (best effort: review before sharing)"
            else -> "on (best effort: review before sharing)"
        }
        return buildString {
            appendLine("===== Rawline log export =====")
            appendLine("exported  : ${utc.format(Date())}")
            appendLine(
                "app       : ${SagerNet.appVersionNameForDisplay} (versionCode ${BuildConfig.VERSION_CODE}), " +
                        "flavor ${BuildConfig.FLAVOR}, $buildType, package ${BuildConfig.APPLICATION_ID}"
            )
            appendLine("core      : RawlineCore ${BuildConfig.THRONE_CORE_REF} (versions: the \"core:\" line of core.log)")
            appendLine(
                "android   : ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), " +
                        "security patch ${Build.VERSION.SECURITY_PATCH}"
            )
            appendLine("device    : ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine(
                "abi       : installed ${UpdateChecker.installedAbi(context) ?: "unknown"}; " +
                        "supported ${Build.SUPPORTED_ABIS.joinToString(", ")}"
            )
            appendLine(
                "service   : ${DataStore.serviceState.name.lowercase()}, mode ${DataStore.serviceMode}, " +
                        "profile type $profileType"
            )
            appendLine("settings  : $settings")
            appendLine("redaction : $redaction")
        }
    }

    private fun logcat(): String = try {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", LOGCAT_LINES.toString())
            .redirectErrorStream(true)
            .start()
        val read=java.util.concurrent.FutureTask { process.inputStream.bufferedReader().use { it.readText() } }
        Thread(read,"Rawline-logcat-export").apply { isDaemon=true;start() }
        try { read.get(3,java.util.concurrent.TimeUnit.SECONDS) }
        catch(_: java.util.concurrent.TimeoutException) { "logcat snapshot timed out" }
        finally { process.destroy();read.cancel(true) }
    } catch (e: Exception) {
        "logcat failed: ${e.stackTraceToString()}"
    }
}
