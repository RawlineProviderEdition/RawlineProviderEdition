package app.rawline.mobile.utils

import java.io.File
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class OldAndroidTest {
    @Test fun plainBase64MatchesTheJavaOne() {
        for (size in 0..40) {
            val bytes = ByteArray(size) { (it * 37 + size * 11 + 250).toByte() }
            assertEquals(Base64.getEncoder().encodeToString(bytes), PlainBase64.encode(bytes))
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), PlainBase64.encodeUrl(bytes))
            for (encoder in listOf(Base64.getUrlEncoder(), Base64.getUrlEncoder().withoutPadding()))
                assertArrayEquals(bytes, PlainBase64.decodeUrl(encoder.encodeToString(bytes)))
            for (encoder in listOf(Base64.getEncoder(), Base64.getEncoder().withoutPadding()))
                assertArrayEquals(bytes, PlainBase64.decode(encoder.encodeToString(bytes)))
        }
        assertThrows(IllegalArgumentException::class.java) { PlainBase64.decodeUrl("a+/b") }
        assertThrows(IllegalArgumentException::class.java) { PlainBase64.decode("не base64") }
    }

    /** Android 7 has none of these: a new use has to go through OldAndroid.kt or a version check. */
    @Test fun noUnguardedCallsNewerThanAndroid7() {
        val call = Regex("""java\.util\.Base64|\bprocess\??\.isAlive\b|destroyForcibly\(|\.waitFor\([^)]""")
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val found = root.walkTopDown().filter { it.extension == "kt" && it.name != "OldAndroid.kt" }.flatMap { file ->
            file.readLines().filter { call.containsMatchIn(it) && !it.trimStart().startsWith("//") && !it.trimStart().startsWith("*") }.map { "${file.name}: ${it.trim()}" }
        }.toList()
        assertEquals(emptyList<String>(), found)
    }
}
