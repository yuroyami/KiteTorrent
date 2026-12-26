package io.github.yuroyami.kitetorrent.peer

import io.github.yuroyami.kitetorrent.PeerId
import io.github.yuroyami.kitetorrent.generatePeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Tests for [identifyClient] / [parseClientInfo], the port of libtorrent's
 * `identify_client` (src/identify_client.cpp).
 *
 * The seven authoritative golden vectors come straight from libtorrent's own
 * `test/test_identify_client.cpp`:
 *
 *     "-AZ123B-..........." -> "Azureus 1.2.3.11"
 *     "-AZ1230-..........." -> "Azureus 1.2.3"
 *     "S123--.............." -> "Shadow 1.2.3"
 *     "S\1\2\3....\0........" -> "Shadow 1.2.3"
 *     "M1-2-3--..........." -> "Mainline 1.2.3"
 *     "\0 * 12 + ........"  -> "Generic"
 *     "-xx1230-..........." -> "xx 1.2.3"
 *
 * libtorrent's `peer_id(char const*)` is a raw 20-byte memcpy (0-terminators are
 * NOT treated as string ends), so each id below is built as an explicit 20-byte
 * array to reproduce the exact buffer, including embedded NULs.
 */
class IdentifyClientTest {

    // -------------------------------------------------------------------------
    // helpers: build a 20-byte peer-id from an ASCII prefix + filler/explicit tail
    // -------------------------------------------------------------------------

    /** A 20-byte peer-id whose first chars are [prefix] (ASCII) and the rest are [fill]. */
    private fun pid(prefix: String, fill: Char = '.'): PeerId {
        val b = ByteArray(20) { fill.code.toByte() }
        for (i in prefix.indices) b[i] = prefix[i].code.toByte()
        return PeerId.of(b)
    }

    /** A 20-byte peer-id from an explicit list of unsigned byte values (must be 20). */
    private fun pidBytes(vararg bytes: Int): PeerId {
        require(bytes.size == 20) { "peer-id must be 20 bytes, was ${bytes.size}" }
        return PeerId.of(ByteArray(20) { bytes[it].toByte() })
    }

    // -------------------------------------------------------------------------
    // libtorrent's own golden vectors (test/test_identify_client.cpp)
    // -------------------------------------------------------------------------

    @Test
    fun azureusWithLetterTag() {
        // tag char 'B' -> decode_digit -> 'B'-'A'+10 = 11
        assertEquals("Azureus 1.2.3.11", identifyClient(pid("-AZ123B-")))
    }

    @Test
    fun azureusWithZeroTagOmitsTag() {
        // tag 0 is not rendered
        assertEquals("Azureus 1.2.3", identifyClient(pid("-AZ1230-")))
    }

    @Test
    fun shadowDashDashStyle() {
        // "S123--" : base-36 digits up to the "--" at offset 4
        assertEquals("Shadow 1.2.3", identifyClient(pid("S123--")))
    }

    @Test
    fun shadowRawByteStyle() {
        // "S\1\2\3....\0..........." : raw version bytes, requires byte 8 == 0
        // S, 1, 2, 3, '.','.','.','.', \0, then 11 dots
        val id = pidBytes(
            'S'.code, 1, 2, 3,
            '.'.code, '.'.code, '.'.code, '.'.code,
            0,
            '.'.code, '.'.code, '.'.code, '.'.code, '.'.code,
            '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code,
        )
        assertEquals("Shadow 1.2.3", identifyClient(id))
    }

    @Test
    fun mainlineStyle() {
        // "M1-2-3--" then dots. byte 8 ('.') is non-zero, which is what makes the
        // shadow parser bail and lets the mainline parser win.
        assertEquals("Mainline 1.2.3", identifyClient(pid("M1-2-3--")))
    }

    @Test
    fun first12ZerosIsGeneric() {
        // 12 zero bytes followed by 8 dots
        val id = pidBytes(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code,
        )
        assertEquals("Generic", identifyClient(id))
    }

    @Test
    fun unknownAzureusCodeFallsBackToRawCode() {
        // "-xx1230-" : code "xx" is not in the table -> the raw two-letter code
        assertEquals("xx 1.2.3", identifyClient(pid("-xx1230-")))
    }

    // -------------------------------------------------------------------------
    // assignment-requested vectors
    // -------------------------------------------------------------------------

    @Test
    fun uTorrent() {
        // "-UT2210-" : UT -> uTorrent, 2.2.1 (third slot is a single char '1'; tag '0' omitted)
        assertEquals("uTorrent 2.2.1", identifyClient(pid("-UT2210-")))
    }

    @Test
    fun libtorrentUppercaseLT() {
        // libtorrent's OWN code is uppercase "LT". "-LT0D60-": minor 'D' -> 13.
        assertEquals("libtorrent 0.13.6", identifyClient(pid("-LT0D60-")))
    }

    @Test
    fun lowercaseLtIsRTorrent() {
        // Faithful to libtorrent's table: lowercase "lt" -> rTorrent, NOT libtorrent.
        // (rTorrent stamps "-lt....-"; libtorrent uses "-LT....-".)
        assertEquals("rTorrent 0.13.6", identifyClient(pid("-lt0D60-")))
    }

    @Test
    fun mainlineFiveZeroZero() {
        // "M5-0-0--" : the classic Mainline 5.0.0. byte 8 must be non-zero so the
        // shadow parser doesn't grab it first.
        assertEquals("Mainline 5.0.0", identifyClient(pid("M5-0-0--")))
    }

