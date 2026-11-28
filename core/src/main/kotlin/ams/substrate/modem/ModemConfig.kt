package ams.substrate.modem

import kotlin.math.PI

/**
 * Air-interface constants. Every device speaks the same physical layer:
 *
 *  [chirp preamble][gap][reference symbol][2 header symbols][N payload symbols][tail silence]
 *
 * OFDM symbols are 1024-point FFTs at 48 kHz with a 256-sample cyclic prefix (5.3 ms of echo
 * tolerance). 96 sub-carriers sit between 1125 Hz and 5578 Hz, the band every laptop and phone
 * speaker/microphone reproduces well. Data is differentially modulated in time on each carrier,
 * so no channel estimation is needed; the reference symbol seeds the phases.
 */
object ModemConfig {
    const val SAMPLE_RATE = 48_000
    const val FFT_SIZE = 1024
    const val CP = 256
    const val SYMBOL = FFT_SIZE + CP
    const val FIRST_BIN = 24
    const val CARRIERS = 96
    /** Where the FFT window starts inside a symbol: a little before the end of the CP, for timing slack. */
    const val WINDOW_OFFSET = CP - 48

    const val CHIRP_LEN = 4096
    const val CHIRP_F0 = 900.0
    const val CHIRP_F1 = 6000.0
    const val GAP = 512
    const val TAIL_SILENCE = 2048

    const val HEADER_SYMBOLS = 2
    const val MAX_PAYLOAD = 1024
    const val VERSION = 1

    const val SYMBOL_RMS = 0.22
    const val CHIRP_AMP = 0.6

    fun binFreq(bin: Int) = bin.toDouble() * SAMPLE_RATE / FFT_SIZE

    /** Deterministic reference phases (multiples of pi/2). */
    val referencePhases: DoubleArray = run {
        var x = 0x2545F491
        DoubleArray(CARRIERS) {
            x = x * 1103515245 + 12345
            ((x ushr 16) and 3) * (PI / 2)
        }
    }
}

/** Speed/robustness trade-off. All profiles share the same carriers; they differ in how bits map on. */
enum class Profile(val id: Int, val label: String, val bitsPerCarrier: Int, val diversity: Boolean) {
    /** DBPSK, every bit sent on two carriers 2.25 kHz apart. ~110 bytes/s of file data. Survives noisy rooms. */
    ROBUST(0, "Robust", 1, true),
    /** DBPSK on all 96 carriers. ~200 bytes/s. */
    NORMAL(1, "Normal", 1, false),
    /** DQPSK on all 96 carriers. ~350 bytes/s. Best when devices are close and the room is quiet. */
    FAST(2, "Fast", 2, false);

    /** Coded bits carried per OFDM symbol. */
    val codedBitsPerSymbol: Int get() = if (diversity) ModemConfig.CARRIERS / 2 else ModemConfig.CARRIERS * bitsPerCarrier

    companion object {
        fun byId(id: Int) = entries.firstOrNull { it.id == id }
    }
}

internal object Interleaver {
    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /** perm[i] = position on air of coded bit i. */
    fun permutation(n: Int): IntArray {
        if (n <= 1) return IntArray(n) { it }
        var p = (n * 0.618034).toInt().coerceAtLeast(1)
        while (gcd(p, n) != 1) p++
        return IntArray(n) { ((it.toLong() * p + 7) % n).toInt() }
    }
}

internal object Bits {
    fun fromBytes(b: ByteArray): IntArray {
        val out = IntArray(b.size * 8)
        for (i in b.indices) for (j in 0 until 8) out[i * 8 + j] = (b[i].toInt() ushr (7 - j)) and 1
        return out
    }

    fun toBytes(bits: IntArray): ByteArray {
        val out = ByteArray(bits.size / 8)
        for (i in out.indices) {
            var v = 0
            for (j in 0 until 8) v = (v shl 1) or bits[i * 8 + j]
            out[i] = v.toByte()
        }
        return out
    }
}
