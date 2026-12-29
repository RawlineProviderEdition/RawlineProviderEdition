package app.rawline.mobile.validation

import app.rawline.mobile.outbound.QtStrings
import app.rawline.mobile.outbound.json.JsonObject

fun keepOnImport(field: String, value: String, rule: Rule): Boolean {
    val msg = rule(value)
    if (msg.isNotEmpty()) {
        ParseDiag.warn(field, msg, value)
        return false
    }
    return true
}

fun readChecked(obj: JsonObject, key: String, fallback: String, rule: Rule): String {
    if (!obj.contains(key)) return fallback
    val value = QtStrings.trimmed(obj.string(key))
    if (value.isEmpty()) return ""
    return if (keepOnImport(key, value, rule)) value else fallback
}

fun keepItemsOnImport(field: String, items: Iterable<String>, rule: Rule): ArrayList<String> {
    val out = ArrayList<String>()
    for (raw in items) {
        val item = QtStrings.trimmed(raw)
        if (item.isEmpty()) continue
        if (keepOnImport(field, item, rule)) out.add(item)
    }
    return out
}
