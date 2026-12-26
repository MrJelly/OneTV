package com.tvbridge.app.cast.airplay.protocol

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset

object BinaryPropertyList {
    private val ASCII: Charset = Charset.forName("US-ASCII")
    private val UTF_16BE: Charset = Charset.forName("UTF-16BE")

    fun parse(data: ByteArray): Any? {
        return parse(data, 0, data.size)
    }

    fun parse(data: ByteArray, offset: Int, length: Int): Any? {
        if (length < 40 || String(data, offset, 8, ASCII) != "bplist00") {
            throw IllegalArgumentException("Not a binary property list")
        }
        val reader = Reader(data, offset, length)
        return reader.readObject(reader.topObject, 0)
    }

    @Suppress("UNCHECKED_CAST")
    fun parseDictionary(data: ByteArray?): MutableMap<String, Any?> {
        if (data == null || data.isEmpty()) {
            return LinkedHashMap()
        }
        val value = parse(data)
        if (value is MutableMap<*, *>) {
            return value as MutableMap<String, Any?>
        }
        return LinkedHashMap()
    }

    private class Reader(
        private val data: ByteArray,
        private val base: Int,
        private val length: Int
    ) {
        private val offsetSize: Int
        private val referenceSize: Int
        private val objectCount: Int
        val topObject: Int
        private val offsetTable: Int

        init {
            val trailer = base + length - 32
            offsetSize = data[trailer + 6].toInt() and 0xFF
            referenceSize = data[trailer + 7].toInt() and 0xFF
            require(offsetSize in 1..8 && referenceSize in 1..8) { "Invalid bplist trailer sizes" }
            val rawCount = readUnsigned(trailer + 8, 8)
            val rawTop = readUnsigned(trailer + 16, 8)
            val rawOffsetTable = readUnsigned(trailer + 24, 8)
            require(rawCount in 0..65536 && rawOffsetTable in 8..(length - 32).toLong()) { "Invalid bplist table" }
            require(rawOffsetTable + rawCount * offsetSize <= (length - 32).toLong()) { "bplist offset table out of bounds" }
            require(rawTop in 0 until rawCount) { "bplist top object out of bounds" }
            objectCount = rawCount.toInt()
            topObject = rawTop.toInt()
            offsetTable = rawOffsetTable.toInt()
        }

        private fun readUnsigned(position: Int, size: Int): Long {
            var value = 0L
            for (i in 0 until size) {
                value = (value shl 8) or (data[position + i].toLong() and 0xFFL)
            }
            return value
        }

        private fun objectOffset(index: Int): Int {
            if (index < 0 || index >= objectCount) {
                throw IllegalArgumentException("Object reference out of range: $index")
            }
            return base + readUnsigned(base + offsetTable + index * offsetSize, offsetSize).toInt()
        }

        private fun readLength(position: Int): IntArray {
            require(position in base until base + length) { "bplist position out of range" }
            val lowNibble = data[position].toInt() and 0x0F
            if (lowNibble != 0x0F) {
                return intArrayOf(lowNibble, 1)
            }
            require(position + 2 <= base + length) { "bplist length marker truncated" }
            val intMarker = data[position + 1].toInt() and 0xFF
            require((intMarker and 0xF0) == 0x10) { "Invalid bplist length marker" }
            val shift = intMarker and 0x0F
            require(shift <= 3) { "bplist length byteCount too large" }
            val byteCount = 1 shl shift
            require(position + 2 + byteCount <= base + length) { "bplist length value truncated" }
            val len = readUnsigned(position + 2, byteCount)
            if (len < 0 || len > length) {
                throw IllegalArgumentException("Property list length out of range: $len")
            }
            return intArrayOf(len.toInt(), 2 + byteCount)
        }

        private var remainingNodes = 16_384
        private var remainingBytes = 4 * 1024 * 1024L

        private fun reserve(count: Int, bytesPerItem: Int) {
            remainingBytes -= count.toLong() * bytesPerItem
            require(remainingBytes >= 0) { "Property list allocation limit exceeded" }
        }

        fun readObject(index: Int, depth: Int): Any? {
            require(--remainingNodes >= 0) { "Property list object limit exceeded" }
            if (depth > 64) {
                throw IllegalArgumentException("Property list nesting too deep")
            }
            val position = objectOffset(index)
            val marker = data[position].toInt() and 0xFF
            val type = marker shr 4
            return when (type) {
                0x0 -> when (marker) {
                    0x08 -> false
                    0x09 -> true
                    else -> null
                }
                0x1 -> {
                    val byteCount = 1 shl (marker and 0x0F)
                    var value = 0L
                    for (i in 0 until byteCount) {
                        value = (value shl 8) or (data[position + 1 + i].toLong() and 0xFFL)
                    }
                    when (byteCount) {
                        1 -> value and 0xFFL
                        2 -> value and 0xFFFFL
                        4 -> value and 0xFFFFFFFFL
                        else -> value
                    }
                }
                0x2 -> {
                    val byteCount = 1 shl (marker and 0x0F)
                    val bits = readUnsigned(position + 1, byteCount)
                    if (byteCount == 4) {
                        java.lang.Float.intBitsToFloat(bits.toInt()).toDouble()
                    } else {
                        java.lang.Double.longBitsToDouble(bits)
                    }
                }
                0x3 -> java.lang.Double.longBitsToDouble(readUnsigned(position + 1, 8))
                0x4 -> {
                    val length = readLength(position)
                    reserve(length[0], 1)
                    val value = ByteArray(length[0])
                    System.arraycopy(data, position + length[1], value, 0, length[0])
                    value
                }
                0x5 -> {
                    val length = readLength(position)
                    reserve(length[0], 2)
                    String(data, position + length[1], length[0], ASCII)
                }
                0x6 -> {
                    val length = readLength(position)
                    reserve(length[0], 2)
                    String(data, position + length[1], length[0] * 2, UTF_16BE)
                }
                0x8 -> {
                    val byteCount = (marker and 0x0F) + 1
                    readUnsigned(position + 1, byteCount)
                }
                0xA -> {
                    val length = readLength(position)
                    require(length[0] <= remainingNodes) { "Property list array too large" }
                    reserve(length[0], 8)
                    val list = ArrayList<Any?>(length[0])
                    val references = position + length[1]
                    for (i in 0 until length[0]) {
                        val reference = readUnsigned(references + i * referenceSize, referenceSize).toInt()
                        list.add(readObject(reference, depth + 1))
                    }
                    list
                }
                0xD -> {
                    val length = readLength(position)
                    require(length[0] <= remainingNodes / 2) { "Property list dictionary too large" }
                    reserve(length[0], 48)
                    val map = LinkedHashMap<String, Any?>()
                    val keys = position + length[1]
                    val values = keys + length[0] * referenceSize
                    for (i in 0 until length[0]) {
                        val keyReference = readUnsigned(keys + i * referenceSize, referenceSize).toInt()
                        val valueReference = readUnsigned(values + i * referenceSize, referenceSize).toInt()
                        val key = readObject(keyReference, depth + 1) as? String
                            ?: throw IllegalArgumentException("Invalid property list dictionary key")
                        map[key] =
                            readObject(valueReference, depth + 1)
                    }
                    map
                }
                else -> throw IllegalArgumentException("Unsupported property list marker 0x" + Integer.toHexString(marker))
            }
        }
    }

