package ams.substrate.transfer

import ams.substrate.modem.Demodulator
import ams.substrate.modem.Modulator
import ams.substrate.modem.Profile
import ams.substrate.modem.ReceivedPacket

/**
 * Glue between audio and transfers, shared by every platform:
 *  - [render] turns an [Outgoing] into audio, one packet at a time (so playback can be stopped);
 *  - [Listener] turns microphone audio into [Received] items.
 */
object Link {
    /** Calls [sink] with the audio for each packet, for [rounds] carousel passes (<=0 = forever) until [cancelled]. */
    fun render(
        item: Outgoing,
        profile: Profile,
        rounds: Int,
        cancelled: () -> Boolean = { false },
        onProgress: (sent: Int, total: Int, round: Int) -> Unit = { _, _, _ -> },
        sink: (FloatArray) -> Unit,
    ) {
        val mod = Modulator()
        val total = item.frames.size
        var round = 0
        while (rounds <= 0 || round < rounds) {
            for ((i, f) in item.frames.withIndex()) {
                if (cancelled()) return
                sink(mod.modulate(Frame.encode(f), profile))
                onProgress(i + 1, total, round + 1)
            }
            round++
        }
    }

    class Listener(
        onComplete: (Received) -> Unit,
        onProgress: (Progress) -> Unit = {},
        private val onPacket: (ReceivedPacket) -> Unit = {},
    ) {
        val assembler = Assembler(onComplete, onProgress)
        val demodulator = Demodulator { p ->
            onPacket(p)
            assembler.accept(p.payload)
        }

        fun feed(samples: FloatArray, count: Int = samples.size) = demodulator.feed(samples, count)
    }
}
