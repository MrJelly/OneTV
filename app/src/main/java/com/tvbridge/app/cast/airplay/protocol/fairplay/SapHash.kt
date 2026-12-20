package com.tvbridge.app.cast.airplay.protocol.fairplay

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SapHash {

    private val handGarble = HandGarble()

    private fun rol8(input: Byte, count: Int): Byte =
        (((input.toInt() shl count) and 0xff) or ((input.toInt() and 0xff) shr (8 - count))).toByte()

    fun sap_hash(blockIn: ByteArray, keyOut: ByteArray) {
        val buffer0 = byteArrayOf(-106, 95, -58, 83, -8, 70, -52, 24, -33, -66, -78, -8, 56, -41, -20, 34, 3, -47, 32, -113)
        val buffer1 = ByteArray(210)
        val buffer2 = byteArrayOf(67, 84, 98, 122, 24, -61, -42, -77, -102, 86, -10, 28, 20, 63, 12, 29, 59, 54, -125, -79, 57, 81, 74, -86, 9, 62, -2, 68, -81, -34, -61, 32, -99, 66, 58)
        val buffer3 = ByteArray(132)
        val buffer4 = byteArrayOf(-19, 37, -47, -69, -68, 39, -97, 2, -94, -87, 17, 0, 12, -77, 82, -64, -67, -29, 27, 73, -57)
        val i0_index = intArrayOf(18, 22, 23, 0, 5, 19, 32, 31, 10, 21, 30)
        var w: Byte
        var x: Byte
        var y: Byte
        var z: Byte

        val block_words = ByteBuffer.wrap(blockIn)
        block_words.order(ByteOrder.LITTLE_ENDIAN)

        for (i in 0 until 210) {
            val in_word = block_words.getInt(((i % 64) shr 2) * 4)
            val in_byte = ((in_word shr ((3 - (i % 4)) shl 3)) and 0xff).toByte()
            buffer1[i] = in_byte
        }

        for (i in 0 until 840) {
            x = buffer1[(((i - 155).toLong() and 0xffffffffL) % 210).toInt()]
            y = buffer1[(((i - 57).toLong() and 0xffffffffL) % 210).toInt()]
            z = buffer1[(((i - 13).toLong() and 0xffffffffL) % 210).toInt()]
            w = buffer1[((i.toLong() and 0xffffffffL) % 210).toInt()]
            buffer1[i % 210] = ((rol8(y, 5).toInt() + (rol8(z, 3).toInt() xor w.toInt()) - rol8(x, 7).toInt()) and 0xff).toByte()
        }

        handGarble.garble(buffer0, buffer1, buffer2, buffer3, buffer4)

        for (i in 0 until 16) {
            keyOut[i] = 0xE1.toByte()
        }

        for (i in 0 until 11) {
            if (i == 3) {
                keyOut[i] = 0x3d
            } else {
                keyOut[i] = ((keyOut[i].toInt() + buffer3[i0_index[i] * 4].toInt()) and 0xff).toByte()
            }
        }

        for (i in 0 until 20) {
            keyOut[i % 16] = (keyOut[i % 16].toInt() xor buffer0[i].toInt()).toByte()
        }

        for (i in 0 until 35) {
            keyOut[i % 16] = (keyOut[i % 16].toInt() xor buffer2[i].toInt()).toByte()
        }

        for (i in 0 until 210) {
            keyOut[i % 16] = (keyOut[i % 16].toInt() xor buffer1[i].toInt()).toByte()
        }

        for (j in 0 until 16) {
            for (i in 0 until 16) {
                x = keyOut[(((i - 7).toLong() and 0xffffffffL) % 16).toInt()]
                y = keyOut[i % 16]
                z = keyOut[(((i - 37).toLong() and 0xffffffffL) % 16).toInt()]
                w = keyOut[(((i - 177).toLong() and 0xffffffffL) % 16).toInt()]
                keyOut[i] = (rol8(x, 1).toInt() xor y.toInt() xor rol8(z, 6).toInt() xor rol8(w, 5).toInt()).toByte()
            }
        }
    }
}
