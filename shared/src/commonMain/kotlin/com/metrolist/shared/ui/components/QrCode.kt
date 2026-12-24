/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Shows [text] as a QR code, dark on white in every theme because many scanners need it that way. */
@Composable
fun QrCode(
    text: String,
    description: String,
    modifier: Modifier = Modifier,
) {
    val code = remember(text) { QrMatrix.encode(text) } ?: return
    Canvas(modifier.aspectRatio(1f).semantics { contentDescription = description }) {
        drawRect(Color.White)
        val module = size.minDimension / (code.size + 2 * QUIET_MODULES)
        for (y in 0 until code.size) {
            for (x in 0 until code.size) {
                if (!code[x, y]) continue
                // Whole pixels leave no hairlines between the modules.
                val left = floor((x + QUIET_MODULES) * module)
                val top = floor((y + QUIET_MODULES) * module)
                drawRect(
                    Color.Black,
                    Offset(left, top),
                    Size(ceil((x + QUIET_MODULES + 1) * module) - left, ceil((y + QUIET_MODULES + 1) * module) - top),
                )
            }
        }
    }
}

private const val QUIET_MODULES = 4

/** A QR code of version 1 to 6 with medium error correction, which holds up to 106 bytes. */
class QrMatrix private constructor(
    private val version: Int,
) {
    val size: Int = 17 + 4 * version
    private val dark = BooleanArray(size * size)
    private val fixed = BooleanArray(size * size)

    operator fun get(
        x: Int,
        y: Int,
    ): Boolean = dark[y * size + x]

    private fun fix(
        x: Int,
        y: Int,
        value: Boolean,
    ) {
        dark[y * size + x] = value
        fixed[y * size + x] = true
    }

    private fun drawPatterns() {
        for (i in 0 until size) {
            fix(6, i, i % 2 == 0)
            fix(i, 6, i % 2 == 0)
        }
        for ((centerX, centerY) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = centerX + dx
                    val y = centerY + dy
                    val ring = maxOf(abs(dx), abs(dy))
                    if (x in 0 until size && y in 0 until size) fix(x, y, ring != 2 && ring != 4)
                }
            }
        }
        if (version > 1) {
            for (dy in -2..2) for (dx in -2..2) fix(size - 7 + dx, size - 7 + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
        drawFormat(0)
    }

    private fun drawFormat(mask: Int) {
        // Medium error correction is 00, so the mask is all of the data.
        var rest = mask
        repeat(10) { rest = (rest shl 1) xor ((rest ushr 9) * 0x537) }
        val bits = ((mask shl 10) or rest) xor 0x5412

        fun bit(i: Int): Boolean = (bits ushr i) and 1 != 0
        for (i in 0..5) fix(8, i, bit(i))
        fix(8, 7, bit(6))
        fix(8, 8, bit(7))
        fix(7, 8, bit(8))
        for (i in 9..14) fix(14 - i, 8, bit(i))
        for (i in 0..7) fix(size - 1 - i, 8, bit(i))
        for (i in 8..14) fix(8, size - 15 + i, bit(i))
        fix(8, size - 8, true)
    }

    private fun drawData(data: IntArray) {
        var index = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until size) {
                val upward = (right + 1) and 2 == 0
                val y = if (upward) size - 1 - step else step
                for (x in intArrayOf(right, right - 1)) {
                    if (fixed[y * size + x] || index >= data.size * 8) continue
                    dark[y * size + x] = (data[index ushr 3] ushr (7 - (index and 7))) and 1 != 0
                    index++
                }
            }
            right -= 2
        }
    }

    private fun flip(mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val invert =
                    when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> (x / 3 + y / 2) % 2 == 0
                        5 -> x * y % 2 + x * y % 3 == 0
                        6 -> (x * y % 2 + x * y % 3) % 2 == 0
                        else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                    }
                if (invert && !fixed[y * size + x]) dark[y * size + x] = !dark[y * size + x]
            }
        }
    }

    /** How hard the code is to read: long runs, solid blocks and an uneven share of dark modules count against it. */
    private fun penalty(): Int {
        var sum = 0
        for (transposed in listOf(false, true)) {
            for (a in 0 until size) {
                var run = 0
                for (b in 0 until size) {
                    val same = b > 0 && at(a, b, transposed) == at(a, b - 1, transposed)
                    run = if (same) run + 1 else 1
                    if (run == 5) {
                        sum += 3
                    } else if (run > 5) {
                        sum++
                    }
                }
            }
        }
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                if (this[x, y] == this[x + 1, y] && this[x, y] == this[x, y + 1] && this[x, y] == this[x + 1, y + 1]) sum += 3
            }
        }
        return sum + abs(dark.count { it } * 20 - dark.size * 10) / dark.size * 10
    }

    private fun at(
        a: Int,
        b: Int,
        transposed: Boolean,
    ): Boolean = if (transposed) this[a, b] else this[b, a]

    companion object {
        /** Data bytes, error correction bytes per block and blocks of versions 1 to 6. */
        private val CAPACITY =
            listOf(Triple(16, 10, 1), Triple(28, 16, 1), Triple(44, 26, 1), Triple(64, 18, 2), Triple(86, 24, 2), Triple(108, 16, 4))

        /** The code for [text], or null when it is too long. */
        fun encode(text: String): QrMatrix? {
            val bytes = text.encodeToByteArray()
            val version = CAPACITY.indexOfFirst { (data) -> bytes.size + 2 <= data } + 1
            if (version == 0) return null
            val (dataSize, correction, blocks) = CAPACITY[version - 1]
            val data = dataBytes(bytes, dataSize)
            val perBlock = dataSize / blocks
            val dataBlocks = List(blocks) { data.copyOfRange(it * perBlock, (it + 1) * perBlock) }
            val correctionBlocks = dataBlocks.map { remainder(it, correction) }
            val stream =
                (0 until perBlock).flatMap { i -> dataBlocks.map { it[i] } } +
                    (0 until correction).flatMap { i -> correctionBlocks.map { it[i] } }
            val matrix = QrMatrix(version)
            matrix.drawPatterns()
            matrix.drawData(stream.toIntArray())
            val best =
                (0..7).minBy { mask ->
                    matrix.flip(mask)
                    matrix.drawFormat(mask)
                    matrix.penalty().also { matrix.flip(mask) }
                }
            matrix.flip(best)
            matrix.drawFormat(best)
            return matrix
        }

        /** Byte mode, the length, the bytes and the padding, shifted by the four bits of the mode. */
        private fun dataBytes(
            bytes: ByteArray,
            size: Int,
        ): IntArray {
            val plain = listOf(bytes.size) + bytes.map { it.toInt() and 0xff } + 0
            val result = IntArray(size)
            var carry = 4
            plain.forEachIndexed { i, value ->
                if (i < size) result[i] = (carry shl 4) or (value ushr 4)
                carry = value and 0xf
            }
            for (i in plain.size until size) result[i] = if ((i - plain.size) % 2 == 0) 0xec else 0x11
            return result
        }

        private fun remainder(
            data: IntArray,
            degree: Int,
        ): IntArray {
            val divisor = IntArray(degree).also { it[degree - 1] = 1 }
            var root = 1
            repeat(degree) {
                for (j in 0 until degree) {
                    divisor[j] = multiply(divisor[j], root)
                    if (j + 1 < degree) divisor[j] = divisor[j] xor divisor[j + 1]
                }
                root = multiply(root, 2)
            }
            val result = IntArray(degree)
            for (value in data) {
                val factor = value xor result[0]
                result.copyInto(result, 0, 1)
                result[degree - 1] = 0
                for (j in 0 until degree) result[j] = result[j] xor multiply(divisor[j], factor)
            }
            return result
        }

        private fun multiply(
            a: Int,
            b: Int,
        ): Int {
            var product = 0
            for (i in 7 downTo 0) {
                product = (product shl 1) xor ((product ushr 7) * 0x11d)
                product = product xor (((b ushr i) and 1) * a)
            }
            return product
        }
    }
}
