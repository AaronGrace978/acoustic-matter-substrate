package ams.substrate

import ams.substrate.dsp.Resampler
import ams.substrate.modem.Convolutional
import ams.substrate.modem.Demodulator
import ams.substrate.modem.Modulator
import ams.substrate.modem.Profile
import ams.substrate.modem.ReceivedPacket
import ams.substrate.transfer.Link
import ams.substrate.transfer.Outgoing
import ams.substrate.transfer.Received
import ams.substrate.transfer.Wav
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Simulated speaker -> room -> microphone channel. */
class Channel(
    val seed: Int = 1,
    val snrDb: Double = 20.0,
    val gain: Double = 0.25,
    val echoes: List<Pair<Int, Double>> = listOf(0 to 1.0, 23 to 0.5, 90 to -0.35, 170 to 0.2, 700 to 0.06),
    val ppm: Double = 80.0,
) {
    fun apply(clean: FloatArray, leadSilence: Int = 7777): FloatArray {
        val rnd = Random(seed)
        val n = clean.size + leadSilence + 4000
        val x = FloatArray(n)
        for (i in clean.indices) for ((d, a) in echoes) {
            val j = i + leadSilence + d
            if (j < n) x[j] += (clean[i] * a * gain).toFloat()
        }
        // one-pole high-pass + low-pass: tinny speaker
        var lp = 0.0; var hpPrev = 0.0; var hp = 0.0
        for (i in x.indices) {
            hp = 0.97 * (hp + x[i] - hpPrev); hpPrev = x[i].toDouble()
            lp += 0.55 * (hp - lp)
            x[i] = lp.toFloat()
        }
        var p = 0.0
        for (v in clean) p += v * v
        val sigPow = p / clean.size * gain * gain
        val noise = sqrt(sigPow / Math.pow(10.0, snrDb / 10))
        for (i in x.indices) x[i] += (rnd.nextGaussian() * noise).toFloat()
        // clock mismatch between the two devices
        return Resampler(1_000_000, (1_000_000 * (1 + ppm / 1e6)).toInt()).process(x)
    }
}

fun Random.nextGaussian(): Double {
    var u: Double; var v: Double; var s: Double
    do { u = nextDouble() * 2 - 1; v = nextDouble() * 2 - 1; s = u * u + v * v } while (s >= 1 || s == 0.0)
    return u * sqrt(-2 * Math.log(s) / s)
}

fun feedChunked(d: Demodulator, x: FloatArray, seed: Int = 3) {
    val r = Random(seed)
    var i = 0
    while (i < x.size) {
        val n = minOf(x.size - i, 200 + r.nextInt(3000))
        d.feed(x.copyOfRange(i, i + n))
        i += n
    }
}

class ModemTest {
    @Test
    fun viterbiCorrectsErrors() {
        val r = Random(5)
        val bits = IntArray(400) { r.nextInt(2) }
        val coded = Convolutional.encode(bits)
        val soft = FloatArray(coded.size) { (if (coded[it] == 0) 1f else -1f) + (r.nextGaussian() * 0.7).toFloat() }
        assertContentEquals(bits, Convolutional.decode(soft, bits.size))
    }

    @Test
    fun cleanLoopbackAllProfiles() {
        for (p in Profile.entries) {
            val payload = Random(p.id).nextBytes(300)
            val got = ArrayList<ReceivedPacket>()
            val d = Demodulator { got.add(it) }
            val audio = FloatArray(5000) + Modulator().modulate(payload, p) + FloatArray(5000)
            feedChunked(d, audio)
            assertEquals(1, got.size, "profile $p")
            assertContentEquals(payload, got[0].payload)
            assertEquals(p, got[0].profile)
        }
    }

    @Test
    fun realisticRoomChannel() {
        for (p in Profile.entries) {
            val snr = when (p) { Profile.ROBUST -> 4.0; Profile.NORMAL -> 9.0; Profile.FAST -> 15.0 }
            val mod = Modulator()
            val payloads = List(6) { Random(it * 31 + p.id).nextBytes(250) }
            var audio = FloatArray(0)
            for (pl in payloads) audio += mod.modulate(pl, p)
            val rx = Channel(seed = p.id + 10, snrDb = snr).apply(audio)
            val got = ArrayList<ByteArray>()
            val d = Demodulator { got.add(it.payload) }
            feedChunked(d, rx)
            println("$p @ ${snr}dB: ${got.size}/6 packets, failed=${d.packetsFailed}")
            assertTrue(got.size >= 5, "profile $p decoded only ${got.size}/6")
            for (g in got) assertTrue(payloads.any { it.contentEquals(g) })
        }
    }

    @Test
    fun noFalsePacketsFromNoise() {
        val r = Random(9)
        val noise = FloatArray(48_000 * 20) { (r.nextGaussian() * 0.1).toFloat() }
        var n = 0
        feedChunked(Demodulator { n++ }, noise)
        assertEquals(0, n)
    }

    @Test
    fun fileTransferSurvivesPacketLossAcrossCarousel() {
        val data = Random(77).nextBytes(3000) + "hello substrate ".repeat(200).toByteArray()
        val item = Outgoing.file("photo of the stage.jpg", "image/jpeg", data)
        val received = ArrayList<Received>()
        val listener = Link.Listener({ received.add(it) })
        var k = 0
        val drop = Random(4)
        Link.render(item, Profile.FAST, rounds = 3, sink = { pkt ->
            k++
            // the listener misses ~20% of packets (someone coughs, a door slams...)
            if (drop.nextDouble() < 0.20) listener.feed(FloatArray(pkt.size)) else listener.feed(pkt)
        })
        listener.feed(FloatArray(20000))
        assertEquals(1, received.size)
        assertEquals("photo of the stage.jpg", received[0].name)
        assertContentEquals(data, received[0].data)
    }

    @Test
    fun messagesAndWavRoundTrip() {
        val item = Outgoing.message("Meet at the north gate at 9. Power is out downtown. ✊")
        val audio = ArrayList<FloatArray>()
        Link.render(item, Profile.NORMAL, rounds = 1) { audio.add(it) }
        val flat = audio.fold(FloatArray(3000)) { a, b -> a + b } + FloatArray(3000)
        val (pcm, rate) = Wav.read(Wav.write(flat))
        assertEquals(48_000, rate)
        val got = ArrayList<Received>()
        Link.Listener({ got.add(it) }).feed(pcm)
        assertEquals(1, got.size)
        assertEquals("Meet at the north gate at 9. Power is out downtown. ✊", got[0].text)
    }
}
