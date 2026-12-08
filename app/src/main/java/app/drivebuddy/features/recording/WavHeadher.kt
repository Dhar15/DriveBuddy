package app.drivebuddy.features.recording

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The 44-byte header of a mono, 16-bit WAV file. Pure Kotlin, so it is unit-tested. */
object WavHeader {
    const val SIZE = 44

    fun build(dataBytes: Long, sampleRate: Int): ByteArray =
        ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + dataBytes).toInt())
            put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1) // PCM, mono
            putInt(sampleRate); putInt(sampleRate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(dataBytes.toInt())
        }.array()
}