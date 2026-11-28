package ams.substrate.transfer

import ams.substrate.modem.Modulator
import ams.substrate.modem.Profile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Something to broadcast. */
class Outgoing private constructor(
    val tid: Int,
    val name: String,
    val mime: String,
    val isText: Boolean,
    val frames: List<Frame>,
    val size: Int,
) {
    val chunkCount get() = frames.count { it is Frame.Data }

    companion object {
        const val CHUNK = 232
        private val rng = SecureRandom()

        fun newTid(): Int { var t: Int; do { t = rng.nextInt() } while (t == 0); return t }

        /** A chat message. Short ones fit in a single packet; long ones go as a text "file". */
        fun message(text: String): Outgoing {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.size <= Frame.MAX_MESSAGE_BYTES) {
                val tid = newTid()
                return Outgoing(tid, "message", "text/plain", true, listOf(Frame.Message(tid, text)), bytes.size)
            }
            return file("message.txt", "text/plain", bytes, text = true)
        }

        fun file(name: String, mime: String, data: ByteArray, text: Boolean = false): Outgoing {
            val tid = newTid()
            val sha = MessageDigest.getInstance("SHA-256").digest(data)
            var body = data
            var flags = if (text) Frame.FLAG_TEXT else 0
            if (data.size > 64) {
                val gz = gzip(data)
                if (gz.size < data.size * 0.95) { body = gz; flags = flags or Frame.FLAG_GZIP }
            }
            val chunks = (body.size + CHUNK - 1) / CHUNK
            val meta = Frame.Meta(tid, flags, body.size, data.size, CHUNK, chunks, sha, name, mime)
            val frames = ArrayList<Frame>()
            frames.add(meta)
            for (i in 0 until chunks) {
                val from = i * CHUNK
                frames.add(Frame.Data(tid, i, body.copyOfRange(from, minOf(body.size, from + CHUNK))))
                // repeat META periodically so listeners who tune in late can still identify the transfer
                if ((i + 1) % 12 == 0 && i + 1 < chunks) frames.add(meta)
            }
            return Outgoing(tid, name, mime, text, frames, data.size)
        }

        private fun gzip(d: ByteArray): ByteArray {
            val o = ByteArrayOutputStream()
            GZIPOutputStream(o).use { it.write(d) }
            return o.toByteArray()
        }
    }

    /** Estimated air time of one carousel pass, in seconds. */
    fun secondsPerPass(profile: Profile): Double =
        frames.sumOf { Modulator.packetSamples(Frame.encode(it).size, profile).toLong() } / 48_000.0
}

/** A completed incoming item. */
class Received(
    val tid: Int,
    val name: String,
    val mime: String,
    val isText: Boolean,
    val data: ByteArray,
) {
    val text: String get() = String(data, Charsets.UTF_8)
}

/** Progress for a transfer that is still being collected. */
data class Progress(val tid: Int, val name: String, val have: Int, val total: Int, val size: Int)

/**
 * Collects frames from any number of simultaneous senders and emits completed items.
 * Not thread-safe; call from one thread.
 */
class Assembler(
    private val onComplete: (Received) -> Unit,
    private val onProgress: (Progress) -> Unit = {},
) {
    private class Pending {
        var meta: Frame.Meta? = null
        val chunks = HashMap<Int, ByteArray>()
        var lastSeen = System.currentTimeMillis()
    }

    private val pending = HashMap<Int, Pending>()
    private val done = LinkedHashSet<Int>()
    private val ignored = HashSet<Int>()

    /** Ignore transfers we are broadcasting ourselves (we hear our own speaker). */
    fun ignore(tid: Int) { ignored.add(tid) }

    fun activeProgress(): List<Progress> = pending.mapNotNull { (tid, p) ->
        p.meta?.let { Progress(tid, it.name, p.chunks.size, it.chunks, it.size) }
    }

    fun accept(payload: ByteArray) {
        val f = Frame.decode(payload) ?: return
        if (f.tid in ignored || f.tid in done) return
        when (f) {
            is Frame.Message -> {
                markDone(f.tid)
                val b = f.text.toByteArray(Charsets.UTF_8)
                onComplete(Received(f.tid, "message", "text/plain", true, b))
            }
            is Frame.Meta -> {
                val p = pending.getOrPut(f.tid) { Pending() }
                p.lastSeen = System.currentTimeMillis()
                if (p.meta == null) {
                    if (f.chunks > 2_000_000 || f.encodedSize > 512 * 1024 * 1024) return
                    p.meta = f
                    p.chunks.keys.removeAll { it >= f.chunks }
                }
                report(f.tid, p)
                tryFinish(f.tid, p)
            }
            is Frame.Data -> {
                val p = pending.getOrPut(f.tid) { Pending() }
                p.lastSeen = System.currentTimeMillis()
                val m = p.meta
                if (m != null && f.index >= m.chunks) return
                if (p.chunks.size > 4096 && m == null) return // don't hoard chunks of an unknown transfer
                if (p.chunks.put(f.index, f.bytes) == null) report(f.tid, p)
                tryFinish(f.tid, p)
            }
        }
        // forget transfers that went silent long ago
        val now = System.currentTimeMillis()
        pending.entries.removeAll { now - it.value.lastSeen > 30 * 60_000L }
    }

    private fun report(tid: Int, p: Pending) {
        val m = p.meta ?: return
        onProgress(Progress(tid, m.name, p.chunks.size, m.chunks, m.size))
    }

    private fun tryFinish(tid: Int, p: Pending) {
        val m = p.meta ?: return
        if (p.chunks.size < m.chunks) return
        val body = ByteArray(m.encodedSize)
        var off = 0
        for (i in 0 until m.chunks) {
            val c = p.chunks[i] ?: return
            if (off + c.size > body.size) { pending.remove(tid); return }
            System.arraycopy(c, 0, body, off, c.size)
            off += c.size
        }
        val data = try {
            if (m.isGzip) GZIPInputStream(ByteArrayInputStream(body, 0, off)).use { it.readBytes() } else body.copyOf(off)
        } catch (e: Exception) {
            pending.remove(tid); return
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(data)
        pending.remove(tid)
        if (!sha.contentEquals(m.sha256)) return
        markDone(tid)
        onComplete(Received(tid, sanitizeName(m.name), m.mime, m.isText, data))
    }

    private fun markDone(tid: Int) {
        done.add(tid)
        if (done.size > 1000) done.remove(done.first())
    }

    companion object {
        fun sanitizeName(n: String): String {
            val base = n.substringAfterLast('/').substringAfterLast('\\')
            val clean = base.replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_").trim().trimStart('.')
            return clean.ifEmpty { "received.bin" }.take(120)
        }
    }
}
