package app.rawline.mobile.route

import app.rawline.mobile.R
import app.rawline.mobile.ktx.*
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.bg.XrayGeoAssets
import app.rawline.mobile.outbound.json.JsonObject
import app.rawline.mobile.outbound.json.JsonArray
import app.rawline.mobile.outbound.json.JsonInput
import app.rawline.core.mobile.Mobile
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.*

object ProviderGeoAssets {
    private const val MAX_GEO_BYTES = 256L * 1024 * 1024
    private val validatedStamps = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val geoFileWriteLock = Any()
    data class Status(val file: String = "", val bytes: Long = 0, val total: Long = 0, val error: String = "", val complete: Boolean = false)
    val states = kotlinx.coroutines.flow.MutableStateFlow<Map<Long, Status>>(emptyMap())
    private val expiryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val action get() = app.packageName + ".PROVIDER_GEO_STATUS"

    private fun show(gid: Long, value: Status) {
        if (value.complete && !states.value.containsKey(gid)) return
        synchronized(states) { states.value = states.value + (gid to value) }
        if (value.complete) expiryScope.launch {
            delay(5000)
            synchronized(states) { if (states.value[gid] == value) states.value = states.value - gid }
        }
    }

    /** Subscriptions refresh in :bg while the home screen is in the main process: every status goes to both. */
    private fun status(gid: Long, value: Status) {
        show(gid, value)
        app.sendBroadcast(android.content.Intent(action).setPackage(app.packageName).putExtra("gid", gid)
            .putExtra("file", value.file).putExtra("bytes", value.bytes).putExtra("total", value.total)
            .putExtra("error", value.error).putExtra("complete", value.complete), app.packageName + ".SERVICE")
    }

    fun dismiss() = synchronized(states) { states.value = emptyMap() }

    /** Called once in the main process. */
    fun listen() {
        androidx.core.content.ContextCompat.registerReceiver(app, object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                show(intent.getLongExtra("gid", 0), Status(intent.getStringExtra("file").orEmpty(), intent.getLongExtra("bytes", 0),
                    intent.getLongExtra("total", 0), intent.getStringExtra("error").orEmpty(), intent.getBooleanExtra("complete", false)))
            }
        }, android.content.IntentFilter(action), app.packageName + ".SERVICE", null, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    fun url(document: JsonObject, kind: String) = document.string(if (kind == "geoip") "Geoipurl" else "Geositeurl").ifBlank {
        "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/$kind.dat"
    }

    /** True when the INCY/Happ routing document requests chunked GeoSite/GeoIP handling (`UseChunkFiles: "true"`). */
    fun usesChunkFiles(document: JsonObject): Boolean = ProviderRouting.truth(document, "UseChunkFiles", false)

    fun file(document: JsonObject, kind: String) = File(File(app.filesDir, "provider-geodata"), "${digest(url(document,kind))}.dat")
    @Synchronized
    fun prepare(gid: Long, document: JsonObject, force: Boolean = false) {
        try {
            for (kind in listOf("geosite", "geoip")) download(gid, document, kind, force)
            status(gid, Status(complete = true))
        } catch (error: Exception) { status(gid, Status(error = error.readableMessage)); throw error }
    }
    @Synchronized
    fun refresh(gid: Long, document: JsonObject, kind: String) {
        require(kind in listOf("geosite","geoip"))
        try {
            download(gid,document,kind,true)
            status(gid,Status(complete = true))
        } catch (error: Exception) { status(gid,Status(error = error.readableMessage)); throw error }
    }
    /**
     * The desktop's ResolveXrayGeo: an Xray profile's `geosite:` / `geoip:` rules point at this provider's own files
     * (`ext:` / `ext-ip:` in the asset dir), so the standard geosite.dat and geoip.dat stay for every other profile.
     */
    /** Probes only use cached Geo data and can proceed while a subscription refresh downloads new files. */
    fun xrayConfig(document: JsonObject, config: String, forTest: Boolean = false): String {
        val source = if (document.isNotEmpty()) document else JsonObject().apply {
            this["Geoipurl"] = XrayGeoAssets.urlOf("geoip.dat")
            this["Geositeurl"] = XrayGeoAssets.urlOf("geosite.dat")
        }
        var result = config
        for (kind in listOf("geosite", "geoip")) {
            if (!config.contains("$kind:")) continue
            val file = try {
                if (forTest) file(source, kind).also {
                    check(it.isFile && it.length() in 1..MAX_GEO_BYTES) { "No cached Geo database for $kind" }
                    synchronized(geoFileWriteLock) { Mobile.normalizeGeoFileForXray(it.absolutePath) }
                } else {
                    download(0, source, kind, false).also {
                        synchronized(geoFileWriteLock) { Mobile.normalizeGeoFileForXray(it.absolutePath) }
                    }
                }
            } catch (error: Exception) {
                if (!forTest) {
                    status(0, Status(error = error.readableMessage))
                    throw error
                }
                Logs.w("Provider $kind.dat is not available, the test goes without its rules: ${error.readableMessage}")
                result = withoutGeoRules(result, kind)
                continue
            }
            // Xray finds a category only by its upper-case name in the entry's first field.
            val path = file.relativeTo(app.filesDir).invariantSeparatorsPath
            val prefix = if (kind == "geoip") "ext-ip:" else "ext:"
            result = result.replace(Regex("\"(!?)$kind:")) { "\"${it.groupValues[1]}$prefix$path:" }
        }
        if (!forTest) status(0, Status(complete = true))
        return result
    }

