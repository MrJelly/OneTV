package io.github.airplayreceiver.protocol

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.LinkedHashMap
import java.util.Locale

class ControlMessage private constructor(
    val method: String,
    val path: String,
    val protocol: String,
    val headers: Map<String, String>,
    val body: ByteArray,
) {

    fun header(name: String): String? = headers[name.lowercase(Locale.US)]

    class Response {
        var status: Int = 200
        var reason: String = "OK"
        val headers: MutableMap<String, String> = LinkedHashMap()
        var body: ByteArray = ByteArray(0)
        var closeAfterSending: Boolean = false

        fun status(status: Int, reason: String): Response {
            this.status = status
            this.reason = reason
            return this
        }

        fun header(name: String, value: String): Response {
            headers[name] = value
            return this
        }

        fun body(contentType: String, content: ByteArray): Response {
            headers["Content-Type"] = contentType
            body = content
            return this
        }

        @Throws(IOException::class)
        fun write(out: OutputStream, protocol: String) {
            val head = StringBuilder()
            head.append(protocol).append(' ').append(status).append(' ').append(reason).append("\r\n")
            for ((key, value) in headers) {
                head.append(key).append(": ").append(value).append("\r\n")
            }
            head.append("Content-Length: ").append(body.size).append("\r\n\r\n")
            out.write(head.toString().toByteArray(ASCII))
            out.write(body)
            out.flush()
        }
    }

    companion object {
        private val ASCII = Charset.forName("US-ASCII")
        private const val MAXIMUM_BODY = 32 * 1024 * 1024

        @Throws(IOException::class)
        fun read(input: InputStream): ControlMessage? {
            var requestLine = readLine(input)
            while (requestLine != null && requestLine.isEmpty()) {
                requestLine = readLine(input)
            }
            if (requestLine == null) {
                return null
            }
            val parts = requestLine.split(" ").dropLastWhile { it.isEmpty() }
            if (parts.size < 3) {
                throw IOException("Malformed request line: $requestLine")
            }
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }
            var contentLength = 0
            val lengthHeader = headers["content-length"]
            if (lengthHeader != null) {
                contentLength = try {
                    lengthHeader.trim().toInt()
                } catch (_: NumberFormatException) {
                    throw IOException("Malformed content length: $lengthHeader")
                }
            }
            if (contentLength < 0 || contentLength > MAXIMUM_BODY) {
                throw IOException("Unreasonable content length $contentLength")
            }
            val body = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val count = input.read(body, read, contentLength - read)
                if (count < 0) {
                    throw IOException("Connection closed inside request body")
                }
                read += count
            }
            return ControlMessage(parts[0], parts[1], parts[parts.size - 1], headers, body)
        }

        @Throws(IOException::class)
        private fun readLine(input: InputStream): String? {
            val line = ByteArrayOutputStream(128)
            while (true) {
                val value = input.read()
                if (value < 0) {
                    return if (line.size() == 0) null else line.toString("US-ASCII")
                }
                if (value == '\n'.code) {
                    break
                }
                if (value != '\r'.code) {
                    line.write(value)
                }
                if (line.size() > 16384) {
                    throw IOException("Header line too long")
                }
            }
            return line.toString("UTF-8")
        }
    }
}
