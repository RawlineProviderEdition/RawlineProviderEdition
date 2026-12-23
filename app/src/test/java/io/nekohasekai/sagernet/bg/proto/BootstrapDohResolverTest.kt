package app.rawline.mobile.bg.proto

import app.rawline.mobile.group.ServerAddressResolve
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertFalse
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import javax.net.SocketFactory

class BootstrapDohResolverTest {

    @Before
    fun setUp() {
        BootstrapDohResolver.clearCache()
    }

    @Test
    fun buildsValidRfc8484QueriesForAAndAaaa() {
        val queryA = DnsWireCodec.buildQuery("node1.example.com", DnsWireCodec.TYPE_A)
        assertNotNull(queryA)
        assertEquals(0x01, queryA!![2].toInt() and 0xFF) // RD=1
        assertEquals(0x01, queryA[5].toInt() and 0xFF) // QDCOUNT=1
        assertEquals(DnsWireCodec.TYPE_A, queryA[queryA.size - 3].toInt() and 0xFF)
        assertEquals(1, queryA[queryA.size - 1].toInt() and 0xFF) // CLASS IN

        val queryAaaa = DnsWireCodec.buildQuery("node1.example.com.", DnsWireCodec.TYPE_AAAA)
        assertNotNull(queryAaaa)
        assertEquals(DnsWireCodec.TYPE_AAAA, queryAaaa!![queryAaaa.size - 3].toInt() and 0xFF)

        assertNull(DnsWireCodec.buildQuery("1.2.3.4", DnsWireCodec.TYPE_A))
        assertNull(DnsWireCodec.buildQuery("", DnsWireCodec.TYPE_A))
    }

    @Test
    fun parsesCompressedDnsResponseWithCnameAndMultipleARecords() {
        val query = DnsWireCodec.buildQuery("vpn.example.com", DnsWireCodec.TYPE_A)!!
        val response = buildResponse(
            question = query.copyOfRange(12, query.size),
            rcode = 0,
            answers = listOf(
                // CNAME pointing to 0xC00C
                AnswerSpec(type = 5, ttl = 120, rdata = byteArrayOf(0x03, 'a'.code.toByte(), 'b'.code.toByte(), 'c'.code.toByte(), 0x00)),
                AnswerSpec(type = DnsWireCodec.TYPE_A, ttl = 90, rdata = byteArrayOf(203.toByte(), 0, 113, 10)),
                AnswerSpec(type = DnsWireCodec.TYPE_A, ttl = 90, rdata = byteArrayOf(203.toByte(), 0, 113, 11)),
            ),
        )
        val records = DnsWireCodec.parseResponse(response, DnsWireCodec.TYPE_A)
        assertEquals(2, records.size)
        assertEquals("203.0.113.10", records[0].address)
        assertEquals(90L, records[0].ttlSeconds)
        assertEquals("203.0.113.11", records[1].address)
    }

    @Test
    fun parsesAaaaAndRejectsNxdomainAndMalformedPackets() {
        val query = DnsWireCodec.buildQuery("v6.example.com", DnsWireCodec.TYPE_AAAA)!!
        val v6Bytes = byteArrayOf(0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x42)
        val ok = buildResponse(
            question = query.copyOfRange(12, query.size),
            rcode = 0,
            answers = listOf(AnswerSpec(type = DnsWireCodec.TYPE_AAAA, ttl = 60, rdata = v6Bytes)),
        )
        val records = DnsWireCodec.parseResponse(ok, DnsWireCodec.TYPE_AAAA)
        assertEquals(1, records.size)
        assertEquals("2001:db8::42", records[0].address)

        val nxdomain = buildResponse(
            question = query.copyOfRange(12, query.size),
            rcode = 3,
            answers = emptyList(),
        )
        assertTrue(DnsWireCodec.parseResponse(nxdomain, DnsWireCodec.TYPE_AAAA).isEmpty())
        assertTrue(DnsWireCodec.parseResponse(byteArrayOf(1, 2, 3), DnsWireCodec.TYPE_A).isEmpty())
    }

