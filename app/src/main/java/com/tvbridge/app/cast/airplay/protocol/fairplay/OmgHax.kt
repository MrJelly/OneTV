package com.tvbridge.app.cast.airplay.protocol.fairplay

import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.default_sap
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.index_mangle
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.initial_session_key
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.message_iv
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.message_key
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.static_source_1
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.static_source_2
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.t_key
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s1
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s10
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s2
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s3
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s4
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s5
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s6
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s7
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s8
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.table_s9
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.x_key
import com.tvbridge.app.cast.airplay.protocol.fairplay.OmgHaxConst.z_key
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

internal class OmgHax {

    private val modifiedMD5 = ModifiedMD5()
    private val sapHash = SapHash()

    fun decryptAesKey(message3: ByteArray, cipherText: ByteArray, keyOut: ByteArray) {
        val chunk1 = Arrays.copyOfRange(cipherText, 16, cipherText.size)
        val chunk2 = Arrays.copyOfRange(cipherText, 56, cipherText.size)
        val blockIn = ByteArray(16)
        val sapKey = ByteArray(16)
        val key_schedule = Array(11) { IntArray(4) }
        generate_session_key(default_sap, message3, sapKey)
        generate_key_schedule(sapKey, key_schedule)
        z_xor(chunk2, blockIn, 1)
        cycle(blockIn, key_schedule)
        for (i in 0 until 16) {
            keyOut[i] = (blockIn[i].toInt() xor chunk1[i].toInt()).toByte()
        }
        x_xor(keyOut, keyOut, 1)
        z_xor(keyOut, keyOut, 1)
    }

