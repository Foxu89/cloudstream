package com.lagradost.cloudstream3.utils

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HlsMediaPlaylistParserTest {
    private fun hexToBytes(hex: String) = hex.chunked(2) { it.toString().toInt(16).toByte() }.toByteArray()

    @Test
    fun parsesExplicitIvAndRelativeKeyUri() {
        val playlist = HlsMediaPlaylistParser.parse(
            """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="/storage/enc.key",IV=0x43A6D967D5C17290D98322F5C8F6660B
            #EXTINF:8.008,
            a.ts
            #EXTINF:8.008,
            b.ts
            """.trimIndent()
        )

        val key = assertNotNull(playlist.segments.first().key)
        assertEquals("/storage/enc.key", key.uri)
        assertContentEquals(hexToBytes("43A6D967D5C17290D98322F5C8F6660B"), key.iv)
        assertEquals(listOf("a.ts", "b.ts"), playlist.segments.map { it.uri })
        assertEquals(listOf(8.008, 8.008), playlist.segments.map { it.duration })
    }

    @Test
    fun parsesAttributesInAnyOrder() {
        val playlist = HlsMediaPlaylistParser.parse(
            """
            #EXT-X-KEY:KEYFORMAT="identity",IV=0x01,URI="k.key",METHOD=AES-128
            #EXTINF:4,
            a.ts
            """.trimIndent()
        )

        val key = assertNotNull(playlist.segments.single().key)
        assertEquals("k.key", key.uri)
        assertContentEquals(hexToBytes("00000000000000000000000000000001"), key.iv)
    }

    @Test
    fun sequenceNumberFollowsMediaSequence() {
        val playlist = HlsMediaPlaylistParser.parse(
            """
            #EXT-X-MEDIA-SEQUENCE:7
            #EXTINF:4,
            a.ts
            #EXTINF:4,
            b.ts
            """.trimIndent()
        )

        assertEquals(listOf(7L, 8L), playlist.segments.map { it.sequence })
        assertContentEquals(hexToBytes("00000000000000000000000000000008"), HlsMediaPlaylistParser.sequenceIv(8))
    }

    @Test
    fun methodNoneStopsEncryption() {
        val playlist = HlsMediaPlaylistParser.parse(
            """
            #EXT-X-KEY:METHOD=AES-128,URI="k.key"
            #EXTINF:4,
            a.ts
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:4,
            b.ts
            """.trimIndent()
        )

        assertNotNull(playlist.segments[0].key)
        assertNull(playlist.segments[1].key)
    }

    @Test
    fun parsesByteRangesAndInitSegment() {
        val playlist = HlsMediaPlaylistParser.parse(
            """
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="720@0"
            #EXTINF:4,
            #EXT-X-BYTERANGE:1000@720
            file.mp4
            #EXTINF:4,
            #EXT-X-BYTERANGE:500
            file.mp4
            #EXTINF:4,
            plain.mp4
            """.trimIndent()
        )

        assertEquals("init.mp4", playlist.initSegment?.uri)
        assertEquals(0L..719L, playlist.initSegment?.byteRange)
        assertEquals(720L..1719L, playlist.segments[0].byteRange)
        assertEquals(1720L..2219L, playlist.segments[1].byteRange)
        assertNull(playlist.segments[2].byteRange)
    }

    @Test
    fun toleratesWindowsLineEndings() {
        val playlist = HlsMediaPlaylistParser.parse("#EXTM3U\r\n#EXTINF:4,\r\na.ts\r\n#EXT-X-ENDLIST\r\n")

        assertEquals(listOf("a.ts"), playlist.segments.map { it.uri })
    }

    @Test
    fun rejectsUnsupportedEncryption() {
        assertFailsWith<IllegalStateException> {
            HlsMediaPlaylistParser.parse("#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"k.key\"\n#EXTINF:4,\na.ts")
        }
    }
}
