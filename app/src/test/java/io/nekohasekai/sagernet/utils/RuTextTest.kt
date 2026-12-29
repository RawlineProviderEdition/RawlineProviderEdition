package app.rawline.mobile.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RuTextTest {
    @Test fun exactAndFilledInTexts() {
        val texts = RuText.Dictionary(mapOf(
            "Аккаунт VK" to "VK account",
            "Удалить {}?" to "Delete {}?",
            "Привязано {} из {}, активно {}" to "{} of {} bound, {} active",
        ))
        assertEquals("VK account", texts.translate("Аккаунт VK"))
        assertEquals("Delete a?b?", texts.translate("Удалить a?b?"))
        assertEquals("Delete VK account?", texts.translate("Удалить Аккаунт VK?"))
        assertEquals("1 of 3 bound, 0 active", texts.translate("Привязано 1 из 3, активно 0"))
        assertEquals("Мой сервер", texts.translate("Мой сервер"))
        assertEquals("plain", texts.translate("plain"))
    }

    @Test fun shippedDictionaryKeepsPlaceholders() {
        val file = listOf("src/main/assets/ru_en.json", "app/src/main/assets/ru_en.json").map(::File).first { it.exists() }
        val entries = com.google.gson.JsonParser.parseString(file.readText()).asJsonObject.entrySet()
        val place = Regex("%\\d|\\{\\}|%\\.\\df")
        assertTrue(entries.size > 1000)
        for ((key, value) in entries) assertEquals(key,
            place.findAll(key).map { it.value }.sorted().toList(), place.findAll(value.asString).map { it.value }.sorted().toList())
    }
}