    fun decryptMessage(messageIn: ByteArray, decryptedMessage: ByteArray) {
        val buffer = ByteArray(16)
        var tmp: Byte
        val mode = messageIn[12].toInt()

        for (i in 0 until 8) {
            for (j in 0 until 16) {
                if (mode == 3) {
                    buffer[j] = messageIn[(0x80 - 0x10 * i) + j]
                } else if (mode == 2 || mode == 1 || mode == 0) {
                    buffer[j] = messageIn[(0x10 * (i + 1)) + j]
                }
            }
            for (j in 0 until 9) {
                val base = 0x80 - 0x10 * j

                buffer[0x0] = (message_table_index(base + 0x0)[buffer[0x0].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x0].toInt()).toByte()
                buffer[0x4] = (message_table_index(base + 0x4)[buffer[0x4].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x4].toInt()).toByte()
                buffer[0x8] = (message_table_index(base + 0x8)[buffer[0x8].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x8].toInt()).toByte()
                buffer[0xc] = (message_table_index(base + 0xc)[buffer[0xc].toInt() and 0xFF].toInt() xor message_key[mode][base + 0xc].toInt()).toByte()

                tmp = buffer[0x0d]
                buffer[0xd] = (message_table_index(base + 0xd)[buffer[0x9].toInt() and 0xFF].toInt() xor message_key[mode][base + 0xd].toInt()).toByte()
                buffer[0x9] = (message_table_index(base + 0x9)[buffer[0x5].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x9].toInt()).toByte()
                buffer[0x5] = (message_table_index(base + 0x5)[buffer[0x1].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x5].toInt()).toByte()
                buffer[0x1] = (message_table_index(base + 0x1)[tmp.toInt() and 0xFF].toInt() xor message_key[mode][base + 0x1].toInt()).toByte()

                tmp = buffer[0x02]
                buffer[0x2] = (message_table_index(base + 0x2)[buffer[0xa].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x2].toInt()).toByte()
                buffer[0xa] = (message_table_index(base + 0xa)[tmp.toInt() and 0xFF].toInt() xor message_key[mode][base + 0xa].toInt()).toByte()
                tmp = buffer[0x06]
                buffer[0x6] = (message_table_index(base + 0x6)[buffer[0xe].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x6].toInt()).toByte()
                buffer[0xe] = (message_table_index(base + 0xe)[tmp.toInt() and 0xFF].toInt() xor message_key[mode][base + 0xe].toInt()).toByte()

                tmp = buffer[0x3]
                buffer[0x3] = (message_table_index(base + 0x3)[buffer[0x7].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x3].toInt()).toByte()
                buffer[0x7] = (message_table_index(base + 0x7)[buffer[0xb].toInt() and 0xFF].toInt() xor message_key[mode][base + 0x7].toInt()).toByte()
                buffer[0xb] = (message_table_index(base + 0xb)[buffer[0xf].toInt() and 0xFF].toInt() xor message_key[mode][base + 0xb].toInt()).toByte()
                buffer[0xf] = (message_table_index(base + 0xf)[tmp.toInt() and 0xFF].toInt() xor message_key[mode][base + 0xf].toInt()).toByte()

                val block = ByteBuffer.wrap(buffer)
                block.order(ByteOrder.LITTLE_ENDIAN)

                block.putInt(
                    table_s9[0x000 + (buffer[0x0].toInt() and 0xFF)] xor
                        table_s9[0x100 + (buffer[0x1].toInt() and 0xFF)] xor
                        table_s9[0x200 + (buffer[0x2].toInt() and 0xFF)] xor
                        table_s9[0x300 + (buffer[0x3].toInt() and 0xFF)]
                )
                block.putInt(
                    table_s9[0x000 + (buffer[0x4].toInt() and 0xFF)] xor
                        table_s9[0x100 + (buffer[0x5].toInt() and 0xFF)] xor
                        table_s9[0x200 + (buffer[0x6].toInt() and 0xFF)] xor
                        table_s9[0x300 + (buffer[0x7].toInt() and 0xFF)]
                )
                block.putInt(
                    table_s9[0x000 + (buffer[0x8].toInt() and 0xFF)] xor
                        table_s9[0x100 + (buffer[0x9].toInt() and 0xFF)] xor
                        table_s9[0x200 + (buffer[0xa].toInt() and 0xFF)] xor
                        table_s9[0x300 + (buffer[0xb].toInt() and 0xFF)]
                )
                block.putInt(
                    table_s9[0x000 + (buffer[0xc].toInt() and 0xFF)] xor
                        table_s9[0x100 + (buffer[0xd].toInt() and 0xFF)] xor
                        table_s9[0x200 + (buffer[0xe].toInt() and 0xFF)] xor
                        table_s9[0x300 + (buffer[0xf].toInt() and 0xFF)]
                )
            }

            buffer[0x0] = table_s10[(0x0 shl 8) + (buffer[0x0].toInt() and 0xFF)]
            buffer[0x4] = table_s10[(0x4 shl 8) + (buffer[0x4].toInt() and 0xFF)]
            buffer[0x8] = table_s10[(0x8 shl 8) + (buffer[0x8].toInt() and 0xFF)]
            buffer[0xc] = table_s10[(0xc shl 8) + (buffer[0xc].toInt() and 0xFF)]

            tmp = buffer[0x0d]
            buffer[0xd] = table_s10[(0xd shl 8) + (buffer[0x9].toInt() and 0xFF)]
            buffer[0x9] = table_s10[(0x9 shl 8) + (buffer[0x5].toInt() and 0xFF)]
            buffer[0x5] = table_s10[(0x5 shl 8) + (buffer[0x1].toInt() and 0xFF)]
            buffer[0x1] = table_s10[(0x1 shl 8) + (tmp.toInt() and 0xFF)]

            tmp = buffer[0x02]
            buffer[0x2] = table_s10[(0x2 shl 8) + (buffer[0xa].toInt() and 0xFF)]
            buffer[0xa] = table_s10[(0xa shl 8) + (tmp.toInt() and 0xFF)]
            tmp = buffer[0x06]
            buffer[0x6] = table_s10[(0x6 shl 8) + (buffer[0xe].toInt() and 0xFF)]
            buffer[0xe] = table_s10[(0xe shl 8) + (tmp.toInt() and 0xFF)]

            tmp = buffer[0x3]
            buffer[0x3] = table_s10[(0x3 shl 8) + (buffer[0x7].toInt() and 0xFF)]
            buffer[0x7] = table_s10[(0x7 shl 8) + (buffer[0xb].toInt() and 0xFF)]
            buffer[0xb] = table_s10[(0xb shl 8) + (buffer[0xf].toInt() and 0xFF)]
            buffer[0xf] = table_s10[(0xf shl 8) + (tmp.toInt() and 0xFF)]

            val xorResult = ByteArray(16)
            if (mode == 2 || mode == 1 || mode == 0) {
                if (i > 0) {
                    xor_blocks(buffer, Arrays.copyOfRange(messageIn, 0x10 * i, 0x10 * i + 16), xorResult)
                    System.arraycopy(xorResult, 0, decryptedMessage, 0x10 * i, 16)
                } else {
                    xor_blocks(buffer, message_iv[mode], xorResult)
                    System.arraycopy(xorResult, 0, decryptedMessage, 0x10 * i, 16)
                }
            } else {
                if (i < 7) {
                    xor_blocks(buffer, Arrays.copyOfRange(messageIn, 0x70 - 0x10 * i, (0x70 - 0x10 * i) + 16), xorResult)
                    System.arraycopy(xorResult, 0, decryptedMessage, 0x70 - 0x10 * i, 16)
                } else {
                    xor_blocks(buffer, message_iv[mode], xorResult)
                    System.arraycopy(xorResult, 0, decryptedMessage, 0x70 - 0x10 * i, 16)
                }
            }
        }
    }