    @Test
    fun pinnedDnsResolvesEndpointWithoutOsDnsAndRejectsOtherHosts() {
        assertArrayEquals(byteArrayOf(77, 88, 8, 8), BootstrapDohResolver.parseIpBytes("77.88.8.8"))
        val dns = BootstrapDohResolver.buildPinnedDns("common.dot.dns.yandex.net", "77.88.8.8")
        assertNotNull(dns)
        val resolved = dns!!.lookup("COMMON.DOT.DNS.YANDEX.NET")
        assertEquals(1, resolved.size)
        assertEquals("77.88.8.8", resolved[0].hostAddress)
        assertEquals("common.dot.dns.yandex.net", resolved[0].hostName)

        var threw = false
        try {
            dns.lookup("other.example.com")
        } catch (_: UnknownHostException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun resolveUsesPinnedConfigRespectsStrategyCachesWithTtlAndFallsBackOnError() {
        val config = ServerAddressResolve.Config(
            enabled = true,
            dnsDomain = "https://common.dot.dns.yandex.net/dns-query",
            dnsIp = "77.88.8.8",
        )
        var now = 1_000_000L
        var calls = 0
        val seen = ArrayList<Triple<String, String, Int>>()

        val answer = BootstrapDohResolver.resolveInternal(
            config = config,
            domain = "nl1.example.com",
            strategy = "ipv4_only",
            networkHandle = 42L,
            nowMs = { now },
            exchange = { dohUrl, pinnedIp, query ->
                calls++
                val qtype = query[query.size - 3].toInt() and 0xFF
                seen.add(Triple(dohUrl, pinnedIp, qtype))
                buildResponse(
                    question = query.copyOfRange(12, query.size),
                    rcode = 0,
                    answers = listOf(AnswerSpec(type = DnsWireCodec.TYPE_A, ttl = 30, rdata = byteArrayOf(198.toByte(), 51, 100, 7))),
                )
            },
        )
        assertEquals("198.51.100.7", answer)
        assertEquals(1, calls)
        assertEquals(Triple("https://common.dot.dns.yandex.net/dns-query", "77.88.8.8", DnsWireCodec.TYPE_A), seen[0])

        // Second lookup within TTL hits cache without calling exchange.
        val cached = BootstrapDohResolver.resolveInternal(
            config = config,
            domain = "nl1.example.com",
            strategy = "ipv4_only",
            networkHandle = 42L,
            nowMs = { now + 10_000L },
            exchange = { _, _, _ -> error("should hit cache") },
        )
        assertEquals("198.51.100.7", cached)

        // Different underlying network handle bypasses stale cache.
        val afterNetChange = BootstrapDohResolver.resolveInternal(
            config = config,
            domain = "nl1.example.com",
            strategy = "ipv4_only",
            networkHandle = 99L,
            nowMs = { now + 10_000L },
            exchange = { _, _, query ->
                calls++
                buildResponse(
                    question = query.copyOfRange(12, query.size),
                    rcode = 0,
                    answers = listOf(AnswerSpec(type = DnsWireCodec.TYPE_A, ttl = 30, rdata = byteArrayOf(198.toByte(), 51, 100, 8))),
                )
            },
        )
        assertEquals("198.51.100.8", afterNetChange)
        assertEquals(2, calls)

        // Expiry triggers a fresh query; failure returns null safely instead of throwing.
        now += 40_000L
        val failed = BootstrapDohResolver.resolveInternal(
            config = config,
            domain = "nl1.example.com",
            strategy = "ipv4_only",
            networkHandle = 99L,
            nowMs = { now },
            exchange = { _, _, _ -> throw RuntimeException("timeout") },
        )
        assertNull(failed)
    }

    @Test
    fun ipv4OnlyLinkStrictlyPrefersTypeAAndNeverQueriesAaaa() {
        assertEquals(listOf(DnsWireCodec.TYPE_A), BootstrapDohResolver.queryTypesForStrategy("", hasGlobalIpv6 = false))
        assertEquals(listOf(DnsWireCodec.TYPE_A), BootstrapDohResolver.queryTypesForStrategy("prefer_ipv4", hasGlobalIpv6 = false))
        assertEquals(listOf(DnsWireCodec.TYPE_A), BootstrapDohResolver.queryTypesForStrategy("prefer_ipv6", hasGlobalIpv6 = false))
        assertEquals(listOf(DnsWireCodec.TYPE_A), BootstrapDohResolver.queryTypesForStrategy("ipv4_only", hasGlobalIpv6 = true))
        assertEquals(listOf(DnsWireCodec.TYPE_A, DnsWireCodec.TYPE_AAAA), BootstrapDohResolver.queryTypesForStrategy("", hasGlobalIpv6 = true))
        assertEquals(listOf(DnsWireCodec.TYPE_AAAA, DnsWireCodec.TYPE_A), BootstrapDohResolver.queryTypesForStrategy("prefer_ipv6", hasGlobalIpv6 = true))
        assertEquals(listOf(DnsWireCodec.TYPE_AAAA), BootstrapDohResolver.queryTypesForStrategy("ipv6_only", hasGlobalIpv6 = false))

        assertTrue(BootstrapDohResolver.isGlobalUnicastIpv6(InetAddress.getByAddress(BootstrapDohResolver.parseIpBytes("2a03:90c0:9994::9994")!!)))
        assertFalse(BootstrapDohResolver.isGlobalUnicastIpv6(InetAddress.getByAddress(BootstrapDohResolver.parseIpBytes("fe80::1")!!)))
        assertFalse(BootstrapDohResolver.isGlobalUnicastIpv6(InetAddress.getByAddress(BootstrapDohResolver.parseIpBytes("fd12:3456:789a::1")!!)))
        assertFalse(BootstrapDohResolver.isGlobalUnicastIpv6(InetAddress.getByAddress(BootstrapDohResolver.parseIpBytes("::1")!!)))
        assertFalse(BootstrapDohResolver.isGlobalUnicastIpv6(InetAddress.getByAddress(BootstrapDohResolver.parseIpBytes("92.223.84.84")!!)))
    }

    @Test
    fun dualStackHostSelectsIpv4FirstWithoutFallingBackToIpv6() {
        val config = ServerAddressResolve.Config(
            enabled = true,
            dnsDomain = "https://common.dot.dns.yandex.net/dns-query",
            dnsIp = "77.88.8.8",
        )
        val queried = ArrayList<Int>()
        val resolved = BootstrapDohResolver.resolveInternal(
            config = config,
            domain = "obsidian.example.com",
            strategy = "",
            networkHandle = 7L,
            hasGlobalIpv6 = true,
            exchange = { _, _, query ->
                val qtype = query[query.size - 3].toInt() and 0xFF
                queried.add(qtype)
                if (qtype == DnsWireCodec.TYPE_A) {
                    buildResponse(
                        question = query.copyOfRange(12, query.size),
                        rcode = 0,
                        answers = listOf(AnswerSpec(type = DnsWireCodec.TYPE_A, ttl = 60, rdata = byteArrayOf(92, 223.toByte(), 84, 84))),
                    )
                } else {
                    error("should not query AAAA when A succeeded")
                }
            },
        )
        assertEquals("92.223.84.84", resolved)
        assertEquals(listOf(DnsWireCodec.TYPE_A), queried)
    }

    @Test
    fun protectedSocketFactoryBindsAndProtectsBeforeConnect() {
        val events = ArrayList<String>()
        val dummySocket = Socket()
        val fakeDelegate = object : SocketFactory() {
            override fun createSocket(): Socket {
                events.add("create")
                return dummySocket
            }
            override fun createSocket(host: String, port: Int): Socket = error("unused")
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = error("unused")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("unused")
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = error("unused")
        }
        val factory = ProtectedSocketFactory(
            bindSocket = { s ->
                assertEquals(dummySocket, s)
                events.add("bind")
            },
            protectSocket = { s ->
                assertEquals(dummySocket, s)
                events.add("protect")
                true
            },
            delegate = fakeDelegate,
        )
        val created = factory.createSocket()
        assertEquals(dummySocket, created)
        assertEquals(listOf("create", "bind", "protect"), events)
        created.close()
    }

    private data class AnswerSpec(val type: Int, val ttl: Int, val rdata: ByteArray)

    private fun buildResponse(question: ByteArray, rcode: Int, answers: List<AnswerSpec>): ByteArray {
        val out = ByteArrayOutputStream()
        // ID=0, QR=1, RD=1, RA=1, RCODE=rcode
        out.write(0x00)
        out.write(0x00)
        out.write(0x81)
        out.write(0x80 or (rcode and 0x0F))
        // QDCOUNT=1, ANCOUNT=answers.size, NS=0, AR=0
        out.write(0x00)
        out.write(0x01)
        out.write((answers.size ushr 8) and 0xFF)
        out.write(answers.size and 0xFF)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(0x00)
        out.write(question)
        for (ans in answers) {
            // Compression pointer to question name at offset 12 (0xC00C)
            out.write(0xC0)
            out.write(0x0C)
            out.write((ans.type ushr 8) and 0xFF)
            out.write(ans.type and 0xFF)
            out.write(0x00)
            out.write(0x01) // CLASS IN
            out.write((ans.ttl ushr 24) and 0xFF)
            out.write((ans.ttl ushr 16) and 0xFF)
            out.write((ans.ttl ushr 8) and 0xFF)
            out.write(ans.ttl and 0xFF)
            out.write((ans.rdata.size ushr 8) and 0xFF)
            out.write(ans.rdata.size and 0xFF)
            out.write(ans.rdata)
        }
        return out.toByteArray()
    }
}
