package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class QrCodeMatrixTest {
    private val blockTable: Array<List<IntArray>> = arrayOf(
        emptyList(),
        listOf(intArrayOf(1, 26, 19)), listOf(intArrayOf(1, 44, 34)), listOf(intArrayOf(1, 70, 55)),
        listOf(intArrayOf(1, 100, 80)), listOf(intArrayOf(1, 134, 108)), listOf(intArrayOf(2, 86, 68)),
        listOf(intArrayOf(2, 98, 78)), listOf(intArrayOf(2, 121, 97)), listOf(intArrayOf(2, 146, 116)),
        listOf(intArrayOf(2, 86, 68), intArrayOf(2, 87, 69)), listOf(intArrayOf(4, 101, 81)),
        listOf(intArrayOf(2, 116, 92), intArrayOf(2, 117, 93)),
    )
    // Indexed strictly by QR version (index 0 unused, V1 has no alignment pattern).
    private val alignTable: Array<IntArray> = arrayOf(
        intArrayOf(), intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26),
        intArrayOf(6, 30), intArrayOf(6, 34), intArrayOf(6, 22, 38), intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46), intArrayOf(6, 28, 50), intArrayOf(6, 30, 54), intArrayOf(6, 32, 58),
        intArrayOf(6, 34, 62),
    )

    private fun bit(value: Int, i: Int) = ((value ushr i) and 1) != 0

    private fun formatBits(mask: Int): Int {
        val data = 8 or mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun versionBits(version: Int): Int {
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        return (version shl 12) or rem
    }

    private fun maskBit(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (y / 2 + x / 3) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a
        var y = b
        var result = 0
        while (y > 0) {
            if (y and 1 != 0) result = result xor x
            y = y shr 1
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        return result
    }

    private fun polyEval(coeffs: List<Int>, x: Int): Int {
        var y = 0
        for (c in coeffs) y = gfMul(y, x) xor c
        return y
    }

    private fun decodeAndVerify(matrix: QrCodeMatrix, expected: ByteArray) {
        assertEquals("QR must include a 4-module quiet zone", 4, matrix.quietZone)
        assertEquals(matrix.moduleSize + 8, matrix.size)
        val total = matrix.toBooleanArray()
        assertEquals(matrix.size * matrix.size, total.size)
        for (i in 0 until matrix.size) {
            for (k in 0 until 4) {
                assertFalse("top quiet zone", matrix[k, i])
                assertFalse("bottom quiet zone", matrix[matrix.size - 1 - k, i])
                assertFalse("left quiet zone", matrix[i, k])
                assertFalse("right quiet zone", matrix[i, matrix.size - 1 - k])
            }
        }
        val version = matrix.version
        assertTrue(version in 1..12)
        val size = matrix.moduleSize
        assertEquals(17 + 4 * version, size)

        // Finder patterns + separators.
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                val want = dist != 2 && dist != 4
                assertEquals("finder $cx,$cy at $x,$y", want, matrix.module(y, x))
            }
        }
        // Timing pattern (only where not overwritten by an alignment pattern).
        val centers = alignTable[version]
        val alignmentCells = mutableSetOf<Pair<Int, Int>>()
        for ((i, cy) in centers.withIndex()) for ((j, cx) in centers.withIndex()) {
            if ((i == 0 && j == 0) || (i == 0 && j == centers.lastIndex) || (i == centers.lastIndex && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) {
                val x = cx + dx
                val y = cy + dy
                alignmentCells += x to y
                val want = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1
                assertEquals("alignment $cx,$cy at $x,$y", want, matrix.module(y, x))
            }
        }
        for (i in 8 until size - 8) {
            if (6 to i !in alignmentCells) assertEquals("timing row $i", i % 2 == 0, matrix.module(6, i))
            if (i to 6 !in alignmentCells) assertEquals("timing col $i", i % 2 == 0, matrix.module(i, 6))
        }

        // Format info: read both copies, verify BCH and equality.
        fun readFormat(copy: Int): Int {
            var bits = 0
            for (i in 0 until 15) {
                val dark = if (copy == 0) {
                    when {
                        i <= 5 -> matrix.module(i, 8)
                        i == 6 -> matrix.module(7, 8)
                        i == 7 -> matrix.module(8, 8)
                        i == 8 -> matrix.module(8, 7)
                        else -> matrix.module(8, 14 - i)
                    }
                } else {
                    when {
                        i <= 7 -> matrix.module(8, size - 1 - i)
                        else -> matrix.module(size - 15 + i, 8)
                    }
                }
                if (dark) bits = bits or (1 shl i)
            }
            return bits
        }
        val format0 = readFormat(0)
        val format1 = readFormat(1)
        assertEquals("format copies match", format0, format1)
        val unmasked = format0 xor 0x5412
        val dataBits = unmasked ushr 10
        var rem = dataBits
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        assertEquals("format BCH remainder", unmasked and 0x3FF, rem and 0x3FF)
        assertEquals("ECC level L", 1, (dataBits ushr 3) and 3)
        val mask = dataBits and 7
        assertEquals("mask field", mask, matrix.mask)
        assertEquals("format bits", formatBits(mask), format0)
        assertTrue("dark module", matrix.module(size - 8, 8))

        // Version info for versions 7+.
        if (version >= 7) {
            var v1 = 0
            var v2 = 0
            for (i in 0 until 18) {
                val a = size - 11 + i % 3
                val b = i / 3
                if (matrix.module(b, a)) v1 = v1 or (1 shl i)
                if (matrix.module(a, b)) v2 = v2 or (1 shl i)
            }
            assertEquals(versionBits(version), v1)
            assertEquals(versionBits(version), v2)
            var vr = version
            repeat(12) { vr = (vr shl 1) xor ((vr ushr 11) * 0x1F25) }
            assertEquals("version BCH remainder", v1 and 0xFFF, vr and 0xFFF)
            assertEquals(version, v1 ushr 12)
        }

        // Rebuild function map from the standard geometry (independent from encoder arrays).
        val fn = Array(size) { BooleanArray(size) }
        fun mark(x: Int, y: Int) { if (x in 0 until size && y in 0 until size) fn[y][x] = true }
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) mark(cx + dx, cy + dy)
        }
        for (i in 8 until size - 8) { mark(i, 6); mark(6, i) }
        for ((i, cy) in centers.withIndex()) for ((j, cx) in centers.withIndex()) {
            if ((i == 0 && j == 0) || (i == 0 && j == centers.lastIndex) || (i == centers.lastIndex && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) mark(cx + dx, cy + dy)
        }
        for (i in 0..5) mark(8, i)
        mark(8, 7); mark(8, 8); mark(7, 8)
        for (i in 9 until 15) mark(14 - i, 8)
        for (i in 0..7) mark(size - 1 - i, 8)
        for (i in 8..14) mark(8, size - 15 + i)
        mark(8, size - 8)
        if (version >= 7) for (i in 0 until 18) {
            mark(size - 11 + i % 3, i / 3)
            mark(i / 3, size - 11 + i % 3)
        }
        val rawBits = mutableListOf<Int>()
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                val upward = ((right + 1) and 2) == 0
                val y = if (upward) size - 1 - vert else vert
                for (j in 0 until 2) {
                    val x = right - j
                    if (!fn[y][x]) {
                        var dark = matrix.module(y, x)
                        if (maskBit(mask, x, y)) dark = !dark
                        rawBits += if (dark) 1 else 0
                    }
                }
            }
            right -= 2
        }
        val blocks = blockTable[version]
        val totalCodewords = blocks.sumOf { it[0] * it[1] }
        assertTrue(rawBits.size >= totalCodewords * 8)
        val codewords = IntArray(totalCodewords) { i ->
            var value = 0
            for (b in 0 until 8) value = (value shl 1) or rawBits[i * 8 + b]
            value
        }
        val blockDefs = mutableListOf<Pair<Int, Int>>() // data length, ecc length
        for (group in blocks) repeat(group[0]) { blockDefs += group[2] to (group[1] - group[2]) }
        val dataBlocks = List(blockDefs.size) { mutableListOf<Int>() }
        var at = 0
        val maxData = blockDefs.maxOf { it.first }
        for (i in 0 until maxData) for ((bi, def) in blockDefs.withIndex()) {
            if (i < def.first) dataBlocks[bi] += codewords[at++]
        }
        val eccBlocks = List(blockDefs.size) { mutableListOf<Int>() }
        val eccLen = blockDefs.first().second
        for (i in 0 until eccLen) for ((bi, def) in blockDefs.withIndex()) {
            assertEquals(eccLen, def.second)
            eccBlocks[bi] += codewords[at++]
        }
        assertEquals(totalCodewords, at)
        // RS check by evaluating every block polynomial at all roots alpha^j.
        for (bi in blockDefs.indices) {
            val full = dataBlocks[bi] + eccBlocks[bi]
            var x = 1
            for (j in 0 until eccLen) {
                assertEquals("RS syndrome block $bi root $j", 0, polyEval(full, x))
                x = gfMul(x, 2)
            }
        }
        val data = dataBlocks.flatten()
        val bitStream = data.flatMap { value -> (7 downTo 0).map { (value ushr it) and 1 } }
        var pos = 0
        fun readBits(n: Int): Int {
            var value = 0
            repeat(n) { value = (value shl 1) or bitStream[pos++] }
            return value
        }
        assertEquals("byte mode", 4, readBits(4))
        val countBits = if (version <= 9) 8 else 16
        val count = readBits(countBits)
        assertEquals(expected.size, count)
        val rebuilt = ByteArray(count) { readBits(8).toByte() }
        assertArrayEquals(expected, rebuilt)
        // Remaining data bits after the payload must be terminator zeros + pad bytes EC/11.
        val remaining = bitStream.drop(pos)
        assertTrue(remaining.isNotEmpty())
        val padStart = ((pos + 4 + 7) / 8) * 8
        val padValues = data.drop(padStart / 8)
        assertTrue(padValues.all { it == 0xEC || it == 0x11 })
    }

    @Test fun encodes150ByteBilibiliScanUrlAndDecodesByteForByte() {
        val base = "https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&callback=close&qrcode_key="
        val tail = "&from=share"
        val pad = 150 - base.length - tail.length
        assertTrue(pad > 0)
        val url = base + "A".repeat(pad) + tail
        assertEquals(150, url.length)
        val bytes = url.toByteArray(Charsets.UTF_8)
        val matrix = QrCode.encode(url)
        assertEquals("150-byte URL must use Version 7", 7, matrix.version)
        assertTrue(matrix.size >= 21 + 8)
        decodeAndVerify(matrix, bytes)
    }

    @Test fun encodes300ByteBilibiliScanUrlAndDecodesByteForByte() {
        val base = "https://passport.bilibili.com/h5-app/passport/login/scan?navhide=1&callback=close&qrcode_key="
        val tail = "&from=share"
        val pad = 300 - base.length - tail.length
        assertTrue(pad > 0)
        val url = base + "Z9_-".repeat(100).take(pad) + tail
        assertEquals(300, url.length)
        val bytes = url.toByteArray(Charsets.UTF_8)
        val matrix = QrCode.encode(url)
        assertTrue(matrix.version >= 10)
        decodeAndVerify(matrix, bytes)
    }

    @Test fun utf8ByteModeRoundTripsAndRejectsOversize() {
        val text = "【测试】https://b23.tv/abc1234 " + "字幕".repeat(40)
        val bytes = text.toByteArray(Charsets.UTF_8)
        decodeAndVerify(QrCode.encode(text), bytes)
        assertThrows(IllegalArgumentException::class.java) { QrCode.encode("A".repeat(400)) }
    }
}
