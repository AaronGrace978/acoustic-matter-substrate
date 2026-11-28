package ams.substrate.modem

import java.util.zip.CRC32

object Crc {
    fun crc8(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var crc = 0
        for (i in off until off + len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
        }
        return crc
    }

    fun crc32(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        val c = CRC32()
        c.update(data, off, len)
        return c.value.toInt()
    }
}
