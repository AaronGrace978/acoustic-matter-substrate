package ams.substrate.modem

import ams.substrate.dsp.Fft
import ams.substrate.modem.ModemConfig.CARRIERS
import ams.substrate.modem.ModemConfig.FFT_SIZE
import ams.substrate.modem.ModemConfig.FIRST_BIN
import ams.substrate.modem.ModemConfig.SYMBOL
import kotlin.math.PI

import kotlin.math.atan2
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.round
import kotlin.math.sqrt

/** A packet recovered from the air. */
class ReceivedPacket(val payload: ByteArray, val profile: Profile, val snrDb: Double, val atSample: Long)

/**
 * Streaming receiver. Push microphone samples (48 kHz mono) into [feed]; decoded packets are
 * delivered to [onPacket] on the calling thread.
 *
 * Detection is a matched filter against the chirp preamble, computed with overlap-save FFTs so it
 * costs a few hundred kFLOP per 85 ms of audio. Each packet re-synchronises, which keeps the effect
 * of sample-clock mismatch between devices negligible.
 */
class Demodulator(private val onPacket: (ReceivedPacket) -> Unit) {
    /** Detection threshold on normalised correlation (0..1). */
    var threshold = 0.10

    /** Optional diagnostics callback (preamble seen, header/CRC failures). */
    var onEvent: ((String) -> Unit)? = null

    var packetsOk = 0L; private set
    var packetsFailed = 0L; private set

    private val L = ModemConfig.CHIRP_LEN
    private val corrN = 2 * L
    private val hop = corrN - L
    private val corrFft = Fft(corrN)
    private val symFft = Fft(FFT_SIZE)
    private val chirpRe = DoubleArray(corrN)
    private val chirpIm = DoubleArray(corrN)
    private val chirpEnergy: Double

    init {
        val c = Modulator.chirp
        var e = 0.0
        for (i in c.indices) { chirpRe[i] = c[i].toDouble(); e += c[i] * c[i] }
        chirpEnergy = e
        corrFft.forward(chirpRe, chirpIm)
    }

    // ---- sample buffer (absolute indexing) ----
    private var buf = FloatArray(1 shl 18)
    private var bufStart = 0L   // absolute index of buf[0]
    private var bufLen = 0
    private val bufEnd get() = bufStart + bufLen

    private var searchPos = 0L
    private var pendingStart = -1L  // preamble start awaiting more samples
    private var pendingLen = -1     // packet length once header is decoded
    private var pendingProfile: Profile? = null

    fun reset() {
        bufStart = 0; bufLen = 0; searchPos = 0; pendingStart = -1; pendingLen = -1; pendingProfile = null
    }

    fun feed(samples: FloatArray, count: Int = samples.size) {
        append(samples, count)
        process()
        // drop samples nobody needs any more
        val keepFrom = if (pendingStart >= 0) pendingStart else searchPos
        discardBefore(keepFrom - 16)
    }

    private fun append(s: FloatArray, count: Int) {
        if (bufLen + count > buf.size) {
            val nb = FloatArray(max(buf.size * 2, bufLen + count))
            System.arraycopy(buf, 0, nb, 0, bufLen)
            buf = nb
        }
        System.arraycopy(s, 0, buf, bufLen, count)
        bufLen += count
    }

    private fun discardBefore(abs: Long) {
        val n = (abs - bufStart).coerceIn(0, bufLen.toLong()).toInt()
        if (n < 65536) return
        System.arraycopy(buf, n, buf, 0, bufLen - n)
        bufLen -= n
        bufStart += n
    }

    private fun sample(abs: Long): Float = buf[(abs - bufStart).toInt()]

    private fun process() {
        while (true) {
            if (pendingStart >= 0) {
                if (!handlePending()) return
                continue
            }
            if (searchPos < bufStart) searchPos = bufStart
            if (bufEnd < searchPos + corrN) return
            searchBlock()
        }
    }

    private val segRe = DoubleArray(corrN)
    private val segIm = DoubleArray(corrN)
    private val rho = DoubleArray(hop)

