package com.lagradost.cloudstream3.utils

internal object HlsMediaPlaylistParser {
    private const val AES_128 = "AES-128"
    private const val IV_HEX_LENGTH = 32
    private val ATTRIBUTE_REGEX = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    class Key(val uri: String, val iv: ByteArray?)

    class Segment(
        val uri: String,
        val duration: Double?,
        val byteRange: LongRange?,
        val key: Key?,
        val sequence: Long,
    )

    class Playlist(
        val initSegment: Segment?,
        val segments: List<Segment>,
    )

    fun parse(text: String): Playlist {
        var mediaSequence = 0L
        var key: Key? = null
        var initSegment: Segment? = null
        var pendingDuration: Double? = null
        var pendingRange: LongRange? = null
        var hasPendingSegment = false
        var nextRangeOffset = 0L
        val segments = mutableListOf<Segment>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() -> Unit

                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }

                line.startsWith("#EXT-X-KEY:") -> key = parseKey(line)

                line.startsWith("#EXT-X-MAP:") -> {
                    val attributes = parseAttributes(line)
                    val uri = attributes["URI"] ?: continue
                    check(initSegment == null || initSegment.uri == uri) {
                        "Multiple initialization segments are not supported"
                    }
                    val range = attributes["BYTERANGE"]?.let { parseByteRange(it, 0L) }
                    initSegment = Segment(uri, null, range, key, mediaSequence)
                }

                line.startsWith("#EXTINF:") -> {
                    hasPendingSegment = true
                    pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    pendingRange = parseByteRange(line.substringAfter(':'), nextRangeOffset)
                    nextRangeOffset = pendingRange.last + 1
                }

                line.startsWith("#") -> Unit

                hasPendingSegment -> {
                    segments += Segment(
                        uri = line,
                        duration = pendingDuration,
                        byteRange = pendingRange,
                        key = key,
                        sequence = mediaSequence + segments.size,
                    )
                    hasPendingSegment = false
                    pendingDuration = null
                    pendingRange = null
                }
            }
        }

        return Playlist(initSegment, segments)
    }

    fun parseIv(value: String): ByteArray {
        val hex = value.removePrefix("0x").removePrefix("0X")
        require(hex.length in 1..IV_HEX_LENGTH) { "Invalid IV: $value" }
        return hex.padStart(IV_HEX_LENGTH, '0')
            .chunked(2) { it.toString().toInt(16).toByte() }
            .toByteArray()
    }

    fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        for (i in 0 until Long.SIZE_BYTES) {
            iv[iv.lastIndex - i] = (sequence ushr (Byte.SIZE_BITS * i)).toByte()
        }
        return iv
    }

    private fun parseKey(line: String): Key? {
        val attributes = parseAttributes(line)
        return when (val method = attributes["METHOD"]) {
            null, "NONE" -> null
            AES_128 -> Key(
                uri = checkNotNull(attributes["URI"]) { "Encryption key has no URI" },
                iv = attributes["IV"]?.let(::parseIv),
            )

            else -> throw IllegalStateException("Unsupported encryption method: $method")
        }
    }

    private fun parseAttributes(line: String): Map<String, String> =
        ATTRIBUTE_REGEX.findAll(line.substringAfter(':')).associate {
            it.groupValues[1] to it.groupValues[2].removeSurrounding("\"")
        }

    private fun parseByteRange(value: String, defaultOffset: Long): LongRange {
        val length = value.substringBefore('@').trim().toLong()
        val offset = value.substringAfter('@', "").trim().toLongOrNull() ?: defaultOffset
        return offset until offset + length
    }
}
