package app.rawline.mobile.outbound.types

import org.junit.Assert.*
import org.junit.Test

class OlcRtcLinkTest {
    @Test fun ghostlaneCallLinksKeepTheProviderAndRoom() {
        val providers = mapOf("vkcalls" to "https://vk.com/call/join/test", "mtslink" to "https://my.mts-link.ru/j/test")
        for ((provider, room) in providers) {
            val link = "olcrtc://$provider?vp8channel@$room#" + "a".repeat(64)
            val profile = OlcRtc()
            assertTrue(profile.parseFromLink(link + "\$Test #1"))
            assertEquals("Test #1", profile.name)
            assertEquals(link + "\$Test%20%231", profile.exportToLink())
            assertFalse(OlcRtc().parseFromLink(link.replace("vp8channel", "datachannel")))
        }
    }

    @Test fun installScriptLinkWithFlagNameReads() {
        val profile = OlcRtc()
        assertTrue(profile.parseFromLink("olcrtc://jitsi?datachannel@https://meet.egovm.ru/olcrtc-antinet-room#d823fa01cb3e0609b67322f7cf984c4ee2e4ce2e294936fc24ef38c9e59f4799\$🇩🇪кфвл"))
        assertEquals("🇩🇪кфвл", profile.name)
        assertEquals("meet.egovm.ru", profile.server)
    }

    @Test fun olderLinksDropTheVideoOptionsTheClientNoLongerTakes() {
        val profile = OlcRtc()
        assertTrue(profile.parseFromLink("olcrtc://jitsi?videochannel<video-w=1080&video-h=1080&video-fps=30&video-bitrate=900&video-hw=none&video-codec=qrcode>@https://meet.example.org/room#" + "a".repeat(64)))
        assertFalse(profile.exportToJson().obj("options").contains("video-bitrate"))
    }

    @Test fun legacyEscapedRoomExportsUsingTheOriginalLinkFormat() {
        val profile = OlcRtc()
        val prefix = "olcrtc://jitsi?datachannel@"
        val tail = "#" + "a".repeat(64)
        assertTrue(profile.parseFromLink(prefix + "https%3A%2F%2Fmeet.example.org%2Froom" + tail))
        assertEquals(prefix + "https://meet.example.org/room" + tail, profile.exportToLink())
    }

    @Test fun bitrixConferenceLinksRead() {
        val key = "b".repeat(64)
        for (room in listOf("acme.bitrix24.ru/abcd1234", "https://acme.bitrix24.com.br/video/abcd1234?x=1")) {
            assertTrue(room, OlcRtc().parseFromLink("olcrtc://bitrix24?datachannel@$room#$key"))
            assertFalse(room, OlcRtc().parseFromLink("olcrtc://bitrix24?vp8channel@$room#$key"))
        }
        assertFalse(OlcRtc().parseFromLink("olcrtc://bitrix24?datachannel@acme.example.org/abcd1234#$key"))
    }

    @Test fun subscriptionLinksWithCasingShortTransportsAndAnchoredRoomsRead() {
        val key = "b".repeat(64)
        val upper = OlcRtc()
        assertTrue(upper.parseFromLink("  olcrtc://KTalk?DC@room-01#$key\$MSK / ktalk / dc\n"))
        assertEquals("ktalk", upper.exportToJson().string("provider"))
        assertEquals("datachannel", upper.exportToJson().string("transport"))
        assertEquals("MSK / ktalk / dc", upper.name)
        // A Jitsi room link with its own fragment keeps it; the key is the hex run that ends the link.
        val anchored = OlcRtc()
        assertTrue(anchored.parseFromLink("olcrtc://jitsi?datachannel@https://meet.example.org/room#config.startWithAudioMuted=true#$key\$SPB"))
        assertEquals("https://meet.example.org/room#config.startWithAudioMuted=true", anchored.exportToJson().string("room"))
        assertEquals(key, anchored.exportToJson().string("key"))
    }

    @Test fun deviceSuffixAndKeyLikeLabelsKeepTheRealKey() {
        val key = "a".repeat(64)
        val other = "c".repeat(64)
        for ((tail, label) in listOf("" to "", "%android-01" to "", "%android-01\$DE" to "DE", "\$DE #$other" to "DE #$other")) {
            val profile = OlcRtc()
            assertTrue(tail, profile.parseFromLink("olcrtc://wbstream?vp8channel@room-01#$key$tail"))
            assertEquals(key, profile.exportToJson().string("key"))
            assertEquals("room-01", profile.exportToJson().string("room"))
            assertEquals(label, profile.name)
        }
        val anchored = OlcRtc()
        assertTrue(anchored.parseFromLink("olcrtc://jitsi?datachannel@https://meet.example.org/room#lobby#$key%pc\$SPB"))
        assertEquals("https://meet.example.org/room#lobby", anchored.exportToJson().string("room"))
        assertEquals(key, anchored.exportToJson().string("key"))
        assertFalse(OlcRtc().parseFromLink("olcrtc://wbstream?vp8channel@room-01#" + "a".repeat(63)))
        assertFalse(OlcRtc().parseFromLink("olcrtc://wbstream?vp8channel@room-01#" + "g".repeat(64)))
        assertFalse(OlcRtc().parseFromLink("olcrtc://wbstream?vp8channel@room-01#$key%dev\nolcrtc://x"))
    }

