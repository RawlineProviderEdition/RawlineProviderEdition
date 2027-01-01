package app.rawline.mobile.bg.carrier

/**
 * The services a relay profile can take TURN from. The same list, by id, names and domains, is in every Rawline client
 * (TurnServices.h on the desktop). A service is here only if its TURN was checked with the relays.
 */
object TurnServices {
    class Service(val id: String, val name: String, val words: List<String>, val domains: List<String>, val login: Boolean)

    val all = listOf(
        Service("teams", "VK Teams", listOf("vk teams", "vkteams", "teams", "вк тимс", "тимс"), listOf("teams.vk.com", "myteam.mail.ru"), false),
        Service("vk", "VK", listOf("vk", "vkontakte", "вк", "вконтакте"), listOf("vk.com", "vk.ru", "vk.me"), true),
        Service("max", "MAX", listOf("max", "макс"), listOf("max.ru", "oneme.ru"), true),
    )

    /** What is typed is a service's name or a link to it. Nothing typed finds nothing: the list is not shown in advance. */
    fun find(typed: String): List<Service> {
        val query = typed.trim().replace(Regex("\\s+"), " ").lowercase()
        if (query.isEmpty()) return emptyList()
        if ('.' in query && ' ' !in query) {
            val host = query.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@').substringBefore(':')
            // The closest domain wins: teams.vk.com is not vk.com.
            return all.flatMap { service -> service.domains.filter { host == it || host.endsWith(".$it") }.map { service to it.length } }
                .maxByOrNull { it.second }?.let { listOf(it.first) } ?: emptyList()
        }
        return all.filter { service -> service.words.any { it.startsWith(query) } }
    }
}
