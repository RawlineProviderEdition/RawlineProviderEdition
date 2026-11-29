package app.rawline.mobile.route

import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress

/** Validation never resolves a domain or contacts the network. */
object MobileRouteInput {
    private val TOKEN_SPLIT_REGEX = Regex("[\\s,;]+")
    private val IPV6_CHARS_REGEX = Regex("[0-9A-Fa-f:.]+")

    fun domains(input: String): List<String> = tokens(input).map { value ->
        val ascii = IDN.toASCII(value.removePrefix("*.").trimEnd('.'), IDN.USE_STD3_ASCII_RULES).lowercase()
        require(ascii.isNotEmpty() && ascii.length <= 253 && ascii.split('.').all {
            it.isNotEmpty() && it.length <= 63 && !it.startsWith('-') && !it.endsWith('-')
        })
        ascii
    }.distinct()

    fun networks(input: String): List<String> {
        val list = tokens(input)
        if (list.size == 1) return listOf(parseNetwork(list[0]))
        val result = ArrayList<String>(list.size)
        val seen = HashSet<String>(list.size)
        for (value in list) {
            val normalized = parseNetwork(value)
            if (seen.add(normalized)) result.add(normalized)
        }
        return result
    }

    private fun parseNetwork(value: String): String {
        val slash = value.indexOf('/')
        val hasPrefix = slash >= 0
        if (hasPrefix) require(value.indexOf('/', slash + 1) < 0)
        val address = if (hasPrefix) value.substring(0, slash) else value
        val bits = if (':' in address) {
            require(IPV6_CHARS_REGEX.matches(address))
            require(InetAddress.getByName(address) is Inet6Address)
            128
        } else {
            require(isValidIpv4(address))
            32
        }
        if (!hasPrefix) return "$address/$bits"
        val prefix = value.substring(slash + 1).toIntOrNull()
        require(prefix != null && prefix in 0..bits)
        return "$address/$prefix"
    }

    private fun isValidIpv4(address: String): Boolean {
        val len = address.length
        if (len < 7 || len > 15) return false
        var octets = 0
        var digits = 0
        var acc = 0
        for (i in 0 until len) {
            val c = address[i]
            if (c == '.') {
                if (digits == 0 || acc > 255) return false
                octets++
                if (octets > 3) return false
                digits = 0
                acc = 0
            } else if (c in '0'..'9') {
                digits++
                if (digits > 3) return false
                acc = acc * 10 + (c - '0')
            } else {
                return false
            }
        }
        return octets == 3 && digits in 1..3 && acc <= 255
    }

    private fun tokens(input: String): List<String> {
        var hasDelimiter = false
        for (i in input.indices) {
            val c = input[i]
            if (c.isWhitespace() || c == ',' || c == ';') {
                hasDelimiter = true
                break
            }
        }
        if (!hasDelimiter) {
            require(input.isNotEmpty())
            return listOf(input)
        }
        return input.split(TOKEN_SPLIT_REGEX)
            .filter { it.isNotBlank() }.also { require(it.isNotEmpty()) }
    }
}