    fun write(root: Any?): ByteArray {
        val writer = Writer(countObjects(root))
        writer.add(root)

        val body = ByteArrayOutputStream()
        body.write('b'.code)
        body.write('p'.code)
        body.write('l'.code)
        body.write('i'.code)
        body.write('s'.code)
        body.write('t'.code)
        body.write('0'.code)
        body.write('0'.code)

        val objectCount = writer.objects.size
        val offsets = LongArray(objectCount)
        for (i in 0 until objectCount) {
            offsets[i] = body.size().toLong()
            val encoded = writer.objects[i]!!
            body.write(encoded, 0, encoded.size)
        }

        val offsetTableOffset = body.size().toLong()
        val offsetSize = if (offsetTableOffset < 256) 1 else if (offsetTableOffset < 65536) 2 else 4
        for (offset in offsets) {
            writeUnsigned(body, offset, offsetSize)
        }

        for (i in 0 until 6) body.write(0)
        body.write(offsetSize)
        body.write(writer.referenceSize)
        writeUnsigned(body, objectCount.toLong(), 8)
        writeUnsigned(body, 0L, 8)
        writeUnsigned(body, offsetTableOffset, 8)
        return body.toByteArray()
    }

    private fun countObjects(value: Any?): Int {
        if (value is Map<*, *>) {
            var count = 1
            for (child in value.values) {
                count += 1 + countObjects(child)
            }
            return count
        }
        if (value is List<*>) {
            var count = 1
            for (child in value) {
                count += countObjects(child)
            }
            return count
        }
        return 1
    }

