package app.rawline.mobile.outbound.json

/**
 * Native bridges decode their files into typed Go structs: a number or a switch written as text by another exporter
 * ("mtu":"1400") makes the whole file invalid before the transport starts. Import and load turn such text into the
 * JSON type; text that is no number or switch stays as it is, and [firstInvalid] names it for the profile's error.
 */
object TypedFields {
    fun normalize(data: JsonObject, ints: List<String>, bools: List<String> = emptyList()) {
        for (key in ints) {
            val text = data[key] as? String ?: continue
            text.trim().toLongOrNull()?.let { data[key] = it }
        }
        for (key in bools) {
            when ((data[key] as? String)?.trim()?.lowercase() ?: continue) {
                "true", "1" -> data[key] = true
                "false", "0", "" -> data[key] = false
            }
        }
    }

    fun firstInvalid(data: JsonObject, ints: List<String>, bools: List<String> = emptyList()): String? =
        ints.firstOrNull { data.contains(it) && !data.isNumber(it) && !data.isNull(it) }
            ?: bools.firstOrNull { data.contains(it) && !data.isBool(it) && !data.isNull(it) }
}
