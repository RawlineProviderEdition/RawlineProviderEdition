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
}
