package ams.substrate.dsp

/**
 * Streaming linear-interpolation resampler. Used when a sound device refuses the modem's native
 * 48 kHz rate. Linear interpolation is adequate because the modem band tops out near 6 kHz.
 */
class Resampler(private val fromRate: Int, private val toRate: Int) {
    private val step = fromRate.toDouble() / toRate
    private var pos = 0.0
    private var last = 0f
    private var primed = false

    fun process(input: FloatArray, count: Int = input.size): FloatArray {
        if (fromRate == toRate) return input.copyOf(count)
        if (count == 0) return FloatArray(0)
        // virtual sequence: [last, input[0..count)] ; index 0 == last
        val out = ArrayList<Float>((count.toLong() * toRate / fromRate).toInt() + 2)
        if (!primed) { last = input[0]; primed = true }
        while (pos < count) {
            val i = pos.toInt()
            val f = (pos - i).toFloat()
            val a = if (i == 0) last else input[i - 1]
            val b = input[i]
            out.add(a + (b - a) * f)
            pos += step
        }
        pos -= count
        last = input[count - 1]
        return out.toFloatArray()
    }
}
