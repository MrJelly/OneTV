package com.tvbridge.app.cast.airplay.protocol.fairplay

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class ModifiedMD5 {

    private val shift = intArrayOf(
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
        5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
        4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
        6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
    )

    fun modified_md5(originalblockIn: ByteArray, keyIn: ByteArray, keyOut: ByteArray) {
        val blockIn = ByteArray(64)
        System.arraycopy(originalblockIn, 0, blockIn, 0, 64)

        val key_words = ByteBuffer.wrap(keyIn)
        key_words.order(ByteOrder.LITTLE_ENDIAN)
        var A = key_words.int.toLong() and 0xffffffffL
        var B = key_words.int.toLong() and 0xffffffffL
        var C = key_words.int.toLong() and 0xffffffffL
        var D = key_words.int.toLong() and 0xffffffffL

        for (i in 0 until 64) {
            val j = when {
                i < 16 -> i
                i < 32 -> (5 * i + 1) % 16
                i < 48 -> (3 * i + 5) % 16
                else -> 7 * i % 16
            }

            val input = ((blockIn[4 * j].toInt() and 0xFF) shl 24) or
                ((blockIn[4 * j + 1].toInt() and 0xFF) shl 16) or
                ((blockIn[4 * j + 2].toInt() and 0xFF) shl 8) or
                (blockIn[4 * j + 3].toInt() and 0xFF)
            var Z = A + input.toLong() + ((1L shl 32) * Math.abs(Math.sin((i + 1).toDouble()))).toLong()
            Z = when {
                i < 16 -> rol(Z + F(B, C, D), shift[i])
                i < 32 -> rol(Z + G(B, C, D), shift[i])
                i < 48 -> rol(Z + H(B, C, D), shift[i])
                else -> rol(Z + I(B, C, D), shift[i])
            }
            Z += B
            val tmp = D
            D = C
            C = B
            B = Z
            A = tmp
            if (i == 31) {
                swap(blockIn, 4 * (A and 15).toInt(), 4 * (B and 15).toInt())
                swap(blockIn, 4 * (C and 15).toInt(), 4 * (D and 15).toInt())
                swap(blockIn, 4 * ((A and (15L shl 4)) shr 4).toInt(), 4 * ((B and (15L shl 4)) shr 4).toInt())
                swap(blockIn, 4 * ((A and (15L shl 8)) shr 8).toInt(), 4 * ((B and (15L shl 8)) shr 8).toInt())
                swap(blockIn, 4 * ((A and (15L shl 12)) shr 12).toInt(), 4 * ((B and (15L shl 12)) shr 12).toInt())
            }
        }

        val key_out = ByteBuffer.wrap(keyOut)
        key_out.order(ByteOrder.LITTLE_ENDIAN)
        key_out.putInt((key_words.getInt(0) + A).toInt())
        key_out.putInt((key_words.getInt(4) + B).toInt())
        key_out.putInt((key_words.getInt(8) + C).toInt())
        key_out.putInt((key_words.getInt(12) + D).toInt())
    }

    private fun F(B: Long, C: Long, D: Long): Long = (B and C) or (B.inv() and D)

    private fun G(B: Long, C: Long, D: Long): Long = (B and D) or (C and D.inv())

    private fun H(B: Long, C: Long, D: Long): Long = B xor C xor D

    private fun I(B: Long, C: Long, D: Long): Long = C xor (B or D.inv())

    private fun rol(input: Long, count: Int): Long =
        ((input shl count) and 0xffffffffL) or ((input and 0xffffffffL) shr (32 - count))

    private fun swap(arr: ByteArray, idxA: Int, idxB: Int) {
        val wrap = ByteBuffer.wrap(arr)
        wrap.order(ByteOrder.LITTLE_ENDIAN)
        val a = wrap.getInt(idxA)
        val b = wrap.getInt(idxB)
        wrap.putInt(idxB, a)
        wrap.putInt(idxA, b)
    }
}
