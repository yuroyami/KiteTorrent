package io.github.yuroyami.kitetorrent

import io.github.yuroyami.kitetorrent.alert.TrackerErrorAlert
import io.github.yuroyami.kitetorrent.alert.TrackerReplyAlert
import io.github.yuroyami.kitetorrent.alert.UrlSeedAlert
import io.github.yuroyami.kitetorrent.alert.redactUrl
import io.github.yuroyami.kitetorrent.alert.redactUrls
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RedactionTest {
    @Test
    fun only_the_host_of_a_url_is_shown() {
        assertEquals("https://t.example/...", redactUrl("https://t.example/5ecre7/announce"))
        assertEquals("http://t.example:8080/...", redactUrl("http://t.example:8080?passkey=5ecre7"))
        assertEquals("udp://t.example:1337", redactUrl("udp://t.example:1337"))
        assertEquals("udp://t.example:1337", redactUrl("udp://t.example:1337/"))
        assertEquals("http://[2001:db8::1]:80/...", redactUrl("http://[2001:db8::1]:80/announce"))
        assertEquals("http://t.example/...", redactUrl("http://user:5ecre7@t.example/x"))
    }

    @Test
    fun a_strange_url_shows_less_and_not_more() {
        for (url in listOf(
            "http://user:5ecre7/word@t.example/x", "5ecre7", "http://5ecre7:word", "http:///5ecre7", "http://?5ecre7", "http://[5ecre7", "",
        )) {
            assertFalse("5ecre7" in redactUrl(url), url)
        }
    }

    @Test
    fun urls_inside_a_message_are_cut() {
        assertEquals(
            "timeout [url=https://t.example/... 30 s] from http://b.example/...",
            redactUrls("timeout [url=https://t.example/5ecre7, 30 s] from http://b.example/a?5ecre7"),
        )
        assertEquals("nothing here", redactUrls("nothing here"))
        assertEquals("bad: http://t.example/... again", redactUrls("bad: http://t.example/a b?5ecre7 again", "http://t.example/a b?5ecre7"))
    }

    @Test
    fun a_url_is_found_wherever_it_begins() {
        assertEquals("(http://t.example/...", redactUrls("(http://t.example/5ecre7"))
        assertEquals("1http://t.example/...", redactUrls("1http://t.example/5ecre7"))
        assertEquals("http:// 1://x ://y a+b-c.1://z", redactUrls("http:// 1://x ://y a+b-c.1://z"))
        assertEquals("http://a/...", redactUrls("http://a/://b://5ecre7"))
    }

    /** A search that begins anew at every letter takes hours for these. */
    @Test
    fun a_long_text_takes_no_longer_than_its_length() {
        for (text in listOf("a".repeat(1_000_000), "1".repeat(1_000_000), "://".repeat(300_000), "://1".repeat(250_000), "a:/".repeat(300_000))) {
            assertEquals(text, redactUrls(text))
        }
    }

    @Test
    fun a_passkey_that_the_server_repeats_is_cut_too() {
        assertEquals("unknown key ...", redactUrls("unknown key 0123456789", "http://t.example/0123456789/announce"))
        assertEquals("unknown key ...", redactUrls("unknown key 0123456789", "http://t.example/announce.php?passkey=0123456789&x=1"))
        assertEquals("cannot announce", redactUrls("cannot announce", "http://t.example/announce"))
    }

    @Test
    fun printing_an_alert_does_not_give_the_passkey_away() {
        val url = "https://t.example/5ecre7/announce"
        for (alert in listOf(
            TrackerErrorAlert("t", null, url, "", 1, "no answer"), TrackerReplyAlert("t", null, url, "", 3), UrlSeedAlert("t", null, url, "no answer"),
        )) {
            assertFalse("5ecre7" in alert.message(), alert.message())
            assertFalse("5ecre7" in alert.toString(), alert.toString())
        }
        assertEquals(url, TrackerReplyAlert("t", null, url, "", 3).trackerUrl, "the application still has to know which tracker it is")
    }
}
