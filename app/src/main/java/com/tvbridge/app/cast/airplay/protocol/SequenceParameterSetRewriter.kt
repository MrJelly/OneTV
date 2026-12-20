package com.tvbridge.app.cast.airplay.protocol

import java.io.ByteArrayOutputStream

object SequenceParameterSetRewriter {
    fun rewrite(nal: ByteArray): ByteArray {
        return try {
            rewriteOrThrow(nal)
        } catch (error: RuntimeException) {
            ReceiverLog.w("SpsRewriter", "Keeping original SPS: $error")
            nal
        }
    }

    fun rewriteOrThrow(nal: ByteArray): ByteArray {
        val rbsp = removeEmulationPrevention(nal, 1)
        val reader = BitReader(rbsp)

        val profile = reader.bits(8)
        reader.bits(16)
        reader.ue()
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 ||
            profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138 ||
            profile == 139 || profile == 134 || profile == 135
        ) {
            val chromaFormat = reader.ue()
            if (chromaFormat == 3) reader.bits(1)
            reader.ue()
            reader.ue()
            reader.bits(1)
            if (reader.bits(1) == 1) {
                for (i in 0 until (if (chromaFormat == 3) 12 else 8)) {
                    if (reader.bits(1) == 1) {
                        skipScalingList(reader, if (i < 6) 16 else 64)
                    }
                }
            }
        }
        reader.ue()
        val pictureOrderCountType = reader.ue()
        if (pictureOrderCountType == 0) {
            reader.ue()
        } else if (pictureOrderCountType == 1) {
            reader.bits(1)
            reader.se()
            reader.se()
            val cycle = reader.ue()
            for (i in 0 until cycle) reader.se()
        }
        val referenceFrames = reader.ue()
        reader.bits(1)
        reader.ue()
        reader.ue()
        if (reader.bits(1) == 0) reader.bits(1)
        reader.bits(1)
        if (reader.bits(1) == 1) {
            reader.ue()
            reader.ue()
            reader.ue()
            reader.ue()
        }

        val out = BitWriter()
        val vuiFlagPosition = reader.position
        val vuiPresent = reader.bits(1) == 1
        if (!vuiPresent) {
            out.copy(rbsp, 0, vuiFlagPosition)
            out.bits(1, 1)
            out.bits(0, 8)
        } else {
            if (reader.bits(1) == 1) {
                if (reader.bits(8) == 255) reader.bits(32)
            }
            if (reader.bits(1) == 1) reader.bits(1)
            if (reader.bits(1) == 1) {
                reader.bits(4)
                if (reader.bits(1) == 1) reader.bits(24)
            }
            if (reader.bits(1) == 1) {
                reader.ue()
                reader.ue()
            }
            if (reader.bits(1) == 1) {
                reader.bits(32)
                reader.bits(32)
                reader.bits(1)
            }
            val nalHrd = reader.bits(1) == 1
            if (nalHrd) skipHrd(reader)
            val vclHrd = reader.bits(1) == 1
            if (vclHrd) skipHrd(reader)
            if (nalHrd || vclHrd) reader.bits(1)
            reader.bits(1)
            out.copy(rbsp, 0, reader.position)
        }
        out.bits(1, 1)
        out.bits(1, 1)
        out.ue(2)
        out.ue(1)
        out.ue(16)
        out.ue(16)
        out.ue(0)
        out.ue(Math.max(1, referenceFrames))
        out.bits(1, 1)
        out.alignWithZeros()

        val rewritten = out.toByteArray()
        val withHeader = ByteArray(rewritten.size + 1)
        withHeader[0] = nal[0]
        System.arraycopy(rewritten, 0, withHeader, 1, rewritten.size)
        return addEmulationPrevention(withHeader, 1)
    }

    private fun skipScalingList(reader: BitReader, size: Int) {
        var last = 8
        var next = 8
        for (j in 0 until size) {
            if (next != 0) {
                next = (last + reader.se() + 256) % 256
            }
            last = if (next == 0) last else next
        }
    }

    private fun skipHrd(reader: BitReader) {
        val count = reader.ue()
        reader.bits(8)
        for (i in 0..count) {
            reader.ue()
            reader.ue()
            reader.bits(1)
        }
        reader.bits(20)
    }

    fun removeEmulationPrevention(nal: ByteArray, offset: Int): ByteArray {
        val out = ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (i in offset until nal.size) {
            val value = nal[i].toInt() and 0xFF
            if (zeros >= 2 && value == 3) {
                zeros = 0
                continue
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    fun addEmulationPrevention(data: ByteArray, offset: Int): ByteArray {
        val out = ByteArrayOutputStream(data.size + 8)
        out.write(data, 0, offset)
        var zeros = 0
        for (i in offset until data.size) {
            val value = data[i].toInt() and 0xFF
            if (zeros >= 2 && value <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(value)
            zeros = if (value == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitReader(val data: ByteArray) {
        var position: Int = 0

        fun bits(count: Int): Int {
            var value = 0
            for (i in 0 until count) {
                if (position >= data.size * 8) {
                    throw IllegalStateException("SPS ended early")
                }
                value = (value shl 1) or ((data[position shr 3].toInt() shr (7 - (position and 7))) and 1)
                position++
            }
            return value
        }

        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) {
                if (++zeros > 31) throw IllegalStateException("Bad Exp-Golomb code")
            }
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + bits(zeros)
        }

        fun se(): Int {
            val value = ue()
            return if ((value and 1) == 1) (value + 1) / 2 else -(value / 2)
        }
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var current: Int = 0
        private var count: Int = 0

        fun bits(value: Int, length: Int) {
            for (i in length - 1 downTo 0) {
                current = (current shl 1) or ((value shr i) and 1)
                if (++count == 8) {
                    out.write(current)
                    current = 0
                    count = 0
                }
            }
        }

        fun copy(source: ByteArray, fromBit: Int, toBit: Int) {
            for (position in fromBit until toBit) {
                bits((source[position shr 3].toInt() shr (7 - (position and 7))) and 1, 1)
            }
        }

        fun ue(value: Int) {
            val coded = value + 1
            val length = 32 - Integer.numberOfLeadingZeros(coded)
            bits(0, length - 1)
            bits(coded, length)
        }

        fun alignWithZeros() {
            while (count != 0) {
                bits(0, 1)
            }
        }

        fun toByteArray(): ByteArray {
            return out.toByteArray()
        }
    }
}
