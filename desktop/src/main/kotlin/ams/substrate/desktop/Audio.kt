package ams.substrate.desktop

import ams.substrate.dsp.Resampler
import ams.substrate.modem.ModemConfig
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine
import kotlin.concurrent.thread
import kotlin.math.sqrt

private val RATES = intArrayOf(ModemConfig.SAMPLE_RATE, 44_100)

private fun fmt(rate: Int) = AudioFormat(rate.toFloat(), 16, 1, true, false)

/** Speaker output. Opens at 48 kHz, or 44.1 kHz with resampling if the device insists. */
class Speaker : AutoCloseable {
    private val line: SourceDataLine
    private val rate: Int

    init {
        var opened: Pair<SourceDataLine, Int>? = null
        var last: Exception? = null
        for (r in RATES) {
            try {
                val l = AudioSystem.getSourceDataLine(fmt(r))
                l.open(fmt(r), r / 5 * 2)
                opened = l to r
                break
            } catch (e: Exception) { last = e }
        }
        val (l, r) = opened ?: throw IllegalStateException("No speaker/output device available", last)
        line = l; rate = r
        line.start()
    }

    /** Blocks until the samples are queued. */
    fun play(samples: FloatArray) {
        val s = if (rate == ModemConfig.SAMPLE_RATE) samples else Resampler(ModemConfig.SAMPLE_RATE, rate).process(samples)
        val bb = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in s) bb.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        val a = bb.array()
        var off = 0
        while (off < a.size) off += line.write(a, off, minOf(8192, a.size - off))
    }

    fun drain() = line.drain()
    fun stopNow() { line.stop(); line.flush(); line.start() }
    override fun close() { line.drain(); line.close() }
}

/** Microphone input on a background thread. [onAudio] receives 48 kHz samples and the block RMS. */
class Microphone(private val onAudio: (FloatArray, Float) -> Unit) : AutoCloseable {
    @Volatile private var running = true
    private val line: TargetDataLine
    private val rate: Int

    init {
        var opened: Pair<TargetDataLine, Int>? = null
        var last: Exception? = null
        for (r in RATES) {
            try {
                val l = AudioSystem.getTargetDataLine(fmt(r))
                l.open(fmt(r), r / 2 * 2)
                opened = l to r
                break
            } catch (e: Exception) { last = e }
        }
        val (l, r) = opened ?: throw IllegalStateException("No microphone available", last)
        line = l; rate = r
        line.start()
        thread(name = "mic", isDaemon = true) { loop() }
    }

    private fun loop() {
        val resampler = Resampler(rate, ModemConfig.SAMPLE_RATE)
        val bytes = ByteArray(rate / 25 * 2) // 40 ms
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        while (running) {
            var n = 0
            while (n < bytes.size && running) n += line.read(bytes, n, bytes.size - n)
            if (!running) break
            val f = FloatArray(n / 2) { bb.getShort(it * 2) / 32768f }
            var e = 0.0
            for (v in f) e += v * v
            val out = if (rate == ModemConfig.SAMPLE_RATE) f else resampler.process(f)
            onAudio(out, sqrt(e / maxOf(1, f.size)).toFloat())
        }
    }

    override fun close() {
        running = false
        line.stop(); line.close()
    }
}
