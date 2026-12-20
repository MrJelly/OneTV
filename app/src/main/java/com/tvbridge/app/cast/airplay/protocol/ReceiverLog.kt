package com.tvbridge.app.cast.airplay.protocol

object ReceiverLog {

    fun interface Sink {
        fun write(level: Int, tag: String, message: String, error: Throwable?)
    }

    const val DEBUG = 3
    const val INFO = 4
    const val WARN = 5
    const val ERROR = 6

    @Volatile
    private var sink: Sink = Sink { _, tag, message, error ->
        println("$tag: $message")
        error?.printStackTrace(System.out)
    }

    fun setSink(newSink: Sink) {
        sink = newSink
    }

    fun d(tag: String, message: String) {
        sink.write(DEBUG, tag, message, null)
    }

    fun i(tag: String, message: String) {
        sink.write(INFO, tag, message, null)
    }

    fun w(tag: String, message: String) {
        sink.write(WARN, tag, message, null)
    }

    fun w(tag: String, message: String, error: Throwable?) {
        sink.write(WARN, tag, message, error)
    }

    fun e(tag: String, message: String, error: Throwable?) {
        sink.write(ERROR, tag, message, error)
    }

    fun hex(data: ByteArray, offset: Int, length: Int): String {
        val builder = StringBuilder(length * 2)
        for (i in 0 until length) {
            builder.append(String.format("%02x", data[offset + i].toInt() and 0xFF))
        }
        return builder.toString()
    }

    fun hex(data: ByteArray): String = hex(data, 0, data.size)
}
