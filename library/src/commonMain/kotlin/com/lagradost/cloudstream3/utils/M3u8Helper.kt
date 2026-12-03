package com.lagradost.cloudstream3.utils

import com.lagradost.api.Log
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.pow

/** backwards api surface */
class M3u8Helper {
    companion object {
        suspend fun generateM3u8(
            source: String,
            streamUrl: String,
            referer: String,
            quality: Int? = null,
            headers: Map<String, String> = mapOf(),
            name: String = source
        ): List<ExtractorLink> {
            return M3u8Helper2.generateM3u8(source, streamUrl, referer, quality, headers, name)
        }
    }


    data class M3u8Stream(
        val streamUrl: String,
        val quality: Int? = null,
        val headers: Map<String, String> = mapOf()
    )

    suspend fun m3u8Generation(m3u8: M3u8Stream, returnThis: Boolean? = true): List<M3u8Stream> {
        return M3u8Helper2.m3u8Generation(m3u8, returnThis ?: true)
    }
}


object M3u8Helper2 {
    private val TAG = "M3u8Helper"

    private const val AES_KEY_SIZE = 16

    private val aesCbc = CryptographyProvider.Default.get(AES.CBC)

    suspend fun generateM3u8(
        source: String,
        streamUrl: String,
        referer: String,
        quality: Int? = null,
        headers: Map<String, String> = mapOf(),
        name: String = source
    ): List<ExtractorLink> {
        return m3u8Generation(
            M3u8Helper.M3u8Stream(
                streamUrl = streamUrl,
                quality = quality,
                headers = headers,
            ), true
        )
            .map { stream ->
                newExtractorLink(
                    source,
                    name = name,
                    stream.streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.quality = stream.quality ?: Qualities.Unknown.value
                    this.headers = stream.headers
                }
            }
    }

    private val QUALITY_REGEX =
        Regex("""#EXT-X-STREAM-INF:(?:(?:.*?(?:RESOLUTION=\d+x(\d+)).*?\s+(.*))|(?:.*?\s+(.*)))""")
    private val TS_EXTENSION_REGEX =
        Regex("""#EXTINF:(([0-9]*[.])?[0-9]+|).*\n(.+?\n)""") // fuck it we ball, who cares about the type anyways

    private fun absoluteExtensionDetermination(url: String): String? {
        val split = url.split("/")
        val gg: String = split[split.size - 1].split("?")[0]
        return if (gg.contains(".")) {
            gg.split(".").ifEmpty { null }?.last()
        } else null
    }

    private fun toBytes16Big(n: Int): ByteArray {
        return ByteArray(16) {
            val fixed = n / 256.0.pow((15 - it))
            (maxOf(0, fixed.toInt()) % 256).toByte()
        }
    }

    private fun defaultIv(index: Int): ByteArray {
        return toBytes16Big(index + 1)
    }

    fun getDecrypted(
        secretKey: ByteArray,
        data: ByteArray,
        iv: ByteArray = byteArrayOf(),
        index: Int,
    ): ByteArray {
        return decrypt(secretKey, data, if (iv.isEmpty()) defaultIv(index) else iv)
    }

