// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.qr

/**
 * A minimal immutable module matrix (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §3.5).
 * Row-major, one `Boolean` per module, no quiet zone (the renderer adds it).
 */
class BooleanMatrix(val size: Int) {

    init {
        require(size in 21..177) { "a QR matrix is 21..177 modules" }
    }

    internal val modules: Array<BooleanArray> = Array(size) { BooleanArray(size) }

    operator fun get(row: Int, col: Int): Boolean = modules[row][col]

    internal fun set(row: Int, col: Int, dark: Boolean) {
        modules[row][col] = dark
    }

    fun copy(): BooleanMatrix = BooleanMatrix(size).also { copy ->
        for (row in 0 until size) modules[row].copyInto(copy.modules[row])
    }

    /** Test/debug rendering; the production renderer is `features/pairing/QrView`. */
    fun render(aspect: (Boolean) -> Char): String = buildString {
        for (row in 0 until size) {
            for (col in 0 until size) append(aspect(this@BooleanMatrix[row, col]))
            append('\n')
        }
    }
}

/** Error-correction level; only [M] is implemented (other levels return null). */
enum class QrEcc { L, M, Q, H }

/** Error-correction level M, versions 1–10, byte mode (`G §3.2–§3.3`). */
object QrMatrix {

    const val MIN_VERSION: Int = 1
    const val MAX_VERSION: Int = 10
    const val QUIET_ZONE_MODULES: Int = 4

    private val TOTAL_CODEWORDS = intArrayOf(0, 26, 44, 70, 100, 134, 172, 196, 242, 292, 346)
    private val ECC_PER_BLOCK = intArrayOf(0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val BLOCK_COUNT = intArrayOf(0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
    private val ALIGNMENT = arrayOf(
        intArrayOf(), intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22),
        intArrayOf(6, 26), intArrayOf(6, 30), intArrayOf(6, 34),
        intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50),
    )

