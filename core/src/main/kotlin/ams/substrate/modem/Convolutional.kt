package ams.substrate.modem

/**
 * Rate-1/2, constraint-length-7 convolutional code (generators 171/133 octal, the NASA/802.11 code)
 * with a soft-decision Viterbi decoder.
 *
 * Soft values: positive = bit 0 likely, negative = bit 1 likely, magnitude = confidence.
 */
object Convolutional {
    const val K = 7
    const val TAIL = K - 1
    private const val NSTATES = 1 shl (K - 1)
    private const val G0 = 0b1111001 // 171 octal
    private const val G1 = 0b1011011 // 133 octal

    // output pair for (state, input) where reg = (input << 6) | state
    private val out0 = IntArray(NSTATES * 2)
    private val out1 = IntArray(NSTATES * 2)

    init {
        for (s in 0 until NSTATES) for (b in 0..1) {
            val reg = (b shl (K - 1)) or s
            out0[s * 2 + b] = Integer.bitCount(reg and G0) and 1
            out1[s * 2 + b] = Integer.bitCount(reg and G1) and 1
        }
    }

    private fun next(s: Int, b: Int) = ((b shl (K - 1)) or s) ushr 1

    /** Encodes bits (0/1 values) plus a zero tail. Output length = 2 * (bits.size + TAIL). */
    fun encode(bits: IntArray): IntArray {
        val out = IntArray(2 * (bits.size + TAIL))
        var s = 0
        var o = 0
        for (i in 0 until bits.size + TAIL) {
            val b = if (i < bits.size) bits[i] else 0
            out[o++] = out0[s * 2 + b]
            out[o++] = out1[s * 2 + b]
            s = next(s, b)
        }
        return out
    }

    /** Decodes [nBits] data bits from 2*(nBits+TAIL) soft values. */
    fun decode(soft: FloatArray, nBits: Int): IntArray {
        val steps = nBits + TAIL
        require(soft.size >= 2 * steps)
        val neg = Float.NEGATIVE_INFINITY
        var metric = FloatArray(NSTATES) { if (it == 0) 0f else neg }
        var nm = FloatArray(NSTATES)
        val decisions = Array(steps) { ByteArray(NSTATES) } // stores chosen predecessor's low bit
        for (t in 0 until steps) {
            val a = soft[2 * t]
            val c = soft[2 * t + 1]
            java.util.Arrays.fill(nm, neg)
            val forceZero = t >= nBits
            for (s in 0 until NSTATES) {
                val m = metric[s]
                if (m == neg) continue
                for (b in 0..(if (forceZero) 0 else 1)) {
                    val idx = s * 2 + b
                    val bm = (if (out0[idx] == 0) a else -a) + (if (out1[idx] == 0) c else -c)
                    val ns = next(s, b)
                    val v = m + bm
                    if (v > nm[ns]) {
                        nm[ns] = v
                        decisions[t][ns] = (s and 1).toByte()
                    }
                }
            }
            val tmp = metric; metric = nm; nm = tmp
        }
        // traceback from state 0 (tail terminated)
        val bits = IntArray(steps)
        var s = 0
        for (t in steps - 1 downTo 0) {
            // ns = (b<<5) | (s >> 1)  => input bit is top bit of ns
            bits[t] = (s ushr (K - 2)) and 1
            val low = decisions[t][s].toInt()
            s = ((s shl 1) and (NSTATES - 1)) or low
        }
        return bits.copyOf(nBits)
    }
}