    @OptIn(DelicateCryptographyApi::class)
    private fun decrypt(secretKey: ByteArray, data: ByteArray, iv: ByteArray): ByteArray {
        val aesKey = aesCbc.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, secretKey)
        return aesKey.cipher(padding = true).decryptWithIvBlocking(iv, data)
    }

    private fun getParentLink(url: String): String {
        val split = url.split("/").toMutableList()
        split.removeAt(split.lastIndex)
        return split.joinToString("/")
    }

    private fun isNotCompleteUrl(url: String): Boolean {
        return !url.startsWith("https://") && !url.startsWith("http://")
    }

    /** Resolves a playlist entry against the playlist url, as done for variants in [HlsPlaylistParser] */
    private fun resolveUrl(playlistUrl: String, url: String): String {
        return if (isNotCompleteUrl(url)) {
            HlsPlaylistParser.UrlUtil.resolveToUrl(playlistUrl, url).toString()
        } else {
            url
        }
    }

    @Throws
    suspend fun m3u8Generation(
        m3u8: M3u8Helper.M3u8Stream,
        returnThis: Boolean = true
    ): List<M3u8Helper.M3u8Stream> {
        val list = mutableListOf<M3u8Helper.M3u8Stream>()
        val response = app.get(m3u8.streamUrl, headers = m3u8.headers, verify = false).text
        val parsed = HlsPlaylistParser.parse(m3u8.streamUrl, response)

        var anyFound = false
        if (parsed != null) {
            for (video in parsed.variants) {
                // The m3u8 should not be split it that causes a loss of audio, however this can not be done reliably
                // Therefore that should be figured out on the extension level, so only "trick play" is checked for
                if (video.isTrickPlay()) {
                    //println("Denied m3u8Generation, isTrickPlay = ${video.isTrickPlay()} containsAudio = ${video.containsAudio()}, codec = ${video.format.codecs}, url = ${video.url}")
                    continue
                }

                anyFound = true
                val quality = video.format.height
                list.add(
                    M3u8Helper.M3u8Stream(
                        streamUrl = video.url.toString(),
                        quality = if (quality > 0) quality else null,
                        headers = m3u8.headers
                    )
                )
            }
        }

        // If it is not a "Master Playlist", or if it does not contain any playable "Media Playlist" or if it should return itself
        if (parsed == null || !anyFound || returnThis) {
            // Only include it if is a "Media Playlist" (any TS files are found), or if it is a "Master Playlist" (parsing is non null)
            if (parsed != null || TS_EXTENSION_REGEX.containsMatchIn(response)) {
                list += m3u8
            } else {
                Log.i(TAG, "M3u8 Playlist is not a \"Master Playlist\" nor a \"Media Playlist\". Removing this link as it is invalid and will not open in player: ${m3u8.streamUrl}")
            }
        }

        return list
    }

    class SegmentEncryption(
        val key: ByteArray,
        val iv: ByteArray,
    )

    data class TsLink(
        val url: String,
        val time: Double?,
        val byteRange: LongRange? = null,
        val encryption: SegmentEncryption? = null,
    )

    data class LazyHlsDownloadData(
        val allTsLinks: List<TsLink>,
        val relativeUrl: String,
        val headers: Map<String, String>,
        val initSegment: TsLink? = null,
    ) {

        val size get() = allTsLinks.size

        val isEncrypted get() = allTsLinks.any { it.encryption != null }

        suspend fun resolveLinkWhileSafe(
            index: Int,
            tries: Int = 3,
            failDelay: Long = 3000,
            condition: (() -> Boolean)
        ): ByteArray? {
            for (i in 0 until tries) {
                if (!condition()) return null

                try {
                    val out = resolveLink(index)
                    return if (condition()) out else null
                } catch (e: IllegalArgumentException) {
                    return null
                } catch (e: CancellationException) {
                    return null
                } catch (t: Throwable) {
                    delay(failDelay)
                }
            }
            return null
        }

        suspend fun resolveLinkSafe(
            index: Int,
            tries: Int = 3,
            failDelay: Long = 3000
        ): ByteArray? {
            for (i in 0 until tries) {
                try {
                    return resolveLink(index)
                } catch (e: IllegalArgumentException) {
                    return null
                } catch (e: CancellationException) {
                    return null
                } catch (t: Throwable) {
                    delay(failDelay)
                }
            }
            return null
        }

        @Throws
        suspend fun resolveLink(index: Int): ByteArray {
            if (index < 0 || index >= size) throw IllegalArgumentException("index must be in the bounds of the ts")
            return resolve(allTsLinks[index])
        }

        @Throws
        suspend fun resolveInitSegment(): ByteArray? = initSegment?.let { resolve(it) }

        private suspend fun resolve(ts: TsLink): ByteArray {
            val range = ts.byteRange
            val requestHeaders = if (range == null) {
                headers
            } else {
                headers + ("Range" to "bytes=${range.first}-${range.last}")
            }

            val tsResponse = app.get(ts.url, headers = requestHeaders, verify = false)
            val body = tsResponse.body
            val tsData = body.bytes()
            body.close()
            if (tsData.isEmpty()) throw ErrorLoadingException("no data")

            // Some sources respond with "error 404" or similar, this checks for small responses that
            // looks like ASCII
            if (tsData.size < 128 && tsData.all { it >= 0 }) throw ErrorLoadingException("ASCII found instead of data")

            if (range != null && tsData.size.toLong() != range.last - range.first + 1) {
                throw ErrorLoadingException("Byte range was not honored")
            }

            return ts.encryption?.let { decrypt(it.key, tsData, it.iv) } ?: tsData
        }
    }

    // Sort by pixels, while this normally is a bad idea if one is -1,
    // in the m3u8 parsing must contains both or neither, so NO_VALUE => 1
    // Tie break on averageBitrate
    private fun List<HlsPlaylistParser.Variant>.pick(selectBest: Boolean): HlsPlaylistParser.Variant {
        val score = { variant: HlsPlaylistParser.Variant ->
            (variant.format.width * variant.format.height).toLong() * 1000L + variant.format.averageBitrate.toLong()
        }
        return if (selectBest) maxBy(score) else minBy(score)
    }

    class HlsTracks(
        val video: LazyHlsDownloadData,
        val audio: LazyHlsDownloadData?,
    )

    /** Like [hslLazy], but keeps the audio as its own track when the best video has none inside it */
    @Throws
    suspend fun hslLazyTracks(
        playlistStream: M3u8Helper.M3u8Stream,
        selectBest: Boolean = true,
    ): HlsTracks {
        val playlistResponse =
            app.get(playlistStream.streamUrl, headers = playlistStream.headers, verify = false).text

        val parsed = HlsPlaylistParser.parse(playlistStream.streamUrl, playlistResponse)
            ?: return HlsTracks(hslLazy(playlistStream, selectBest, requireAudio = false), null)

        val variant = parsed.variants
            .filter { !it.isTrickPlay() }
            .ifEmpty { throw IllegalStateException("M3u8 contains no video") }
            .pick(selectBest)

        val renditions = parsed.audios.filter { it.groupId == variant.audioGroupId }
        val audio = renditions.firstOrNull { it.isDefault } ?: renditions.firstOrNull()

        fun streamOf(url: String, quality: Int? = null) =
            M3u8Helper.M3u8Stream(url, quality, playlistStream.headers)

        val quality = variant.format.height
        return HlsTracks(
            video = hslLazy(
                streamOf(variant.url.toString(), if (quality > 0) quality else null),
                selectBest,
                requireAudio = false,
            ),
            audio = audio?.url?.let { hslLazy(streamOf(it.toString()), selectBest, requireAudio = false) },
        )
    }

    @Throws
    suspend fun hslLazy(
        playlistStream: M3u8Helper.M3u8Stream,
        selectBest: Boolean = true,
        requireAudio: Boolean,
        depth: Int = 3,
    ): LazyHlsDownloadData {
        // Allow nesting, but not too much:
        // Master Playlist (different videos)
        // -> Media Playlist (different qualities of the same video)
        // -> Media Segments (ts files of a single video)
        if (depth < 0) {
            throw IllegalArgumentException()
        }

        val playlistResponse =
            app.get(
                playlistStream.streamUrl,
                headers = playlistStream.headers,
                verify = false
            ).text

        val parsed = HlsPlaylistParser.parse(playlistStream.streamUrl, playlistResponse)
        if (parsed != null) {
            // find first with no audio group if audio is required, as otherwise muxing is required
            // as m3u8 files can include separate tracks for dubs/subs
            val variants = if (requireAudio) {
                parsed.variants.filter { it.isPlayableStandalone(parsed) }
            } else {
                parsed.variants.filter { !it.isTrickPlay() }
            }

            if (variants.isEmpty()) {
                throw IllegalStateException(
                    if (requireAudio) "M3u8 contains no video with audio"
                    else "M3u8 contains no video"
                )
            }

            // M3u8 can also include different camera angles (parsed.videos) for the same quality
            // but here the default is used
            val bestVideo = variants.pick(selectBest)

            val quality = bestVideo.format.height
            return hslLazy(
                playlistStream = M3u8Helper.M3u8Stream(
                    bestVideo.url.toString(),
                    if (quality > 0) quality else null,
                    playlistStream.headers
                ),
                selectBest = selectBest,
                requireAudio = requireAudio,
                depth = depth - 1
            )
        }

        // This is already a "Media Segments" file
        val playlist = HlsMediaPlaylistParser.parse(playlistResponse)
        if (playlist.segments.isEmpty()) throw IllegalStateException("M3u8 must contains TS files")

        val keys = mutableMapOf<String, ByteArray>()
        suspend fun toTsLink(segment: HlsMediaPlaylistParser.Segment): TsLink {
            val encryption = segment.key?.let { key ->
                val keyUrl = resolveUrl(playlistStream.streamUrl, key.uri)
                val secretKey = keys.getOrPut(keyUrl) {
                    val body = app.get(keyUrl, headers = playlistStream.headers, verify = false).body
                    val bytes = body.bytes()
                    body.close()
                    if (bytes.size != AES_KEY_SIZE) throw ErrorLoadingException("Invalid encryption key")
                    bytes
                }
                SegmentEncryption(secretKey, key.iv ?: HlsMediaPlaylistParser.sequenceIv(segment.sequence))
            }

            return TsLink(
                url = resolveUrl(playlistStream.streamUrl, segment.uri),
                time = segment.duration,
                byteRange = segment.byteRange,
                encryption = encryption,
            )
        }

        return LazyHlsDownloadData(
            allTsLinks = playlist.segments.map { toTsLink(it) },
            relativeUrl = getParentLink(playlistStream.streamUrl),
            headers = playlistStream.headers,
            initSegment = playlist.initSegment?.let { toTsLink(it) },
        )
    }
}