    /** Matched-filter one hop of audio starting at [searchPos]. */
    private fun searchBlock() {
        val base = (searchPos - bufStart).toInt()
        for (i in 0 until corrN) { segRe[i] = buf[base + i].toDouble(); segIm[i] = 0.0 }
        corrFft.forward(segRe, segIm)
        for (i in 0 until corrN) {
            // X * conj(C)
            val a = segRe[i]; val b = segIm[i]; val c = chirpRe[i]; val d = -chirpIm[i]
            segRe[i] = a * c - b * d
            segIm[i] = a * d + b * c
        }
        corrFft.inverse(segRe, segIm)
        // window energies via running sum
        var e = 0.0
        for (i in 0 until L) { val v = buf[base + i]; e += v * v }
        var best = 0.0
        var bestIdx = -1
        for (n in 0 until hop) {
            val r = segRe[n]
            val v = if (e > 1e-7) r * r / (chirpEnergy * e) else 0.0
            rho[n] = v
            if (v > best) { best = v; bestIdx = n }
            val out = buf[base + n]; val inn = buf[base + n + L]
            e += inn * inn - out * out
            if (e < 0) e = 0.0
        }
        if (best < threshold) {
            searchPos += hop
            return
        }
        // Make sure the whole neighbourhood of the peak is inside this block.
        if (bestIdx > hop - 400 && bestIdx > 400) {
            searchPos += bestIdx - 400
            return
        }
        // Earliest strong arrival (direct path) rather than the strongest reflection.
        var start = bestIdx
        for (n in max(0, bestIdx - 240) until bestIdx) if (rho[n] >= 0.5 * best) { start = n; break }
        pendingStart = searchPos + start
        pendingLen = -1
        pendingProfile = null
        onEvent?.invoke("preamble (corr %.2f)".format(best))
    }

    private fun symbolStart(t0: Long, s: Int): Long =
        t0 + L + ModemConfig.GAP + s.toLong() * SYMBOL + ModemConfig.WINDOW_OFFSET

    /** Returns false when more samples are needed. */
    private fun handlePending(): Boolean {
        val t0 = pendingStart
        if (pendingLen < 0) {
            val need = symbolStart(t0, ModemConfig.HEADER_SYMBOLS) + FFT_SIZE
            if (bufEnd < need) return false
            val hdr = decodeHeader(t0)
            if (hdr == null) {
                packetsFailed++
                onEvent?.invoke("header failed")
                abandon(t0)
                return true
            }
            pendingLen = hdr.first
            pendingProfile = hdr.second
        }
        val profile = pendingProfile!!
        val nSym = Modulator.payloadSymbols(pendingLen, profile)
        val need = symbolStart(t0, ModemConfig.HEADER_SYMBOLS + nSym) + FFT_SIZE
        if (bufEnd < need) return false
        val pkt = decodePayload(t0, pendingLen, profile)
        if (pkt == null) {
            packetsFailed++
            onEvent?.invoke("payload CRC failed")
            abandon(t0)
        } else {
            packetsOk++
            searchPos = symbolStart(t0, ModemConfig.HEADER_SYMBOLS + nSym) + FFT_SIZE - ModemConfig.WINDOW_OFFSET
            pendingStart = -1
            onPacket(pkt)
        }
        return true
    }

    private fun abandon(t0: Long) {
        searchPos = t0 + 1024
        pendingStart = -1
        pendingLen = -1
    }

    private val sre = DoubleArray(FFT_SIZE)
    private val sim = DoubleArray(FFT_SIZE)

    private fun readSymbol(at: Long, outRe: DoubleArray, outIm: DoubleArray) {
        for (i in 0 until FFT_SIZE) { sre[i] = sample(at + i).toDouble(); sim[i] = 0.0 }
        symFft.forward(sre, sim)
        for (k in 0 until CARRIERS) { outRe[k] = sre[FIRST_BIN + k]; outIm[k] = sim[FIRST_BIN + k] }
    }

    private fun readSymbols(t0: Long, count: Int): Pair<Array<DoubleArray>, Array<DoubleArray>> {
        val re = Array(count) { DoubleArray(CARRIERS) }
        val im = Array(count) { DoubleArray(CARRIERS) }
        for (s in 0 until count) readSymbol(symbolStart(t0, s), re[s], im[s])
        return re to im
    }

