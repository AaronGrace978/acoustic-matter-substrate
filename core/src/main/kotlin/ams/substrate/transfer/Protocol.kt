package ams.substrate.transfer

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Link-layer messages carried inside modem packets. All integers are big-endian.
 *
 *  MESSAGE (0x01): tid:u32 text:utf8                         -- a short chat message, one packet
 *  META    (0x02): tid:u32 flags:u8 encSize:u32 size:u32 chunkSize:u16 chunks:u32 sha256[32]
 *                  nameLen:u8 name:utf8 mimeLen:u8 mime:utf8  -- describes a file / long text
 *  DATA    (0x03): tid:u32 index:u32 bytes                    -- one chunk of the (maybe gzipped) body
 *
 * Transfers are one-way broadcasts: the sender loops ("carousel") over META + chunks and any number
 * of listeners fill in whatever they missed on the next pass. No back channel is required.
 */
sealed class Frame {
    abstract val tid: Int

    data class Message(override val tid: Int, val text: String) : Frame()

    data class Meta(
        override val tid: Int,
        val flags: Int,
        val encodedSize: Int,
        val size: Int,
        val chunkSize: Int,
        val chunks: Int,
        val sha256: ByteArray,
        val name: String,
        val mime: String,
    ) : Frame() {
        val isText get() = flags and FLAG_TEXT != 0
        val isGzip get() = flags and FLAG_GZIP != 0
    }

    class Data(override val tid: Int, val index: Int, val bytes: ByteArray) : Frame()

    companion object {
        const val T_MESSAGE = 0x01
        const val T_META = 0x02
        const val T_DATA = 0x03
        const val FLAG_TEXT = 1
        const val FLAG_GZIP = 2
        const val MAX_MESSAGE_BYTES = 480

        fun encode(f: Frame): ByteArray {
            val o = ByteArrayOutputStream()
            fun u32(v: Int) { o.write(v ushr 24); o.write(v ushr 16); o.write(v ushr 8); o.write(v) }
            fun u16(v: Int) { o.write(v ushr 8); o.write(v) }
            fun str8(s: String, max: Int) {
                var b = s.toByteArray(Charsets.UTF_8)
                if (b.size > max) b = truncateUtf8(b, max)
                o.write(b.size); o.write(b)
            }
            when (f) {
                is Message -> {
                    o.write(T_MESSAGE); u32(f.tid)
                    var b = f.text.toByteArray(Charsets.UTF_8)
                    if (b.size > MAX_MESSAGE_BYTES) b = truncateUtf8(b, MAX_MESSAGE_BYTES)
                    o.write(b)
                }
                is Meta -> {
                    o.write(T_META); u32(f.tid); o.write(f.flags); u32(f.encodedSize); u32(f.size)
                    u16(f.chunkSize); u32(f.chunks); o.write(f.sha256, 0, 32)
                    str8(f.name, 120); str8(f.mime, 80)
                }
                is Data -> { o.write(T_DATA); u32(f.tid); u32(f.index); o.write(f.bytes) }
            }
            return o.toByteArray()
        }

        fun decode(p: ByteArray): Frame? = try {
            val b = ByteBuffer.wrap(p)
            when (b.get().toInt() and 0xFF) {
                T_MESSAGE -> {
                    val tid = b.int
                    Message(tid, String(p, 5, p.size - 5, Charsets.UTF_8))
                }
                T_META -> {
                    val tid = b.int
                    val flags = b.get().toInt() and 0xFF
                    val enc = b.int
                    val size = b.int
                    val cs = b.short.toInt() and 0xFFFF
                    val chunks = b.int
                    val sha = ByteArray(32).also { b.get(it) }
                    fun str8(): String {
                        val n = b.get().toInt() and 0xFF
                        val a = ByteArray(n).also { b.get(it) }
                        return String(a, Charsets.UTF_8)
                    }
                    val name = str8()
                    val mime = str8()
                    if (cs == 0 || chunks < 0 || enc < 0 || size < 0) null
                    else Meta(tid, flags, enc, size, cs, chunks, sha, name, mime)
                }
                T_DATA -> {
                    val tid = b.int
                    val idx = b.int
                    Data(tid, idx, p.copyOfRange(9, p.size))
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }

        private fun truncateUtf8(b: ByteArray, max: Int): ByteArray {
            var n = max
            // don't cut a multi-byte sequence in half
            while (n > 0 && (b[n].toInt() and 0xC0) == 0x80) n--
            return b.copyOf(n)
        }
    }
}