    @Test
    fun ourOwnPeerIdIsNotThatOfKTorrent() {
        assertEquals("KiteTorrent", identifyClient(generatePeerId()).substringBefore(' '))
        assertEquals("KTorrent 1.2.3", identifyClient(pid("-KT1230-")))
    }

    @Test
    fun qBittorrent() {
        // lowercase-leading two-letter code "qB"
        assertEquals("qBittorrent 4.5.0", identifyClient(pid("-qB4500-")))
    }

    // -------------------------------------------------------------------------
    // special / non-standard cases
    // -------------------------------------------------------------------------

    @Test
    fun allZerosIsUnknown() {
        assertEquals("Unknown", identifyClient(PeerId.of(ByteArray(20))))
    }

    @Test
    fun bitCometExbc() {
        // generic mapping: "exbc" at offset 0 -> "BitComet"
        assertEquals("BitComet", identifyClient(pid("exbcAB")))
    }

    @Test
    fun xbt() {
        // generic mapping: "XBT" at offset 0
        assertEquals("XBT", identifyClient(pid("XBT054")))
    }

    @Test
    fun opera() {
        // generic mapping: "OP" at offset 0
        assertEquals("Opera", identifyClient(pid("OP1020")))
    }

    @Test
    fun bitSpiritOffsetTwo() {
        // generic mapping: "BS" at offset 2
        assertEquals("BitSpirit", identifyClient(pid("\u0000\u0000BS")))
    }

    @Test
    fun bitsOnWheels() {
        // special case: "-BOW" with byte 7 == '-' -> "Bits on Wheels " + bytes 4..6
        assertEquals("Bits on Wheels A0B", identifyClient(pid("-BOWA0B-")))
    }

    @Test
    fun eXeem() {
        // special case: "eX" -> "eXeem ('" + bytes 2..13 + "')"
        // "eXAAAAAAAAAAAA" -> user = "AAAAAAAAAAAA" (12 chars from index 2..13)
        val id = pid("eXAAAAAAAAAAAA")
        assertEquals("eXeem ('AAAAAAAAAAAA')", identifyClient(id))
    }

    @Test
    fun experimental321b2() {
        // 12 zeros, then byte 12 == 0x97
        val id = pidBytes(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            0x97, 0, 0, 0, 0, 0, 0, 0,
        )
        assertEquals("Experimental 3.2.1b2", identifyClient(id))
    }

    @Test
    fun unknownRendersPrintableBytes() {
        // A peer-id that matches no style. Use a non-printable byte to confirm it's
        // shown as '.'. "ZZ" prefix is not '-', not a known generic; lead 'Z' is
        // alpha so shadow is tried but bytes won't satisfy it; mainline needs the
        // dash layout. We force the fallthrough with a deliberately odd buffer.
        val id = pidBytes(
            '!'.code, 0x01, '#'.code, '$'.code, '%'.code, '^'.code, '&'.code, '*'.code,
            'a'.code, 'b'.code, 'c'.code, 'd'.code, 'e'.code, 'f'.code, 'g'.code, 'h'.code,
            'i'.code, 'j'.code, 'k'.code, 'l'.code,
        )
        // byte 1 (0x01) is non-printable -> rendered as '.'
        assertEquals("Unknown [!.#\$%^&*abcdefghijkl]", identifyClient(id))
    }

    // -------------------------------------------------------------------------
    // parseClientInfo (structured: client_fingerprint)
    // -------------------------------------------------------------------------

    @Test
    fun parseAzureusStructured() {
        val info = parseClientInfo(pid("-AZ123B-"))
        assertNotNull(info)
        assertEquals("Azureus", info.name)
        assertEquals("AZ", info.code)
        assertEquals(ClientStyle.AZUREUS, info.style)
        assertEquals(1, info.major)
        assertEquals(2, info.minor)
        assertEquals(3, info.revision)
        assertEquals(11, info.tag)
        assertEquals("Azureus 1.2.3.11", info.displayString())
    }

    @Test
    fun parseUTorrentStructured() {
        val info = parseClientInfo(pid("-UT2210-"))
        assertNotNull(info)
        assertEquals("uTorrent", info.name)
        assertEquals("UT", info.code)
        assertEquals(2, info.major)
        assertEquals(2, info.minor)
        assertEquals(1, info.revision)
        assertEquals(0, info.tag)
    }

    @Test
    fun parseMainlineStructured() {
        val info = parseClientInfo(pid("M5-0-0--"))
        assertNotNull(info)
        assertEquals("Mainline", info.name)
        assertEquals("M", info.code)
        assertEquals(ClientStyle.MAINLINE, info.style)
        assertEquals(5, info.major)
        assertEquals(0, info.minor)
        assertEquals(0, info.revision)
        assertEquals(0, info.tag)
    }

    @Test
    fun parseShadowStructured() {
        val info = parseClientInfo(pid("S123--"))
        assertNotNull(info)
        assertEquals("Shadow", info.name)
        assertEquals("S", info.code)
        assertEquals(ClientStyle.SHADOW, info.style)
        assertEquals(1, info.major)
        assertEquals(2, info.minor)
        assertEquals(3, info.revision)
    }

    @Test
    fun parseReturnsNullForGeneric() {
        // a Generic / all-special id is not one of the three structured styles
        val id = pidBytes(
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code, '.'.code,
        )
        assertNull(parseClientInfo(id))
    }

    @Test
    fun parseReturnsNullForExbc() {
        // "exbc..." is a generic-mapping name, not a structured style -> null
        assertNull(parseClientInfo(pid("exbcAB")))
    }
}