    @Test fun vp8OptionsFollowTheUpstreamApp() {
        val key = "b".repeat(64)
        fun options(spec: String) = OlcRtc().also { assertTrue(spec, it.parseFromLink("olcrtc://telemost?$spec@room-03#$key")) }.exportToJson().obj("options")
        options("vp8channel<fps=25&batch=8>").let { assertEquals("25", it.string("vp8-fps")); assertEquals("8", it.string("vp8-batch")); assertFalse(it.contains("fps")) }
        options("vp8channel<vp8-fps=20&fps=30&batch=8&vp8-batch=16>").let { assertEquals("20", it.string("vp8-fps")); assertEquals("16", it.string("vp8-batch")) }
        options("vp8channel<VP8-FPS=24>").let { assertEquals("24", it.string("vp8-fps")) }
        options("vp8channel<fps=500&batch=0>").let { assertEquals("120", it.string("vp8-fps")); assertEquals("1", it.string("vp8-batch")) }
        assertTrue(options("vp8channel").isEmpty())
        // Numbers first, then the full name: a broken full value gives way to a good short one (upstream parseTransport).
        options("vp8channel<vp8-fps=x&fps=25&vp8-batch=x&batch=8>").let { assertEquals("25", it.string("vp8-fps")); assertEquals("8", it.string("vp8-batch")) }
        options("vp8channel<vp8-fps=&fps=12>").let { assertEquals("12", it.string("vp8-fps")) }
        // Past 32 bits a value is no value, as the pinned olcRTC package reads it: the other name decides.
        options("vp8channel<vp8-fps=4294967296&fps=25&vp8-batch=x&batch=8>").let { assertEquals("25", it.string("vp8-fps")); assertEquals("8", it.string("vp8-batch")) }
        options("vp8channel<vp8-fps=2147483648&batch=-2147483649>").let { assertFalse(it.contains("vp8-fps")); assertFalse(it.contains("vp8-batch")) }
        options("vp8channel<vp8-fps=2147483647&batch=-2147483648>").let { assertEquals("120", it.string("vp8-fps")); assertEquals("1", it.string("vp8-batch")) }
        options("vp8channel<vp8-fps=40&fps=20>").let { assertEquals("40", it.string("vp8-fps")) }
        options("vp8channel<vp8-fps=x&fps=y>").let { assertFalse(it.contains("vp8-fps")); assertFalse(it.contains("fps")) }
        // A saved profile from an older build keeps its short names until it is read again.
        val saved = OlcRtc()
        assertTrue(saved.parseFromLink("olcrtc://telemost?vp8channel<fps=25>@room-03#$key"))
        val again = OlcRtc()
        assertTrue(again.parseFromJson(saved.exportToJson()))
        assertEquals("25", again.exportToJson().obj("options").string("vp8-fps"))
        val old = saved.exportToJson().also { it["options"] = app.rawline.mobile.outbound.json.jsonObjectOf("fps" to "25", "batch" to "8") }
        assertTrue(again.parseFromJson(old))
        assertEquals("8", again.exportToJson().obj("options").string("vp8-batch"))
    }

    @Test fun tileTakesTheBridgeDefaultSize() {
        val base = "olcrtc://jitsi?videochannel<video-codec=tile%s>@https://meet.example.org/room#" + "a".repeat(64)
        assertTrue(OlcRtc().parseFromLink(base.format("")))
        assertTrue(OlcRtc().parseFromLink(base.format("&video-w=1080")))
        assertTrue(OlcRtc().parseFromLink(base.format("&video-w=1080&video-h=1080")))
        assertFalse(OlcRtc().parseFromLink(base.format("&video-w=1920&video-h=1080")))
        val profile = OlcRtc().also { assertTrue(it.parseFromLink(base.format(""))) }
        assertTrue(OlcRtc().parseFromLink(profile.exportToLink()))
    }

    @Test fun roundTripKeepsRoomAndRefusesALinkThatWouldDropTheResolver() {
        val key = "a".repeat(64)
        val profile = OlcRtc()
        assertTrue(profile.parseFromJson(app.rawline.mobile.outbound.json.jsonObjectOf("provider" to "wbstream", "transport" to "vp8channel", "room" to "room-01%2Fwest", "key" to key)))
        val back = OlcRtc().also { assertTrue(it.parseFromLink(profile.exportToLink())) }
        assertEquals("room-01%2Fwest", back.exportToJson().string("room"))
        val resolver = OlcRtc()
        assertTrue(resolver.parseFromJson(app.rawline.mobile.outbound.json.jsonObjectOf("provider" to "wbstream", "transport" to "vp8channel", "room" to "room-01", "key" to key, "dns" to "192.0.2.53:53")))
        assertEquals("", resolver.exportToLink())
        assertTrue(OlcRtc().parseFromLink("OLCRTC://wbstream?vp8channel@room-01#$key"))
        assertTrue(OlcRtc().parseFromLink("olcrtc://wbstream?vp8channel<fps=30> @room-01#$key"))
    }
}