    private const val FORMAT_XOR = 0x5412
    private const val VERSION_XOR = 0x1F25
    private const val PAD_A = 0xEC
    private const val PAD_B = 0x11

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var value = 1
        for (index in 0 until 255) {
            EXP[index] = value
            LOG[value] = index
            value = value shl 1
            if (value and 0x100 != 0) value = value xor 0x11D
        }
        for (index in 255 until 512) EXP[index] = EXP[index - 255]
        check(EXP[255] == 1) { "GF(256) tables are inconsistent" }
    }

    /** A drawn region, inclusive coordinates. */
    data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val size: Int get() = right - left + 1
    }

    fun dataCodewords(version: Int): Int {
        require(version in MIN_VERSION..MAX_VERSION)
        return TOTAL_CODEWORDS[version] - ECC_PER_BLOCK[version] * BLOCK_COUNT[version]
    }

    fun eccCodewordsPerBlock(version: Int): Int = ECC_PER_BLOCK[version]

    fun blockCount(version: Int): Int = BLOCK_COUNT[version]

    fun countBits(version: Int): Int = if (version <= 9) 8 else 16

    /** `(dataCodewords * 8 - 4 - countBits) / 8` — the derived capacity, pinned by a test. */
    fun capacityBytes(version: Int, ecc: QrEcc = QrEcc.M): Int {
        if (ecc != QrEcc.M) return 0
        return (dataCodewords(version) * 8 - 4 - countBits(version)) / 8
    }

    fun versionFor(byteCount: Int, ecc: QrEcc = QrEcc.M): Int? {
        if (ecc != QrEcc.M || byteCount <= 0) return null
        for (version in MIN_VERSION..MAX_VERSION) if (byteCount <= capacityBytes(version, ecc)) return version
        return null
    }

    fun matrixSize(version: Int): Int = 17 + 4 * version

    /** The three 7×7 finder patterns with their one-module light separators (9×9 regions). */
    fun finders(version: Int): List<Region> {
        val size = matrixSize(version)
        return listOf(
            Region(-1, -1, 7, 7),
            Region(size - 8, -1, size, 7),
            Region(-1, size - 8, 7, size),
        )
    }

    /** The two timing lines, excluding the finder-overlapped ends. */
    fun timing(version: Int): List<Pair<Int, Int>> {
        val size = matrixSize(version)
        val points = ArrayList<Pair<Int, Int>>(2 * (size - 16))
        for (index in 8..size - 9) {
            points.add(6 to index)
            points.add(index to 6)
        }
        return points
    }

    fun alignmentCenters(version: Int): List<Int> = ALIGNMENT[version].toList()

    /** The 5×5 alignment patterns actually drawn (finder collisions skipped). */
    fun alignmentPatterns(version: Int): List<Region> {
        val centers = ALIGNMENT[version]
        val regions = ArrayList<Region>()
        for (row in centers.indices) {
            for (column in centers.indices) {
                val coincides = (row == 0 && column == 0) ||
                    (row == 0 && column == centers.size - 1) ||
                    (row == centers.size - 1 && column == 0)
                if (coincides) continue
                regions.add(Region(centers[column] - 2, centers[row] - 2, centers[column] + 2, centers[row] + 2))
            }
        }
        return regions
    }

    /** 15-bit format value (BCH(15,5) + 0x5412) for [ecc]/[mask]. */
    fun formatBits(ecc: QrEcc, mask: Int): Int {
        require(mask in 0..7)
        val level = when (ecc) {
            QrEcc.L -> 0b01
            QrEcc.M -> 0b00
            QrEcc.Q -> 0b11
            QrEcc.H -> 0b10
        }
        val data = (level shl 3) or mask
        var remainder = data
        for (index in 0 until 10) remainder = (remainder shl 1) xor ((remainder ushr 9) * 0x537)
        return ((data shl 10) or remainder) xor FORMAT_XOR
    }

    /** 18-bit version value (BCH(18,6) + 0x1F25), versions 7–10. */
    fun versionBits(version: Int): Int {
        require(version in 7..MAX_VERSION)
        var remainder = version
        for (index in 0 until 12) remainder = (remainder shl 1) xor ((remainder ushr 11) * VERSION_XOR)
        return (version shl 12) or remainder
    }

    fun maskBit(mask: Int, row: Int, col: Int): Boolean = when (mask) {
        0 -> (row + col) % 2 == 0
        1 -> row % 2 == 0
        2 -> col % 3 == 0
        3 -> (row + col) % 3 == 0
        4 -> (row / 2 + col / 3) % 2 == 0
        5 -> (row * col) % 2 + (row * col) % 3 == 0
        6 -> ((row * col) % 2 + (row * col) % 3) % 2 == 0
        7 -> ((row + col) % 2 + (row * col) % 3) % 2 == 0
        else -> false
    }

    /** Encodes [text] (UTF-8, byte mode). Null when it does not fit, or for an unimplemented ECC level. */
    fun encode(text: String, ecc: QrEcc = QrEcc.M): BooleanMatrix? =
        encode(text.toByteArray(Charsets.UTF_8), ecc)

    fun encode(payload: ByteArray, ecc: QrEcc = QrEcc.M): BooleanMatrix? {
        if (ecc != QrEcc.M || payload.isEmpty()) return null
        val version = versionFor(payload.size, ecc) ?: return null
        val data = buildDataCodewords(payload, version)
        val codewords = interleave(data, version)
        val base = buildBaseMatrix(version)
        placeData(base, codewords)
        var best: BooleanMatrix? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val candidate = base.matrix.copy()
            applyMask(base, candidate, mask)
            drawFormatBits(candidate, mask)
            // The dark module is always dark and is written after the format bits (it shares the
            // last row of the second format copy, exactly as the specification lays it out).
            candidate.set(4 * version + 9, 8, true)
            val score = penalty(candidate)
            if (score < bestPenalty) {
                bestPenalty = score
                best = candidate
            }
        }
        return best
    }

    // ------------------------------------------------------------------ bit stream

    private class BitBuilder(private val capacityBits: Int) {
        private val bits = BooleanArray(capacityBits)
        private var length = 0
        val bitLength: Int get() = length

        fun append(value: Int, count: Int) {
            for (index in count - 1 downTo 0) {
                check(length < bits.size) { "bitstream overflow" }
                bits[length++] = ((value ushr index) and 1) != 0
            }
        }

        fun toCodewords(): ByteArray {
            val out = ByteArray(bits.size / 8)
            for (index in bits.indices) {
                if (bits[index]) out[index ushr 3] = (out[index ushr 3].toInt() or (1 shl (7 - (index and 7)))).toByte()
            }
            return out
        }
    }

    private fun buildDataCodewords(payload: ByteArray, version: Int): ByteArray {
        val codewords = dataCodewords(version)
        val builder = BitBuilder(codewords * 8)
        builder.append(0b0100, 4)
        builder.append(payload.size, countBits(version))
        for (byte in payload) builder.append(byte.toInt() and 0xFF, 8)
        repeat(minOf(4, codewords * 8 - builder.bitLength)) { builder.append(0, 1) }
        while (builder.bitLength % 8 != 0) builder.append(0, 1)
        var pad = true
        while (builder.bitLength < codewords * 8) {
            builder.append(if (pad) PAD_A else PAD_B, 8)
            pad = !pad
        }
        return builder.toCodewords()
    }

    private fun interleave(data: ByteArray, version: Int): ByteArray {
        val blocks = BLOCK_COUNT[version]
        val eccLength = ECC_PER_BLOCK[version]
        val shortLength = data.size / blocks
        val longBlocks = data.size % blocks
        val shortBlocks = blocks - longBlocks
        val dataBlocks = ArrayList<ByteArray>(blocks)
        val eccBlocks = ArrayList<ByteArray>(blocks)
        var offset = 0
        for (index in 0 until blocks) {
            val length = shortLength + if (index >= shortBlocks) 1 else 0
            val block = data.copyOfRange(offset, offset + length)
            offset += length
            dataBlocks.add(block)
            eccBlocks.add(reedSolomon(block, eccLength))
        }
        val out = ByteArray(data.size + eccLength * blocks)
        var cursor = 0
        for (round in 0 until shortLength + 1) {
            for (index in 0 until blocks) {
                val block = dataBlocks[index]
                if (round < block.size) out[cursor++] = block[round]
            }
        }
        for (round in 0 until eccLength) {
            for (index in 0 until blocks) out[cursor++] = eccBlocks[index][round]
        }
        return out
    }

    /** Reed–Solomon remainder over GF(256) (primitive 0x11D), public for the syndrome tests. */
    fun reedSolomon(data: ByteArray, eccLength: Int): ByteArray {
        require(eccLength in 1..68)
        val generator = generatorPolynomial(eccLength)
        val remainder = ByteArray(eccLength)
        for (byte in data) {
            val factor = (byte.toInt() and 0xFF) xor (remainder[0].toInt() and 0xFF)
            System.arraycopy(remainder, 1, remainder, 0, eccLength - 1)
            remainder[eccLength - 1] = 0
            for (index in 0 until eccLength) {
                remainder[index] = (remainder[index].toInt() xor
                    multiply(generator[index + 1].toInt() and 0xFF, factor)).toByte()
            }
        }
        return remainder
    }

    private fun generatorPolynomial(degree: Int): ByteArray {
        var polynomial = byteArrayOf(1)
        for (index in 0 until degree) {
            val root = EXP[index]
            val next = ByteArray(polynomial.size + 1)
            for (position in polynomial.indices) {
                next[position] = (next[position].toInt() xor (polynomial[position].toInt() and 0xFF)).toByte()
                next[position + 1] = (next[position + 1].toInt() xor multiply(polynomial[position].toInt() and 0xFF, root)).toByte()
            }
            polynomial = next
        }
        return polynomial
    }

    private fun multiply(left: Int, right: Int): Int =
        if (left == 0 || right == 0) 0 else EXP[LOG[left] + LOG[right]]

    // ------------------------------------------------------------- matrix drawing

    private class Base(val matrix: BooleanMatrix, val function: Array<BooleanArray>)

    private fun buildBaseMatrix(version: Int): Base {
        val size = matrixSize(version)
        val matrix = BooleanMatrix(size)
        val function = Array(size) { BooleanArray(size) }

        fun set(row: Int, col: Int, dark: Boolean) {
            if (row !in 0 until size || col !in 0 until size) return
            matrix.set(row, col, dark)
            function[row][col] = true
        }

        // Timing first (finders overwrite the ends).
        for (index in 0 until size) {
            set(6, index, index % 2 == 0)
            set(index, 6, index % 2 == 0)
        }
        for ((centerRow, centerCol) in listOf(3 to 3, 3 to size - 4, size - 4 to 3)) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val distance = maxOf(kotlin.math.abs(dy), kotlin.math.abs(dx))
                    set(centerRow + dy, centerCol + dx, distance != 2 && distance != 4)
                }
            }
        }
        for (region in alignmentPatterns(version)) {
            val centerRow = (region.top + region.bottom) / 2
            val centerCol = (region.left + region.right) / 2
            for (row in region.top..region.bottom) {
                for (col in region.left..region.right) {
                    set(row, col, maxOf(kotlin.math.abs(row - centerRow), kotlin.math.abs(col - centerCol)) != 1)
                }
            }
        }
        // Reserve the two format strips (row 8 / column 8) before any data is placed.
        for (index in 0..8) {
            function[index][8] = true
            function[8][index] = true
        }
        for (index in 0..7) {
            function[size - 1 - index][8] = true
            function[8][size - 1 - index] = true
        }
        drawFormatBits(matrix, 0)
        set(4 * version + 9, 8, true) // dark module
        if (version >= 7) {
            var remainder = version
            for (index in 0 until 12) remainder = (remainder shl 1) xor ((remainder ushr 11) * VERSION_XOR)
            val bits = (version shl 12) or remainder
            for (index in 0 until 18) {
                val dark = ((bits ushr index) and 1) != 0
                set(index / 3, size - 11 + index % 3, dark)
                set(size - 11 + index % 3, index / 3, dark)
            }
        }
        return Base(matrix, function)
    }

    private fun applyMask(base: Base, matrix: BooleanMatrix, mask: Int) {
        for (row in 0 until matrix.size) {
            for (col in 0 until matrix.size) {
                if (base.function[row][col]) continue
                if (maskBit(mask, row, col)) matrix.set(row, col, !matrix[row, col])
            }
        }
    }

    private fun placeData(base: Base, codewords: ByteArray) {
        val matrix = base.matrix
        val size = matrix.size
        val totalBits = codewords.size * 8
        var bitIndex = 0
        var right = size - 1
        while (right >= 1) {
            val pair = if (right == 6) 5 else right
            for (vertical in 0 until size) {
                for (offset in 0..1) {
                    val col = pair - offset
                    val upward = ((pair + 1) and 2) == 0
                    val row = if (upward) size - 1 - vertical else vertical
                    if (!base.function[row][col] && bitIndex < totalBits) {
                        val byte = codewords[bitIndex ushr 3].toInt() and 0xFF
                        matrix.set(row, col, ((byte ushr (7 - (bitIndex and 7))) and 1) != 0)
                        bitIndex++
                    }
                }
            }
            right = pair - 2
        }
    }

    private fun drawFormatBits(matrix: BooleanMatrix, mask: Int) {
        val size = matrix.size
        val bits = formatBits(QrEcc.M, mask)
        fun bit(index: Int): Boolean = ((bits ushr index) and 1) != 0

        for (index in 0..5) matrix.set(index, 8, bit(index))
        matrix.set(7, 8, bit(6))
        matrix.set(8, 8, bit(7))
        matrix.set(8, 7, bit(8))
        for (index in 9..14) matrix.set(8, 14 - index, bit(index))
        for (index in 0..7) matrix.set(size - 1 - index, 8, bit(index))
        for (index in 8..14) matrix.set(8, size - 15 + index, bit(index))
    }

    /** Total penalty of a finished symbol; public for the penalty tests. */
    fun penalty(matrix: BooleanMatrix): Int {
        val size = matrix.size
        var score = 0
        for (row in 0 until size) {
            var run = 1
            for (col in 1 until size) {
                if (matrix[row, col] == matrix[row, col - 1]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (col in 0 until size) {
            var run = 1
            for (row in 1 until size) {
                if (matrix[row, col] == matrix[row - 1, col]) run++ else {
                    if (run >= 5) score += 3 + (run - 5)
                    run = 1
                }
            }
            if (run >= 5) score += 3 + (run - 5)
        }
        for (row in 0 until size - 1) {
            for (col in 0 until size - 1) {
                val colour = matrix[row, col]
                if (colour == matrix[row, col + 1] && colour == matrix[row + 1, col] && colour == matrix[row + 1, col + 1]) {
                    score += 3
                }
            }
        }
        val trailA = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
        val trailB = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)
        for (row in 0 until size) {
            for (col in 0..size - 11) {
                var a = true
                var b = true
                for (index in 0 until 11) {
                    if (matrix[row, col + index] != trailA[index]) a = false
                    if (matrix[row, col + index] != trailB[index]) b = false
                }
                if (a) score += 40
                if (b) score += 40
            }
        }
        for (col in 0 until size) {
            for (row in 0..size - 11) {
                var a = true
                var b = true
                for (index in 0 until 11) {
                    if (matrix[row + index, col] != trailA[index]) a = false
                    if (matrix[row + index, col] != trailB[index]) b = false
                }
                if (a) score += 40
                if (b) score += 40
            }
        }
        var dark = 0
        for (row in 0 until size) for (col in 0 until size) if (matrix[row, col]) dark++
        val total = size * size
        val k = kotlin.math.abs(dark * 20 - total * 10) / total
        score += k * 10
        return score
    }
}