    private fun decodeHeader(t0: Long): Pair<Int, Profile>? {
        val (re, im) = readSymbols(t0, 1 + ModemConfig.HEADER_SYMBOLS)
        var meanPow = 0.0
        for (s in re.indices) for (k in 0 until CARRIERS) meanPow += re[s][k] * re[s][k] + im[s][k] * im[s][k]
        meanPow /= re.size * CARRIERS
        if (meanPow <= 0) return null
        val half = CARRIERS / 2
        val air = FloatArray(Modulator.HEADER_CODED)
        for (s in 1..ModemConfig.HEADER_SYMBOLS) for (k in 0 until half) {
            // maximal-ratio combine the two diversity carriers: Re(Y_t * conj(Y_{t-1}))
            var v = 0.0
            for (c in intArrayOf(k, k + half)) v += re[s][c] * re[s - 1][c] + im[s][c] * im[s - 1][c]
            air[(s - 1) * half + k] = (v / meanPow).toFloat()
        }
        val coded = deinterleave(air)
        val soft = FloatArray(2 * (32 + Convolutional.TAIL))
        System.arraycopy(coded, 0, soft, 0, soft.size)
        val bytes = Bits.toBytes(Convolutional.decode(soft, 32))
        if (Crc.crc8(bytes, 0, 3) != (bytes[3].toInt() and 0xFF)) return null
        val version = (bytes[0].toInt() ushr 4) and 0xF
        if (version != ModemConfig.VERSION) return null
        val profile = Profile.byId(bytes[0].toInt() and 0xF) ?: return null
        val len = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
        if (len < 1 || len > ModemConfig.MAX_PAYLOAD) return null
        return len to profile
    }

    private fun decodePayload(t0: Long, len: Int, profile: Profile): ReceivedPacket? {
        val nSym = Modulator.payloadSymbols(len, profile)
        val first = ModemConfig.HEADER_SYMBOLS // index of last header symbol = differential reference
        val (re, im) = readSymbols(t0, 1 + ModemConfig.HEADER_SYMBOLS + nSym)
        // Differential products, normalised to unit magnitude.
        val dRe = Array(nSym) { DoubleArray(CARRIERS) }
        val dIm = Array(nSym) { DoubleArray(CARRIERS) }
        val mag = Array(nSym) { DoubleArray(CARRIERS) }
        for (s in 0 until nSym) {
            val a = first + s + 1
            val b = first + s
            for (k in 0 until CARRIERS) {
                val xr = re[a][k] * re[b][k] + im[a][k] * im[b][k]
                val xi = im[a][k] * re[b][k] - re[a][k] * im[b][k]
                val m = sqrt(xr * xr + xi * xi)
                mag[s][k] = m
                if (m > 0) { dRe[s][k] = xr / m; dIm[s][k] = xi / m }
            }
        }
        // Decision-directed per-carrier phase-error variance -> reliability weight.
        val step = if (profile.bitsPerCarrier == 2) PI / 2 else PI
        val weight = DoubleArray(CARRIERS)
        var totalVar = 0.0
        for (k in 0 until CARRIERS) {
            var v = 0.0
            for (s in 0 until nSym) {
                val ang = atan2(dIm[s][k], dRe[s][k])
                val err = ang - round(ang / step) * step
                v += err * err
            }
            v /= nSym
            totalVar += v
            weight[k] = 1.0 / (v + 0.01)
        }
        val per = profile.codedBitsPerSymbol
        val air = FloatArray(nSym * per)
        val half = CARRIERS / 2
        val r = sqrt(0.5)
        for (s in 0 until nSym) {
            when {
                profile.diversity -> for (k in 0 until half) {
                    air[s * per + k] = (dRe[s][k] * weight[k] + dRe[s][k + half] * weight[k + half]).toFloat()
                }
                profile.bitsPerCarrier == 1 -> for (k in 0 until CARRIERS) {
                    air[s * per + k] = (dRe[s][k] * weight[k]).toFloat()
                }
                else -> for (k in 0 until CARRIERS) {
                    // rotate by +pi/4: b0 <- Im, b1 <- Re
                    val pr = (dRe[s][k] - dIm[s][k]) * r
                    val pi = (dRe[s][k] + dIm[s][k]) * r
                    air[s * per + 2 * k] = (pi * weight[k]).toFloat()
                    air[s * per + 2 * k + 1] = (pr * weight[k]).toFloat()
                }
            }
        }
        val codedLen = Modulator.codedPayloadBits(len)
        val coded = deinterleave(air.copyOf(codedLen))
        val nBits = (len + 4) * 8
        val bytes = Bits.toBytes(Convolutional.decode(coded, nBits))
        var crc = 0
        for (i in 0 until 4) crc = (crc shl 8) or (bytes[len + i].toInt() and 0xFF)
        if (Crc.crc32(bytes, 0, len) != crc) return null
        val meanVar = totalVar / CARRIERS
        val snr = 10 * log10(1.0 / max(meanVar, 1e-4))
        return ReceivedPacket(bytes.copyOf(len), profile, snr, t0)
    }

    private fun deinterleave(air: FloatArray): FloatArray {
        val perm = Interleaver.permutation(air.size)
        return FloatArray(air.size) { air[perm[it]] }
    }

}