    /** [config] without the routing rules and DNS servers that name a [kind] ("geosite" / "geoip") category. */
    internal fun withoutGeoRules(config: String, kind: String): String {
        val root = JsonInput.parseObjectOrNull(config) ?: return config
        val names = Regex("\"!?$kind:")
        fun drop(owner: JsonObject, key: String) {
            if (!owner.isArray(key)) return
            val kept = JsonArray()
            owner.array(key).forEach { if (!names.containsMatchIn(it.toString())) kept.add(it) }
            owner[key] = kept
        }
        if (root.isObject("routing")) drop(root.obj("routing"), "rules")
        if (root.isObject("dns")) {
            val dns = root.obj("dns")
            drop(dns, "servers")
            if (dns.isObject("hosts")) {
                val hosts = dns.obj("hosts")
                hosts.keys().filter { it.removePrefix("!").startsWith("$kind:") }.forEach { hosts.remove(it) }
            }
        }
        return root.toCompact()
    }

    /** Before 3.2.8 a provider's files replaced the standard ones; such a copy goes once, and the standard file downloads again. */
    fun dropInstalledCopies() {
        if (DataStore.providerGeoRestored) return
        DataStore.providerGeoRestored = true
        val own = File(app.filesDir, "provider-geodata").listFiles()?.filter { it.extension == "dat" }.orEmpty()
        for (name in listOf("geosite.dat", "geoip.dat")) {
            val installed = File(app.filesDir, name)
            if (installed.isFile && own.any { it.length() == installed.length() && fileDigest(it).contentEquals(fileDigest(installed)) }) installed.delete()
        }
    }
    private fun stampFile(target: File): File = File(target.parentFile, "${target.name}.valid")

    private fun fileSignature(target: File): String = "${target.length()}:${target.lastModified()}"

    internal fun clearValidationMemoryForTest() {
        validatedStamps.clear()
    }

    internal fun recordValidated(target: File) {
        val sig = fileSignature(target)
        validatedStamps[target.absolutePath] = sig
        runCatching { stampFile(target).writeText(sig) }
    }

    private fun clearValidated(target: File) {
        validatedStamps.remove(target.absolutePath)
        runCatching { stampFile(target).delete() }
    }

    /**
     * Checks whether [target] is an already-validated cached geo file whose `(size, lastModified)` signature has not
     * changed since [validateFile] last succeeded. Falls back to running [validateFile] whenever the stamp is absent
     * or mismatched (e.g., first check after upgrade or external modification).
     */
    internal fun isCachedGeoValid(
        target: File,
        maxBytes: Long = MAX_GEO_BYTES,
        validateFile: (File) -> Unit,
    ): Boolean {
        if (!target.isFile || target.length() !in 1..maxBytes) return false
        val sig = fileSignature(target)
        val key = target.absolutePath
        if (validatedStamps[key] == sig) return true
        val diskStamp = runCatching { stampFile(target).takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
        if (diskStamp == sig) {
            validatedStamps[key] = sig
            return true
        }
        return if (runCatching { validateFile(target) }.isSuccess) {
            recordValidated(target)
            true
        } else {
            clearValidated(target)
            false
        }
    }

    /**
     * Pure, JVM-testable atomic download + validation + replacement helper:
     * - Enforces HTTPS-only and manual safe redirect hops (rejecting HTTP downgrades & private/loopback IPs).
     * - Enforces [maxBytes], non-empty payload, and caller-provided [validateFile] BEFORE atomic rename.
     * - Retains last-known-good [target] on any fetch or validation failure unless [force] is set or no valid copy exists.
     */
    internal fun downloadAndInstall(
        address: String,
        target: File,
        force: Boolean,
        transport: IncyAutoroutingFetcher.HttpTransport,
        validateFile: (File) -> Unit,
        resolveHost: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
        maxBytes: Long = MAX_GEO_BYTES,
    ): File {
        val cachedValid = !force && isCachedGeoValid(target, maxBytes, validateFile)
        if (!force && cachedValid && System.currentTimeMillis() - target.lastModified() < 7 * 86400000L) return target
        var currentUri = IncyAutoroutingFetcher.validateRemoteHttpsUrl(address, resolveHost)
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.${System.nanoTime()}.download")
        try {
            var hops = 0
            while (true) {
                val response = transport.get(currentUri.toASCIIString())
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    check(hops < IncyAutoroutingFetcher.MAX_REDIRECTS) { "Too many redirects downloading geo file" }
                    val loc = response.location?.trim().orEmpty()
                    check(loc.isNotEmpty()) { "Redirect missing Location header" }
                    val resolved = currentUri.resolve(loc).toASCIIString()
                    currentUri = IncyAutoroutingFetcher.validateRemoteHttpsUrl(resolved, resolveHost)
                    hops++
                    continue
                }
                check(response.code in 200..299) { "HTTP ${response.code}" }
                check(!response.truncated && response.body.size.toLong() <= maxBytes) { "Geo file is too large" }
                check(response.body.isNotEmpty()) { "Empty geo file" }
                temp.writeBytes(response.body)
                break
            }
            validateFile(temp)
            check(temp.renameTo(target)) { "Cannot save geo file" }
            recordValidated(target)
            return target
        } catch (error: Exception) {
            if (force || !cachedValid) throw error
            return target
        } finally {
            temp.delete()
        }
    }