    fun generate_key_schedule(key_material: ByteArray, key_schedule: Array<IntArray>) {
        val key_data = IntArray(4)
        for (i in 0 until 11) {
            key_schedule[i][0] = 0xdeadbeef.toInt()
            key_schedule[i][1] = 0xdeadbeef.toInt()
            key_schedule[i][2] = 0xdeadbeef.toInt()
            key_schedule[i][3] = 0xdeadbeef.toInt()
        }
        val buffer = ByteArray(16)
        var ti = 0
        t_xor(key_material, buffer)

        var wrap = ByteBuffer.wrap(buffer)
        wrap.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            key_data[i] = wrap.int
        }

        for (round in 0 until 11) {
            key_schedule[round][0] = key_data[0]
            val table1 = table_index(ti)
            val table2 = table_index(ti + 1)
            val table3 = table_index(ti + 2)
            val table4 = table_index(ti + 3)
            ti += 4

            buffer[0] = (buffer[0].toInt() xor (table1[buffer[0x0d].toInt() and 0xFF].toInt() xor index_mangle[round].toInt())).toByte()
            buffer[1] = (buffer[1].toInt() xor table2[buffer[0x0e].toInt() and 0xFF].toInt()).toByte()
            buffer[2] = (buffer[2].toInt() xor table3[buffer[0x0f].toInt() and 0xFF].toInt()).toByte()
            buffer[3] = (buffer[3].toInt() xor table4[buffer[0x0c].toInt() and 0xFF].toInt()).toByte()

            key_data[0] = wrap.getInt(0)

            key_schedule[round][1] = key_data[1]
            key_data[1] = key_data[1] xor key_data[0]
            wrap.putInt(4, key_data[1])

            key_schedule[round][2] = key_data[2]
            key_data[2] = key_data[2] xor key_data[1]
            wrap.putInt(8, key_data[2])

            key_schedule[round][3] = key_data[3]
            key_data[3] = key_data[3] xor key_data[2]
            wrap.putInt(12, key_data[3])
        }
        for (i in 0 until 11) {
            val tmp = ByteArray(16)
            wrap = ByteBuffer.wrap(tmp)
            wrap.order(ByteOrder.LITTLE_ENDIAN)
            for (j in 0 until 4) {
                wrap.putInt(key_schedule[i][j])
            }
        }
    }

    fun generate_session_key(oldSap: ByteArray, messageIn: ByteArray, sessionKey: ByteArray) {
        val decryptedMessage = ByteArray(128)
        val newSap = ByteArray(320)
        val md5 = ByteArray(16)

        decryptMessage(messageIn, decryptedMessage)

        System.arraycopy(static_source_1, 0, newSap, 0, 0x11)
        System.arraycopy(decryptedMessage, 0, newSap, 0x11, 0x80)
        System.arraycopy(oldSap, 0x80, newSap, 0x091, 0x80)
        System.arraycopy(static_source_2, 0, newSap, 0x111, 0x2f)
        System.arraycopy(initial_session_key, 0, sessionKey, 0, 16)

        for (round in 0 until 5) {
            val base = Arrays.copyOfRange(newSap, round * 64, newSap.size)
            modifiedMD5.modified_md5(base, sessionKey, md5)
            sapHash.sap_hash(base, sessionKey)
            val md5Wrap = ByteBuffer.wrap(md5)
            md5Wrap.order(ByteOrder.LITTLE_ENDIAN)
            val sessionKeyWrap = ByteBuffer.wrap(sessionKey)
            sessionKeyWrap.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 4) {
                sessionKeyWrap.putInt(i * 4, ((sessionKeyWrap.getInt(i * 4) + md5Wrap.getInt(i * 4)).toLong() and 0xffffffffL).toInt())
            }
        }

        var i = 0
        while (i < 16) {
            var tmp = sessionKey[i]
            sessionKey[i] = sessionKey[i + 3]
            sessionKey[i + 3] = tmp
            tmp = sessionKey[i + 1]
            sessionKey[i + 1] = sessionKey[i + 2]
            sessionKey[i + 2] = tmp
            i += 4
        }

        for (j in 0 until 16) {
            sessionKey[j] = (sessionKey[j].toInt() xor 121).toByte()
        }
    }

    fun cycle(block: ByteArray, key_schedule: Array<IntArray>) {
        var ptr1: Int
        var ptr2: Int
        var ptr3: Int
        var ptr4: Int
        var ab: Int

        val bWords = ByteBuffer.wrap(block)
        bWords.order(ByteOrder.LITTLE_ENDIAN)
        bWords.putInt(0, bWords.getInt(0) xor key_schedule[10][0])
        bWords.putInt(4, bWords.getInt(4) xor key_schedule[10][1])
        bWords.putInt(8, bWords.getInt(8) xor key_schedule[10][2])
        bWords.putInt(12, bWords.getInt(12) xor key_schedule[10][3])
        permute_block_1(block)

        for (round in 0 until 9) {
            val key = ByteArray(16)
            val wrap = ByteBuffer.wrap(key)
            wrap.order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 4) {
                wrap.putInt(key_schedule[9 - round][i])
            }

            ptr1 = table_s5[(block[3].toInt() and 0xff) xor (key[3].toInt() and 0xff)]
            ptr2 = table_s6[(block[2].toInt() and 0xff) xor (key[2].toInt() and 0xff)]
            ptr3 = table_s8[(block[0].toInt() and 0xff) xor (key[0].toInt() and 0xff)]
            ptr4 = table_s7[(block[1].toInt() and 0xff) xor (key[1].toInt() and 0xff)]

            ab = ptr1 xor ptr2 xor ptr3 xor ptr4
            bWords.putInt(0, ab)

            ptr2 = table_s5[(block[7].toInt() and 0xff) xor (key[7].toInt() and 0xff)]
            ptr1 = table_s6[(block[6].toInt() and 0xff) xor (key[6].toInt() and 0xff)]
            ptr4 = table_s7[(block[5].toInt() and 0xff) xor (key[5].toInt() and 0xff)]
            ptr3 = table_s8[(block[4].toInt() and 0xff) xor (key[4].toInt() and 0xff)]

            ab = ptr1 xor ptr2 xor ptr3 xor ptr4
            bWords.putInt(4, ab)

            bWords.putInt(
                8,
                table_s5[(block[11].toInt() and 0xff) xor (key[11].toInt() and 0xff)] xor
                    table_s6[(block[10].toInt() and 0xff) xor (key[10].toInt() and 0xff)] xor
                    table_s7[(block[9].toInt() and 0xff) xor (key[9].toInt() and 0xff)] xor
                    table_s8[(block[8].toInt() and 0xff) xor (key[8].toInt() and 0xff)]
            )

            bWords.putInt(
                12,
                table_s5[(block[15].toInt() and 0xff) xor (key[15].toInt() and 0xff)] xor
                    table_s6[(block[14].toInt() and 0xff) xor (key[14].toInt() and 0xff)] xor
                    table_s7[(block[13].toInt() and 0xff) xor (key[13].toInt() and 0xff)] xor
                    table_s8[(block[12].toInt() and 0xff) xor (key[12].toInt() and 0xff)]
            )

            permute_block_2(block, 8 - round)
        }

        bWords.putInt(0, bWords.getInt(0) xor key_schedule[0][0])
        bWords.putInt(4, bWords.getInt(4) xor key_schedule[0][1])
        bWords.putInt(8, bWords.getInt(8) xor key_schedule[0][2])
        bWords.putInt(12, bWords.getInt(12) xor key_schedule[0][3])
    }

    private fun xor_blocks(a: ByteArray, b: ByteArray, out: ByteArray) {
        for (i in 0 until 16) {
            out[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        }
    }

    private fun z_xor(input: ByteArray, out: ByteArray, blocks: Int) {
        for (j in 0 until blocks) {
            for (i in 0 until 16) {
                out[j * 16 + i] = (input[j * 16 + i].toInt() xor z_key[i].toInt()).toByte()
            }
        }
    }

    private fun x_xor(input: ByteArray, out: ByteArray, blocks: Int) {
        for (j in 0 until blocks) {
            for (i in 0 until 16) {
                out[j * 16 + i] = (input[j * 16 + i].toInt() xor x_key[i].toInt()).toByte()
            }
        }
    }

    private fun t_xor(input: ByteArray, out: ByteArray) {
        for (i in 0 until 16) {
            out[i] = (input[i].toInt() xor t_key[i].toInt()).toByte()
        }
    }

    private fun table_index(i: Int): ByteArray =
        Arrays.copyOfRange(table_s1, ((31 * i) % 0x28) shl 8, table_s1.size)

    private fun message_table_index(i: Int): ByteArray =
        Arrays.copyOfRange(table_s2, ((97 * i) % 144) shl 8, table_s2.size)

    private fun permute_block_1(block: ByteArray) {
        block[0] = table_s3[block[0].toInt() and 0xff]
        block[4] = table_s3[0x400 + (block[4].toInt() and 0xff)]
        block[8] = table_s3[0x800 + (block[8].toInt() and 0xff)]
        block[12] = table_s3[0xc00 + (block[12].toInt() and 0xff)]

        var tmp = block[13]
        block[13] = table_s3[0x100 + (block[9].toInt() and 0xff)]
        block[9] = table_s3[0xd00 + (block[5].toInt() and 0xff)]
        block[5] = table_s3[0x900 + (block[1].toInt() and 0xff)]
        block[1] = table_s3[0x500 + (tmp.toInt() and 0xff)]

        tmp = block[2]
        block[2] = table_s3[0xa00 + (block[10].toInt() and 0xff)]
        block[10] = table_s3[0x200 + (tmp.toInt() and 0xff)]
        tmp = block[6]
        block[6] = table_s3[0xe00 + (block[14].toInt() and 0xff)]
        block[14] = table_s3[0x600 + (tmp.toInt() and 0xff)]

        tmp = block[3]
        block[3] = table_s3[0xf00 + (block[7].toInt() and 0xff)]
        block[7] = table_s3[0x300 + (block[11].toInt() and 0xff)]
        block[11] = table_s3[0x700 + (block[15].toInt() and 0xff)]
        block[15] = table_s3[0xb00 + (tmp.toInt() and 0xff)]
    }

    private fun permute_table_2(i: Int): ByteArray =
        Arrays.copyOfRange(table_s4, ((71 * i) % 144) shl 8, table_s4.size)

    private fun permute_block_2(block: ByteArray, round: Int) {
        block[0] = permute_table_2(round * 16 + 0)[block[0].toInt() and 0xff]
        block[4] = permute_table_2(round * 16 + 4)[block[4].toInt() and 0xff]
        block[8] = permute_table_2(round * 16 + 8)[block[8].toInt() and 0xff]
        block[12] = permute_table_2(round * 16 + 12)[block[12].toInt() and 0xff]

        var tmp = block[13]
        block[13] = permute_table_2(round * 16 + 13)[block[9].toInt() and 0xff]
        block[9] = permute_table_2(round * 16 + 9)[block[5].toInt() and 0xff]
        block[5] = permute_table_2(round * 16 + 5)[block[1].toInt() and 0xff]
        block[1] = permute_table_2(round * 16 + 1)[tmp.toInt() and 0xff]

        tmp = block[2]
        block[2] = permute_table_2(round * 16 + 2)[block[10].toInt() and 0xff]
        block[10] = permute_table_2(round * 16 + 10)[tmp.toInt() and 0xff]
        tmp = block[6]
        block[6] = permute_table_2(round * 16 + 6)[block[14].toInt() and 0xff]
        block[14] = permute_table_2(round * 16 + 14)[tmp.toInt() and 0xff]

        tmp = block[3]
        block[3] = permute_table_2(round * 16 + 3)[block[7].toInt() and 0xff]
        block[7] = permute_table_2(round * 16 + 7)[block[11].toInt() and 0xff]
        block[11] = permute_table_2(round * 16 + 11)[block[15].toInt() and 0xff]
        block[15] = permute_table_2(round * 16 + 15)[tmp.toInt() and 0xff]
    }
}