    private class Writer(objectCount: Int) {
        val objects = ArrayList<ByteArray?>()
        val referenceSize: Int = if (objectCount < 256) 1 else if (objectCount < 65536) 2 else 4

        fun add(value: Any?): Int {
            val index = objects.size
            objects.add(null)
            val out = ByteArrayOutputStream()
            when (value) {
                is Map<*, *> -> {
                    val keys = IntArray(value.size)
                    val values = IntArray(value.size)
                    var i = 0
                    for ((k, v) in value.entries) {
                        keys[i] = add(k.toString())
                        values[i] = add(v)
                        i++
                    }
                    writeMarker(out, 0xD0, value.size)
                    for (key in keys) writeUnsigned(out, key.toLong(), referenceSize)
                    for (reference in values) writeUnsigned(out, reference.toLong(), referenceSize)
                }
                is List<*> -> {
                    val references = IntArray(value.size)
                    for (i in references.indices) {
                        references[i] = add(value[i])
                    }
                    writeMarker(out, 0xA0, value.size)
                    for (reference in references) writeUnsigned(out, reference.toLong(), referenceSize)
                }
                else -> writeScalar(out, value)
            }
            objects[index] = out.toByteArray()
            return index
        }
    }

    private fun writeScalar(out: ByteArrayOutputStream, value: Any?) {
        when (value) {
            null -> out.write(0x00)
            is Boolean -> out.write(if (value) 0x09 else 0x08)
            is Long, is Int, is Short, is Byte -> writeInteger(out, (value as Number).toLong())
            is Double, is Float -> {
                out.write(0x23)
                writeUnsigned(out, java.lang.Double.doubleToLongBits((value as Number).toDouble()), 8)
            }
            is ByteArray -> {
                writeMarker(out, 0x40, value.size)
                out.write(value, 0, value.size)
            }
            is String -> {
                if (isAscii(value)) {
                    writeMarker(out, 0x50, value.length)
                    val bytes = value.toByteArray(ASCII)
                    out.write(bytes, 0, bytes.size)
                } else {
                    writeMarker(out, 0x60, value.length)
                    val bytes = value.toByteArray(UTF_16BE)
                    out.write(bytes, 0, bytes.size)
                }
            }
            else -> throw IllegalArgumentException("Unsupported property list value: ${value.javaClass}")
        }
    }

    private fun isAscii(string: String): Boolean {
        for (i in 0 until string.length) {
            if (string[i].code > 0x7F) return false
        }
        return true
    }

    private fun writeInteger(out: ByteArrayOutputStream, value: Long) {
        if (value >= 0 && value < 0x100L) {
            out.write(0x10)
            writeUnsigned(out, value, 1)
        } else if (value >= 0 && value < 0x10000L) {
            out.write(0x11)
            writeUnsigned(out, value, 2)
        } else if (value >= 0 && value < 0x100000000L) {
            out.write(0x12)
            writeUnsigned(out, value, 4)
        } else {
            out.write(0x13)
            writeUnsigned(out, value, 8)
        }
    }

    private fun writeMarker(out: ByteArrayOutputStream, type: Int, length: Int) {
        if (length < 15) {
            out.write(type or length)
        } else {
            out.write(type or 0x0F)
            writeInteger(out, length.toLong())
        }
    }

    private fun writeUnsigned(out: ByteArrayOutputStream, value: Long, size: Int) {
        for (i in size - 1 downTo 0) {
            out.write(((value ushr (8 * i)) and 0xFFL).toInt())
        }
    }
}
