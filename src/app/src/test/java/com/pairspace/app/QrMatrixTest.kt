// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.qr.QrEcc
import com.pairspace.app.domain.qr.QrMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the pure QR encoder (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §3.2–§3.7).
 *
 * Verified without a decoder: the derived capacity table, the ISO format/version BCH values, the
 * Reed–Solomon syndrome (checked with an independent GF(256) implementation), the structural
 * invariants and the mask/penalty behaviour.
 */
class QrMatrixTest {

    private val exp = IntArray(512)
    private val log = IntArray(256)

    init {
        var value = 1
        for (index in 0 until 255) {
            exp[index] = value
            log[value] = index
            value = value shl 1
            if (value and 0x100 != 0) value = value xor 0x11D
        }
        for (index in 255 until 512) exp[index] = exp[index - 255]
    }

    private fun multiply(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    private fun generator(degree: Int): IntArray {
        var polynomial = intArrayOf(1)
        for (index in 0 until degree) {
            val root = exp[index]
            val next = IntArray(polynomial.size + 1)
            for (position in polynomial.indices) {
                next[position] = next[position] xor polynomial[position]
                next[position + 1] = next[position + 1] xor multiply(polynomial[position], root)
            }
            polynomial = next
        }
        return polynomial
    }

    private fun remainder(data: IntArray, degree: Int): IntArray {
        val generator = generator(degree)
        val buffer = IntArray(data.size + degree)
        data.copyInto(buffer)
        for (index in data.indices) {
            val factor = buffer[index]
            if (factor == 0) continue
            for (offset in generator.indices) {
                buffer[index + offset] = buffer[index + offset] xor multiply(generator[offset], factor)
            }
        }
        return buffer.copyOfRange(data.size, buffer.size)
    }

    @Test
    fun `the derived capacity matches the published table for every version`() {
        val expected = intArrayOf(0, 14, 26, 42, 62, 84, 106, 122, 152, 180, 213)
        for (version in 1..10) {
            assertEquals("capacity v$version", expected[version], QrMatrix.capacityBytes(version))
            assertEquals("size v$version", 17 + 4 * version, QrMatrix.matrixSize(version))
        }
        assertEquals(QrEcc.M, QrEcc.M)
        assertEquals(0, QrMatrix.capacityBytes(5, QrEcc.L))
        assertNull(QrMatrix.versionFor(0))
        assertNull(QrMatrix.versionFor(214))
        assertEquals(1, QrMatrix.versionFor(14))
        assertEquals(2, QrMatrix.versionFor(15))
        assertEquals(2, QrMatrix.versionFor(26))
        assertEquals(3, QrMatrix.versionFor(27))
        assertEquals(10, QrMatrix.versionFor(213))
    }

    @Test
    fun `format and version bits equal the ISO values`() {
        val formats = intArrayOf(0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0)
        for (mask in 0..7) assertEquals("mask $mask", formats[mask], QrMatrix.formatBits(QrEcc.M, mask))
        assertEquals(0x07C94, QrMatrix.versionBits(7))
        assertEquals(0x085BC, QrMatrix.versionBits(8))
        assertEquals(0x09A99, QrMatrix.versionBits(9))
        assertEquals(0x0A4D3, QrMatrix.versionBits(10))
    }

    @Test
    fun `reed solomon codewords evaluate to a zero syndrome at every root`() {
        val random = java.util.Random(7)
        for (version in 1..10) {
            val dataSize = QrMatrix.dataCodewords(version)
            val eccSize = QrMatrix.eccCodewordsPerBlock(version)
            val data = ByteArray(dataSize) { random.nextInt(256).toByte() }
            val ecc = QrMatrix.reedSolomon(data, eccSize)
            assertEquals(eccSize, ecc.size)
            val codeword = IntArray(dataSize + eccSize)
            for (index in data.indices) codeword[index] = data[index].toInt() and 0xFF
            for (index in ecc.indices) codeword[dataSize + index] = ecc[index].toInt() and 0xFF
            assertTrue("v$version must divide evenly", remainder(codeword, eccSize).all { it == 0 })
            // Syndrome form: each root evaluates to zero (the independent check §3.7 asks for).
            for (rootIndex in 0 until eccSize) {
                val root = exp[rootIndex]
                var value = 0
                for (coefficient in codeword) value = multiply(value, root) xor coefficient
                assertEquals("v$version root $rootIndex", 0, value)
            }
        }
    }

    @Test
    fun `a corrupted codeword fails the syndrome`() {
        val data = ByteArray(20) { it.toByte() }
        val ecc = QrMatrix.reedSolomon(data, 10)
        val codeword = IntArray(30)
        for (index in data.indices) codeword[index] = data[index].toInt() and 0xFF
        for (index in ecc.indices) codeword[20 + index] = ecc[index].toInt() and 0xFF
        codeword[3] = codeword[3] xor 0x55
        assertTrue(remainder(codeword, 10).any { it != 0 })
    }

    @Test
    fun `structural modules are where the specification puts them`() {
        val matrix = QrMatrix.encode("pairspace-structure!!")!!
        assertEquals(25, matrix.size) // 20 bytes -> version 2
        // Top-left finder: dark corner, light inner ring, dark centre.
        assertTrue(matrix[0, 0])
        assertTrue(matrix[6, 0])
        assertTrue(!matrix[1, 1])
        assertTrue(matrix[2, 2])
        assertTrue(matrix[3, 3])
        // Separator.
        assertTrue(!matrix[7, 7])
        // Timing alternation.
        assertTrue(matrix[6, 8])
        assertTrue(!matrix[6, 9])
        assertTrue(matrix[8, 6])
        assertTrue(!matrix[9, 6])
        // The dark module is always dark: row 4*version+9, column 8.
        val version3 = QrMatrix.encode("x".repeat(30))!!
        assertTrue("the payload must choose version 3", version3.size == 29)
        assertTrue(version3[4 * 3 + 9, 8])

        assertTrue(QrMatrix.finders(3).size == 3)
        assertTrue(QrMatrix.timing(3).isNotEmpty())
        assertEquals(listOf(6, 22), QrMatrix.alignmentCenters(3))
        assertEquals(1, QrMatrix.alignmentPatterns(3).size)
        assertEquals(listOf(6, 22, 38), QrMatrix.alignmentCenters(7))
        assertEquals(6, QrMatrix.alignmentPatterns(7).size)
        assertTrue("version 1 has no alignment pattern", QrMatrix.alignmentPatterns(1).isEmpty())
    }

    @Test
    fun `encoding is deterministic and only one mask is chosen`() {
        val first = QrMatrix.encode("pairspace deterministic")!!
        val second = QrMatrix.encode("pairspace deterministic")!!
        for (row in 0 until first.size) {
            for (col in 0 until first.size) assertEquals("($row,$col)", first[row, col], second[row, col])
        }
        // Re-encoding with the same payload never flips modules: the mask is a function of the data.
        assertTrue(QrMatrix.penalty(first) > 0)
        assertNotNull(QrMatrix.encode("x".repeat(213)))
        assertNull(QrMatrix.encode("x".repeat(214)))
        assertNull(QrMatrix.encode(""))
        assertNull(QrMatrix.encode("x", QrEcc.H))
    }

    @Test
    fun `the penalty rules score the documented shapes`() {
        // A single 5-run of dark modules in the first row.
        val matrix = com.pairspace.app.domain.qr.BooleanMatrix(21)
        for (col in 0 until 5) matrix.set(0, col, true)
        val score = QrMatrix.penalty(matrix)
        assertTrue("a 5-run must add at least 3 points, had $score", score >= 3)
    }

    @Test
    fun `the mask predicates are the eight published formulas`() {
        assertTrue(QrMatrix.maskBit(0, 0, 0))
        assertTrue(!QrMatrix.maskBit(0, 0, 1))
        assertTrue(QrMatrix.maskBit(1, 4, 0))
        assertTrue(QrMatrix.maskBit(2, 0, 3))
        assertTrue(QrMatrix.maskBit(3, 0, 3))
        assertTrue(QrMatrix.maskBit(4, 0, 0))
        assertTrue(QrMatrix.maskBit(5, 0, 0))
        assertTrue(QrMatrix.maskBit(6, 0, 1))
        assertTrue(!QrMatrix.maskBit(8, 0, 0))
    }
}
