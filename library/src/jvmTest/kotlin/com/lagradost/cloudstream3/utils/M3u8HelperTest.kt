package com.lagradost.cloudstream3.utils

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class M3u8HelperTest {
    private lateinit var server: HttpServer
    private lateinit var host: String
    private val requestedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val segment = ByteArray(256) { (it or 0x80).toByte() }
    private val secretKey = ByteArray(16) { it.toByte() }
    private val explicitIv = ByteArray(16) { (it + 1).toByte() }
    private val sequenceIv = ByteArray(16).also { it[15] = 5 }
    private val clearData = ByteArray(300) { (it * 7).toByte() }

    private fun encrypt(data: ByteArray, iv: ByteArray): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(secretKey, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    @BeforeTest
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        host = "127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requestedPaths += path
            val body = when (path) {
                "/a/b/index.m3u8" -> playlist(key = null).encodeToByteArray()
                "/a/b/encrypted.m3u8" -> playlist(key = "/keys/k.bin").encodeToByteArray()
                "/a/b/seg0.ts", "/root/seg1.ts", "/proto/seg2.ts" -> segment
                "/keys/k.bin" -> secretKey
                "/a/b/explicit-iv.m3u8" -> encryptedPlaylist(
                    "#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k.bin\",IV=0x0102030405060708090A0B0C0D0E0F10"
                ).encodeToByteArray()
                "/a/b/sequence-iv.m3u8" -> encryptedPlaylist(
                    "#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-KEY:METHOD=AES-128,URI=\"/keys/k.bin\""
                ).encodeToByteArray()
                "/a/b/explicit.ts" -> encrypt(clearData, explicitIv)
                "/a/b/sequence.ts" -> encrypt(clearData, sequenceIv)
                "/a/b/master.m3u8" -> masterPlaylist().encodeToByteArray()
                "/a/b/video.m3u8", "/a/b/audio.m3u8" -> playlist(key = null).encodeToByteArray()
                else -> null
            }
            val bytes = body ?: "404 not found".encodeToByteArray()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
    }

    private fun playlist(key: String?): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        if (key != null) appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"$key\"")
        appendLine("#EXTINF:10.0,")
        appendLine("seg0.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("/root/seg1.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("//$host/proto/seg2.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    private fun encryptedPlaylist(keyLines: String): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        appendLine(keyLines)
        appendLine("#EXTINF:10.0,")
        appendLine(if ("IV=" in keyLines) "explicit.ts" else "sequence.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    private fun masterPlaylist(): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Italian\",DEFAULT=YES,LANGUAGE=\"ita\",URI=\"audio.m3u8\"")
        appendLine("#EXT-X-STREAM-INF:BANDWIDTH=1800000,CODECS=\"avc1.64001f,mp4a.40.2\",RESOLUTION=1280x720,AUDIO=\"audio\"")
        appendLine("video.m3u8")
    }

    @Test
    fun hslLazyDecryptsSegmentsWithExplicitIv() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/explicit-iv.m3u8"),
            requireAudio = false,
        )

        assertContentEquals(clearData, data.resolveLink(0))
    }

    @Test
    fun hslLazyDerivesIvFromMediaSequence() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/sequence-iv.m3u8"),
            requireAudio = false,
        )

        assertContentEquals(clearData, data.resolveLink(0))
    }

    @Test
    fun hslLazyTracksKeepsSeparateAudio() = runBlocking {
        val tracks = M3u8Helper2.hslLazyTracks(M3u8Helper.M3u8Stream("http://$host/a/b/master.m3u8"))

        assertEquals(3, tracks.video.size)
        assertEquals(3, assertNotNull(tracks.audio).size)
        assertTrue("/a/b/audio.m3u8" in requestedPaths, "requested: $requestedPaths")
    }

    @Test
    fun hslLazyResolvesSegmentUrlsAgainstPlaylistUrl() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/index.m3u8?token=abc"),
            requireAudio = false,
        )

        assertEquals(
            listOf(
                "http://$host/a/b/seg0.ts",
                "http://$host/root/seg1.ts",
                "http://$host/proto/seg2.ts",
            ),
            data.allTsLinks.map { it.url },
        )
        for (index in 0 until data.size) {
            assertContentEquals(segment, data.resolveLink(index))
        }
    }

    @Test
    fun hslLazyResolvesKeyUrlAgainstPlaylistUrl() = runBlocking {
        M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/encrypted.m3u8"),
            requireAudio = false,
        )

        assertTrue("/keys/k.bin" in requestedPaths, "requested: $requestedPaths")
    }
}
