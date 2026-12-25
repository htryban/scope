package com.trydent.scope.usb

/** Many USB cameras leave the Huffman tables out of their JPEGs, because MJPEG assumes the standard ones. */
object Jpeg {
    /** Copies a camera frame into [out], with the standard tables added if it has none. Returns its length, or 0 if [out] is too small. */
    fun complete(src: ByteArray, size: Int, out: ByteArray): Int {
        val at = insertAt(src, size)
        val extra = if (at > 0) TABLES.size else 0
        if (size + extra > out.size) return 0
        val head = if (at > 0) at else size
        System.arraycopy(src, 0, out, 0, head)
        if (at > 0) {
            System.arraycopy(TABLES, 0, out, at, extra)
            System.arraycopy(src, at, out, at + extra, size - at)
        }
        return size + extra
    }

    /** Width and height from the frame header, or null. */
    fun size(b: ByteArray, size: Int): Pair<Int, Int>? {
        fun u16(i: Int) = (b[i].toInt() and 0xFF shl 8) or (b[i + 1].toInt() and 0xFF)
        var i = 2
        while (i + 9 <= size && b[i] == 0xFF.toByte()) {
            when (val m = b[i + 1].toInt() and 0xFF) {
                0xFF -> { i++; continue }
                0xD9, 0xDA -> return null
                in 0xC0..0xCF -> if (m != 0xC4 && m != 0xC8 && m != 0xCC) return (u16(i + 7) to u16(i + 5)).takeIf { it.first > 0 && it.second > 0 }
            }
            i += 2 + u16(i + 2)
        }
        return null
    }

    /** Where the tables have to go (right before the picture data), or 0 if they are there already. */
    private fun insertAt(b: ByteArray, size: Int): Int {
        var i = 2
        while (i + 4 <= size) {
            if (b[i] != 0xFF.toByte()) return 0
            when (val marker = b[i + 1].toInt() and 0xFF) {
                0xC4 -> return 0
                0xDA -> return i
                0xFF -> { i++; continue }
                0x01, in 0xD0..0xD8 -> { i += 2; continue }
                0xD9 -> return 0
                else -> if (marker == 0) return 0
            }
            i += 2 + ((b[i + 2].toInt() and 0xFF shl 8) or (b[i + 3].toInt() and 0xFF))
        }
        return 0
    }

    val TABLES: ByteArray = HEX.let { h -> ByteArray(h.length / 2) { h.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
}

private const val HEX =
    "ffc401a20000010501010101010100000000000000000102030405060708090a0b100002010303020403050504040000017d01020300041105122131" +
        "410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a5354555657" +
        "58595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7" +
        "c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa0100030101010101010101010000000000000102030405060708090a" +
        "0b1100020102040403040705040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125" +
        "f11718191a262728292a35363738393a434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a929394" +
        "95969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"