    private fun download(gid: Long, document: JsonObject, kind: String, force: Boolean): File {
        val source = file(document,kind)
        val cachedValid = !force && isCachedGeoValid(source, MAX_GEO_BYTES) { Mobile.validateGeoFile(it.absolutePath) }
        // Refresh stale databases during subscription updates. A connection can use a validated local copy immediately.
        if (!force && cachedValid && (gid == 0L || System.currentTimeMillis() - source.lastModified() < 7 * 86400000L)) return source
        val address = url(document,kind)
        val viaProxy = serviceConnected()
        val skipDns = viaProxy || hasActiveVpnTransport()
        var currentUri = IncyAutoroutingFetcher.validateRemoteHttpsUrl(address, skipDnsCheck = skipDns)
        source.parentFile!!.mkdirs()
        val temp = File(source.parentFile, "${source.name}.${android.os.Process.myPid()}.${System.nanoTime()}.download")
        status(gid, Status(file = kind))
        try {
            val client = appHttpClient(viaProxy, 30).newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(180, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            var hops = 0
            while (true) {
                var redirected = false
                client.newCall(okhttp3.Request.Builder().url(currentUri.toASCIIString()).build()).execute().use { response ->
                    if (response.code in listOf(301, 302, 303, 307, 308)) {
                        check(hops < IncyAutoroutingFetcher.MAX_REDIRECTS) { "Too many redirects downloading geo file" }
                        val location = response.header("Location")?.trim().orEmpty()
                        check(location.isNotEmpty()) { "Geo redirect missing Location header" }
                        val resolved = currentUri.resolve(location).toASCIIString()
                        currentUri = IncyAutoroutingFetcher.validateRemoteHttpsUrl(resolved, skipDnsCheck = skipDns)
                        hops++
                        redirected = true
                        return@use
                    }
                    check(response.isSuccessful) { "HTTP ${response.code}" }
                    val body = response.body ?: error("Empty geo file")
                    val total = body.contentLength().coerceAtLeast(0)
                    check(total <= MAX_GEO_BYTES) { "Geo file is too large" }
                    body.byteStream().use { input -> temp.outputStream().use { output ->
                        val buffer = ByteArray(65536); var bytes = 0L; var shown = -1L
                        while (true) {
                            val count = input.read(buffer); if (count < 0) break
                            bytes += count; check(bytes <= MAX_GEO_BYTES) { "Geo file is too large" }
                            output.write(buffer,0,count)
                            val step = if (total > 0) bytes * 100 / total else bytes / (1024 * 1024)
                            if (step != shown) { shown = step; status(gid,Status(kind,bytes,total)) }
                        }
                        check(bytes > 0) { "Empty geo file" }
                    } }
                }
                if (!redirected) break
            }
            Mobile.validateGeoFile(temp.absolutePath)
            synchronized(geoFileWriteLock) {
                check(temp.renameTo(source)) { "Cannot save geo file" }
                recordValidated(source)
            }
            return source
        } catch (error: Exception) {
            // An older copy beats a failed start: the network that refuses the download may be the reason to reconnect.
            if (force || !cachedValid) throw error
            Logs.w("Provider $kind.dat update failed, the cached copy stays: ${error.readableMessage}")
            return source
        } finally { temp.delete() }
    }
    /**
     * Points [profile]'s geosite: / geoip: selectors at the provider's own files. A category or a file that is not there
     * costs only its own rules, never the connection. When a list of the server's sites is lost and the rest was to go
     * past the VPN, everything goes through it: [document]'s GlobalProxy says so to the DNS as well.
     */
    // Not synchronized: a connection with a cached copy must not wait for a download that is already running.
    fun resolve(profile: RouteProfile, document: JsonObject, catalog: RuleSetCatalog, localOnly: Boolean = false): RuleSetCatalog {
        val skipped = linkedMapOf<String, String>()
        val result = resolveRules(profile, document, catalog, localOnly, skipped)
        if (skipped.isEmpty()) return result
        if (dropLost(profile, skipped.keys)) document["GlobalProxy"] = true
        val text = skipped.entries.joinToString("; ") { "${it.key}: ${it.value}" }
        moe.matsuri.nb4a.utils.CoreLog.write("[Warning] Routing \"${profile.name}\": rules without geo data are skipped: $text")
        if (!localOnly) status(0, Status(error = app.getString(R.string.provider_geo_skipped, skipped.keys.joinToString(limit = 5))))
        return result
    }

    /** Takes the [lost] selectors out of [profile]; true when what was left to go direct now goes through the server. */
    internal fun dropLost(profile: RouteProfile, lost: Set<String>): Boolean {
        var proxy = false
        val rules = profile.rules.iterator()
        while (rules.hasNext()) {
            val rule = rules.next()
            if (!rule.rule_set.removeAll(lost)) continue
            // Any server counts, not only the main one; so does "everything but this list goes direct", whose rest is unknown now.
            proxy = proxy || (rule.action == "route" && if (rule.outbound_id == OutboundIds.DIRECT) rule.invert else rule.outbound_id != OutboundIds.BLOCK)
            if (rule.invert) { rules.remove(); continue }
            // Without any condition left the rule would match everything.
            if (rule.domain.isEmpty() && rule.domain_suffix.isEmpty() && rule.domain_keyword.isEmpty() && rule.domain_regex.isEmpty() &&
                rule.rule_set.isEmpty() && rule.ip_cidr.isEmpty()) rules.remove()
        }
        if (!proxy || profile.default_outbound_id != OutboundIds.DIRECT) return false
        profile.default_outbound_id = OutboundIds.PROXY
        return true
    }

    private fun resolveRules(profile: RouteProfile, document: JsonObject, catalog: RuleSetCatalog, localOnly: Boolean, skipped: MutableMap<String, String>): RuleSetCatalog {
        val sources = mutableMapOf<String, Result<File>>()
        val entries = catalog.names().map { it to catalog.urlOf(it)!! }.toMutableList()
        val dir = File(app.filesDir, "provider-geodata")
        if (!localOnly) dir.mkdirs()
        for (rule in profile.rules) {
            for (i in rule.rule_set.indices) {
                val selector = rule.rule_set[i]
                val kind = selector.substringBefore(':')
                if (kind != "geosite" && kind != "geoip") continue
                val url = url(document, kind)
                IncyAutoroutingFetcher.parseAndValidateScheme(url)
                // An unavailable file is asked for once.
                val loaded = sources.getOrPut(kind) {
                    runCatching { if (localOnly) file(document, kind) else download(0, document, kind, false) }
                }
                val source = loaded.getOrNull()
                if (source == null) { skipped[selector] = loaded.exceptionOrNull()!!.readableMessage; continue }
                val key = digest("$url/$selector/${source.lastModified()}")
                val converted = File(dir, "$key.srs")
                // The kind in the name tells the DNS rules which lists hold sites (RouteProfile.ruleSites).
                val tag = "$kind-provider-$key"
                if (localOnly && !converted.isFile) {
                    // The stripped core reports rules using an unavailable remote rule-set as skipped.
                    rule.rule_set[i] = tag
                    entries.add(tag to url)
                    continue
                }
                if (!converted.isFile) {
                    val temp = File(dir, "$key.${android.os.Process.myPid()}.${System.nanoTime()}.tmp")
                    val failure = runCatching {
                        Mobile.convertGeoRuleSet(source.absolutePath, temp.absolutePath, kind, selector.substringAfter(':'))
                        check(temp.renameTo(converted)) { "Cannot save routing rules" }
                    }.exceptionOrNull()
                    temp.delete()
                    if (failure != null) { skipped[selector] = failure.readableMessage; continue }
                }
                rule.rule_set[i] = tag
                entries.add(tag to "file://${converted.absolutePath}")
            }
        }
        if (!localOnly) status(0,Status(complete = true))
        return RuleSetCatalog(entries)
    }
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun fileDigest(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer,0,count)
            }
        }
        return hash.digest()
    }
}
