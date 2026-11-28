package ams.substrate.transfer

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal 16-bit PCM mono WAV reader/writer, for offline testing and demos. */
object Wav {
    fun write(samples: FloatArray, rate: Int = 48_000): ByteArray {
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) data.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + samples.size * 2); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1); h.putInt(rate)
        h.putInt(rate * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(samples.size * 2)
        val o = ByteArrayOutputStream()
        o.write(h.array()); o.write(data.array())
        return o.toByteArray()
    }

    /** Returns (samples of the first channel, sample rate). Supports 16-bit PCM and 32-bit float. */
    fun read(bytes: ByteArray): Pair<FloatArray, Int> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
        var pos = 12
        var channels = 1; var rate = 48_000; var bits = 16; var format = 1
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = b.getInt(pos + 4)
            val body = pos + 8
            if (id == "fmt ") {
                format = b.getShort(body).toInt()
                channels = b.getShort(body + 2).toInt()
                rate = b.getInt(body + 4)
                bits = b.getShort(body + 14).toInt()
            } else if (id == "data") {
                val frameBytes = channels * bits / 8
                val n = minOf(len, bytes.size - body) / frameBytes
                val out = FloatArray(n)
                for (i in 0 until n) {
                    val p = body + i * frameBytes
                    out[i] = when {
                        bits == 16 -> b.getShort(p) / 32768f
                        bits == 32 && format == 3 -> b.getFloat(p)
                        bits == 32 -> b.getInt(p) / 2147483648f
                        bits == 8 -> ((bytes[p].toInt() and 0xFF) - 128) / 128f
                        else -> error("unsupported WAV format")
                    }
                }
                return out to rate
            }
            pos = body + len + (len and 1)
        }
        error("WAV has no data chunk")
    }
}
