package com.lagradost.cloudstream3.utils.downloader

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

internal object TrackMuxer {
    private const val SAMPLE_BUFFER_SIZE = 8 * 1024 * 1024

    private class Track(
        val extractor: MediaExtractor,
        val muxerIndex: Int,
    ) {
        val sampleTimeUs: Long get() = extractor.sampleTime
    }

    @Throws(IOException::class)
    fun mux(videoFile: File, audioFile: File, output: File) {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            videoExtractor.setDataSource(videoFile.path)
            audioExtractor.setDataSource(audioFile.path)

            val tracks = listOf(
                Track(videoExtractor, muxer.addTrack(videoExtractor.selectTrack("video/"))),
                Track(audioExtractor, muxer.addTrack(audioExtractor.selectTrack("audio/"))),
            )
            val startTimeUs = tracks.minOf { it.sampleTimeUs }

            muxer.start()
            copySamples(tracks, muxer, startTimeUs)
            muxer.stop()
        } finally {
            muxer.release()
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private fun MediaExtractor.selectTrack(mimePrefix: String): MediaFormat {
        for (index in 0 until trackCount) {
            val format = getTrackFormat(index)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true) {
                selectTrack(index)
                return format
            }
        }
        throw IOException("No $mimePrefix track found")
    }

    private fun copySamples(tracks: List<Track>, muxer: MediaMuxer, startTimeUs: Long) {
        val buffer = ByteBuffer.allocate(SAMPLE_BUFFER_SIZE)
        val info = MediaCodec.BufferInfo()

        while (true) {
            val track = tracks
                .filter { it.sampleTimeUs >= 0 }
                .minByOrNull { it.sampleTimeUs } ?: break

            info.set(
                0,
                track.extractor.readSampleData(buffer, 0),
                track.sampleTimeUs - startTimeUs,
                track.extractor.sampleFlags
            )
            muxer.writeSampleData(track.muxerIndex, buffer, info)
            track.extractor.advance()
        }
    }
}
