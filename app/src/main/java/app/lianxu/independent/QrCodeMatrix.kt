package app.lianxu.independent

import kotlin.math.abs
import kotlin.math.max

/**
 * Pure-Kotlin QR Code encoder (Byte mode, ECC level L, versions 1..12).
 * Supports up to 367 UTF-8 bytes, enough for the 150-300 byte Bilibili login URLs.
 * The returned matrix includes a strict 4-module quiet zone on every side.
 */
internal class QrCodeMatrix(
    val version: Int,
    val moduleSize: Int,
    private val modules: BooleanArray,
    val mask: Int,
) {
    val quietZone: Int = 4
    val size: Int = moduleSize + quietZone * 2

    fun module(row: Int, col: Int): Boolean =
        row in 0 until moduleSize && col in 0 until moduleSize && modules[row * moduleSize + col]

    /** Full rendered matrix coordinates including the white quiet zone. */
    operator fun get(row: Int, col: Int): Boolean {
        if (row !in 0 until size || col !in 0 until size) return false
        return module(row - quietZone, col - quietZone)
    }

    fun toBooleanArray(): BooleanArray = BooleanArray(size * size) { i -> get(i / size, i % size) }
}

internal object QrCode {
    private val dataCodewords = intArrayOf(0, 19, 34, 55, 80, 108, 136, 156, 194, 232, 274, 324, 370)
    // Compact block table for ECC L: each entry is list of (count, totalCodewords, dataCodewordsPerBlock).
    private val blocks: Array<List<IntArray>> = arrayOf(
        emptyList(),
        listOf(intArrayOf(1, 26, 19)),
        listOf(intArrayOf(1, 44, 34)),
        listOf(intArrayOf(1, 70, 55)),
        listOf(intArrayOf(1, 100, 80)),
        listOf(intArrayOf(1, 134, 108)),
        listOf(intArrayOf(2, 86, 68)),
        listOf(intArrayOf(2, 98, 78)),
        listOf(intArrayOf(2, 121, 97)),
        listOf(intArrayOf(2, 146, 116)),
        listOf(intArrayOf(2, 86, 68), intArrayOf(2, 87, 69)),
        listOf(intArrayOf(4, 101, 81)),
        listOf(intArrayOf(2, 116, 92), intArrayOf(2, 117, 93)),
    )
    // Indexed strictly by QR version: index 0 unused, V1 has no alignment pattern.
    private val alignmentCenters: Array<IntArray> = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
        intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42),
        intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
        intArrayOf(6, 30, 54),
        intArrayOf(6, 32, 58),
        intArrayOf(6, 34, 62),
    )
    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) gfExp[i] = gfExp[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun rsGenerator(degree: Int): IntArray {
        // Low-order first coefficients, monic of length degree+1.
        var gen = intArrayOf(1)
        var root = 1
        repeat(degree) {
            val next = IntArray(gen.size + 1)
            for (i in gen.indices) {
                next[i] = next[i] xor gfMul(gen[i], root)
                next[i + 1] = next[i + 1] xor gen[i]
            }
            gen = next
            root = gfMul(root, 2)
        }
        return gen
    }

    private fun rsRemainder(data: ByteArray, degree: Int): IntArray {
        val gen = rsGenerator(degree)
        val rem = IntArray(degree)
        for (byte in data) {
            val factor = (byte.toInt() and 0xFF) xor rem[0]
            for (i in 0 until degree - 1) rem[i] = rem[i + 1]
            rem[degree - 1] = 0
            if (factor != 0) {
                for (i in 0 until degree) rem[i] = rem[i] xor gfMul(gen[degree - 1 - i], factor)
            }
        }
        return rem
    }

    fun encode(text: String): QrCodeMatrix = encode(text.toByteArray(Charsets.UTF_8))

    fun encode(data: ByteArray): QrCodeMatrix {
        require(data.isNotEmpty()) { "二维码内容不能为空" }
        var version = 0
        for (v in 1..12) {
            val countBits = if (v <= 9) 8 else 16
            val needed = 4 + countBits + data.size * 8
            if (needed <= dataCodewords[v] * 8) {
                version = v
                break
            }
        }
        require(version > 0) { "二维码内容过长" }
        val codewords = buildCodewords(version, data)
        var best: QrCodeMatrix? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val matrix = buildMatrix(version, codewords, mask)
            val penalty = penalty(matrix, version)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                best = QrCodeMatrix(version, 17 + 4 * version, matrix, mask)
            }
        }
        return requireNotNull(best)
    }

    private fun buildCodewords(version: Int, data: ByteArray): ByteArray {
        val capacity = dataCodewords[version] * 8
        val bits = mutableListOf<Int>()
        fun append(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits += ((value ushr i) and 1)
        }
        append(4, 4)
        append(data.size, if (version <= 9) 8 else 16)
        for (b in data) append(b.toInt() and 0xFF, 8)
        val terminator = minOf(4, capacity - bits.size)
        append(0, terminator)
        while (bits.size % 8 != 0) bits += 0
        val bytes = ArrayList<Byte>(dataCodewords[version])
        var i = 0
        while (i < bits.size) {
            var value = 0
            for (j in 0 until 8) value = (value shl 1) or bits[i + j]
            bytes += value.toByte()
            i += 8
        }
        var pad = 0xEC
        while (bytes.size < dataCodewords[version]) {
            bytes += pad.toByte()
            pad = if (pad == 0xEC) 0x11 else 0xEC
        }
        val dataBlocks = mutableListOf<ByteArray>()
        val eccBlocks = mutableListOf<ByteArray>()
        var offset = 0
        for (group in blocks[version]) {
            repeat(group[0]) {
                val total = group[1]
                val dataLen = group[2]
                val block = bytes.subList(offset, offset + dataLen).toByteArray()
                offset += dataLen
                dataBlocks += block
                val ecc = rsRemainder(block, total - dataLen)
                eccBlocks += ByteArray(ecc.size) { index -> ecc[index].toByte() }
            }
        }
        check(offset == bytes.size)
        val result = ByteArray(blocks[version].sumOf { it[0] * it[1] })
        var at = 0
        val maxData = dataBlocks.maxOf { it.size }
        for (i in 0 until maxData) {
            for (block in dataBlocks) if (i < block.size) result[at++] = block[i]
        }
        val eccLen = eccBlocks.first().size
        for (i in 0 until eccLen) {
            for (block in eccBlocks) result[at++] = block[i]
        }
        check(at == result.size)
        return result
    }

    private fun formatBits(mask: Int): Int {
        val data = (1 shl 3) or mask // ECC level L = 01
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun versionBits(version: Int): Int {
        var rem = version
        repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
        return (version shl 12) or rem
    }

    private fun buildMatrix(version: Int, codewords: ByteArray, mask: Int): BooleanArray {
        val size = 17 + 4 * version
        val modules = BooleanArray(size * size)
        val function = BooleanArray(size * size)
        fun setFunction(x: Int, y: Int, dark: Boolean) {
            if (x !in 0 until size || y !in 0 until size) return
            modules[y * size + x] = dark
            function[y * size + x] = true
        }
        fun drawFormat(maskValue: Int) {
            val bits = formatBits(maskValue)
            for (i in 0..5) setFunction(8, i, bit(bits, i))
            setFunction(8, 7, bit(bits, 6))
            setFunction(8, 8, bit(bits, 7))
            setFunction(7, 8, bit(bits, 8))
            for (i in 9 until 15) setFunction(14 - i, 8, bit(bits, i))
            for (i in 0..7) setFunction(size - 1 - i, 8, bit(bits, i))
            for (i in 8..14) setFunction(8, size - 15 + i, bit(bits, i))
            setFunction(8, size - 8, true)
        }
        fun drawFinder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = max(abs(dx), abs(dy))
                setFunction(cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
        drawFinder(3, 3)
        drawFinder(size - 4, 3)
        drawFinder(3, size - 4)
        for (i in 8 until size - 8) {
            setFunction(i, 6, i % 2 == 0)
            setFunction(6, i, i % 2 == 0)
        }
        val centers = alignmentCenters[version]
        for ((i, cy) in centers.withIndex()) for ((j, cx) in centers.withIndex()) {
            if ((i == 0 && j == 0) || (i == 0 && j == centers.lastIndex) ||
                (i == centers.lastIndex && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) {
                val dist = max(abs(dx), abs(dy))
                setFunction(cx + dx, cy + dy, dist != 1)
            }
        }
        drawFormat(0)
        if (version >= 7) {
            val bits = versionBits(version)
            for (i in 0 until 18) {
                val dark = bit(bits, i)
                val a = size - 11 + i % 3
                val b = i / 3
                setFunction(a, b, dark)
                setFunction(b, a, dark)
            }
        }
        var bitIndex = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                val upward = ((right + 1) and 2) == 0
                val y = if (upward) size - 1 - vert else vert
                for (j in 0 until 2) {
                    val x = right - j
                    val index = y * size + x
                    if (!function[index]) {
                        var dark = false
                        if (bitIndex < codewords.size * 8) {
                            dark = ((codewords[bitIndex ushr 3].toInt() ushr (7 - (bitIndex and 7))) and 1) != 0
                        }
                        modules[index] = dark
                        bitIndex++
                    }
                }
            }
            right -= 2
        }
        for (y in 0 until size) for (x in 0 until size) {
            val index = y * size + x
            if (!function[index] && maskBit(mask, x, y)) modules[index] = !modules[index]
        }
        drawFormat(mask)
        return modules
    }

    private fun bit(value: Int, index: Int) = ((value ushr index) and 1) != 0

    internal fun maskBit(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (y / 2 + x / 3) % 2 == 0
        5 -> (x * y) % 2 + (x * y) % 3 == 0
        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
    }

    private fun penalty(modules: BooleanArray, version: Int): Int {
        val size = 17 + 4 * version
        var score = 0
        fun dark(x: Int, y: Int) = modules[y * size + x]
        for (y in 0 until size) {
            var runColor = dark(0, y)
            var run = 1
            for (x in 1 until size) {
                if (dark(x, y) == runColor) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    runColor = dark(x, y); run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (x in 0 until size) {
            var runColor = dark(x, 0)
            var run = 1
            for (y in 1 until size) {
                if (dark(x, y) == runColor) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    runColor = dark(x, y); run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1) {
            val c = dark(x, y)
            if (dark(x + 1, y) == c && dark(x, y + 1) == c && dark(x + 1, y + 1) == c) score += 3
        }
        val pattern = booleanArrayOf(true, false, true, true, true, false, true)
        fun finderLike(get: (Int) -> Boolean, start: Int, length: Int): Boolean {
            if (start < 0 || start + 6 >= length) return false
            for (i in 0 until 7) if (get(start + i) != pattern[i]) return false
            var lightBefore = true
            for (i in 1..4) {
                val at = start - i
                if (at >= 0 && get(at)) lightBefore = false
            }
            var lightAfter = true
            for (i in 7..10) {
                val at = start + i
                if (at < length && get(at)) lightAfter = false
            }
            return lightBefore || lightAfter
        }
        for (y in 0 until size) for (x in 0..size - 7) {
            if (finderLike({ dark(it, y) }, x, size)) score += 40
        }
        for (x in 0 until size) for (y in 0..size - 7) {
            if (finderLike({ dark(x, it) }, y, size)) score += 40
        }
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val percent = darkCount * 100 / modules.size
        score += (abs(percent - 50) / 5) * 10
        return score
    }
}
