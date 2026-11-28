package ams.substrate.modem

import ams.substrate.dsp.Fft
import ams.substrate.modem.ModemConfig.CARRIERS
import ams.substrate.modem.ModemConfig.CP
import ams.substrate.modem.ModemConfig.FFT_SIZE
import ams.substrate.modem.ModemConfig.FIRST_BIN
import ams.substrate.modem.ModemConfig.SYMBOL
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Turns packet payloads into audio (48 kHz mono float samples in [-1, 1]). */
class Modulator {
    private val fft = Fft(FFT_SIZE)

    companion object {
        /** The preamble chirp, shared by the receiver's matched filter. */
        val chirp: FloatArray by lazy {
            val n = ModemConfig.CHIRP_LEN
            val sr = ModemConfig.SAMPLE_RATE.toDouble()
            val f0 = ModemConfig.CHIRP_F0
            val f1 = ModemConfig.CHIRP_F1
            val dur = n / sr
            val taper = n / 16
            FloatArray(n) { i ->
                val t = i / sr
                val phase = 2 * PI * (f0 * t + (f1 - f0) * t * t / (2 * dur))
                val w = when {
                    i < taper -> 0.5 - 0.5 * cos(PI * i / taper)
                    i > n - taper -> 0.5 - 0.5 * cos(PI * (n - i) / taper)
                    else -> 1.0
                }
                (ModemConfig.CHIRP_AMP * w * sin(phase)).toFloat()
            }
        }

        /** Number of OFDM payload symbols for a payload of [len] bytes. */
        fun payloadSymbols(len: Int, profile: Profile): Int {
            val coded = codedPayloadBits(len)
            return (coded + profile.codedBitsPerSymbol - 1) / profile.codedBitsPerSymbol
        }

        fun codedPayloadBits(len: Int) = 2 * ((len + 4) * 8 + Convolutional.TAIL)

        /** Total length in samples of a packet carrying [len] bytes. */
        fun packetSamples(len: Int, profile: Profile): Int =
            ModemConfig.CHIRP_LEN + ModemConfig.GAP +
                SYMBOL * (1 + ModemConfig.HEADER_SYMBOLS + payloadSymbols(len, profile)) +
                ModemConfig.TAIL_SILENCE

        internal const val HEADER_CODED = 96

        internal fun headerBytes(len: Int, profile: Profile): ByteArray {
            val h = ByteArray(4)
            h[0] = ((ModemConfig.VERSION shl 4) or profile.id).toByte()
            h[1] = (len ushr 8).toByte()
            h[2] = len.toByte()
            h[3] = Crc.crc8(h, 0, 3).toByte()
            return h
        }
    }

    /** Builds one complete packet. */
    fun modulate(payload: ByteArray, profile: Profile = Profile.NORMAL): FloatArray {
        require(payload.size in 1..ModemConfig.MAX_PAYLOAD) { "payload must be 1..${ModemConfig.MAX_PAYLOAD} bytes" }
        val out = FloatArray(packetSamples(payload.size, profile))
        System.arraycopy(chirp, 0, out, 0, chirp.size)
        var pos = ModemConfig.CHIRP_LEN + ModemConfig.GAP

        val phase = ModemConfig.referencePhases.copyOf()
        pos = writeSymbol(out, pos, phase)

        // Header: 4 bytes -> 76 coded bits, padded to 96, interleaved, DBPSK with 2x carrier diversity.
        val hCoded = Convolutional.encode(Bits.fromBytes(headerBytes(payload.size, profile))).copyOf(HEADER_CODED)
        val hAir = interleave(hCoded)
        for (s in 0 until ModemConfig.HEADER_SYMBOLS) {
            val chunk = IntArray(CARRIERS / 2) { hAir[s * CARRIERS / 2 + it] }
            applyDiversityBpsk(phase, chunk)
            pos = writeSymbol(out, pos, phase)
        }

        // Payload: bytes + CRC32 -> conv code -> interleave -> differential mapping.
        val withCrc = payload.copyOf(payload.size + 4)
        val crc = Crc.crc32(payload)
        for (i in 0 until 4) withCrc[payload.size + i] = (crc ushr (24 - 8 * i)).toByte()
        val coded = interleave(Convolutional.encode(Bits.fromBytes(withCrc)))
        val per = profile.codedBitsPerSymbol
        val nSym = payloadSymbols(payload.size, profile)
        var lfsr = 0xACE1
        for (s in 0 until nSym) {
            val chunk = IntArray(per) {
                val idx = s * per + it
                if (idx < coded.size) coded[idx] else {
                    lfsr = (lfsr ushr 1) xor (-(lfsr and 1) and 0xB400); lfsr and 1
                }
            }
            when {
                profile.diversity -> applyDiversityBpsk(phase, chunk)
                profile.bitsPerCarrier == 1 -> for (k in 0 until CARRIERS) if (chunk[k] == 1) phase[k] += PI
                else -> for (k in 0 until CARRIERS) phase[k] += dqpsk(chunk[2 * k], chunk[2 * k + 1])
            }
            pos = writeSymbol(out, pos, phase)
        }
        return out
    }

    private fun dqpsk(b0: Int, b1: Int): Double = when ((b0 shl 1) or b1) {
        0 -> 0.0
        1 -> PI / 2
        3 -> PI
        else -> -PI / 2
    }

    private fun applyDiversityBpsk(phase: DoubleArray, chunk: IntArray) {
        val half = CARRIERS / 2
        for (k in 0 until half) if (chunk[k] == 1) {
            phase[k] += PI
            phase[k + half] += PI
        }
    }

    private fun interleave(bits: IntArray): IntArray {
        val perm = Interleaver.permutation(bits.size)
        val out = IntArray(bits.size)
        for (i in bits.indices) out[perm[i]] = bits[i]
        return out
    }

    private val re = DoubleArray(FFT_SIZE)
    private val im = DoubleArray(FFT_SIZE)
    // inverse FFT of K unit carriers (+ mirrors) has RMS sqrt(2K)/N
    private val scale = ModemConfig.SYMBOL_RMS * FFT_SIZE / sqrt(2.0 * CARRIERS)

    private fun writeSymbol(out: FloatArray, pos: Int, phase: DoubleArray): Int {
        java.util.Arrays.fill(re, 0.0)
        java.util.Arrays.fill(im, 0.0)
        for (k in 0 until CARRIERS) {
            val b = FIRST_BIN + k
            re[b] = cos(phase[k]); im[b] = sin(phase[k])
            // Hermitian mirror for a real signal
            re[FFT_SIZE - b] = re[b]; im[FFT_SIZE - b] = -im[b]
        }
        fft.inverse(re, im)
        for (i in 0 until SYMBOL) {
            val src = (i - CP + FFT_SIZE) % FFT_SIZE
            out[pos + i] = (re[src] * scale).coerceIn(-0.98, 0.98).toFloat()
        }
        return pos + SYMBOL
    }
}
