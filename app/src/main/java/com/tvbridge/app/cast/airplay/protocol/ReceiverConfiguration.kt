package com.tvbridge.app.cast.airplay.protocol

import java.nio.charset.Charset
import java.util.LinkedHashMap
import java.util.UUID

class ReceiverConfiguration(
    name: String,
    val deviceIdentifier: ByteArray,
    val identitySeed: ByteArray,
    val displayWidth: Int,
    val displayHeight: Int,
    val maximumFramesPerSecond: Int,
    val controlPort: Int,
) {
    val name: String = run {
        var base = name.trim().ifEmpty { "OneTV" }
        while (base.toByteArray(Charsets.UTF_8).size > 50) {
            base = base.substring(0, base.offsetByCodePoints(base.length, -1))
        }
        base.trimEnd()
    }

    fun deviceIdentifierText(withSeparators: Boolean): String {
        val builder = StringBuilder()
        for (i in deviceIdentifier.indices) {
            if (withSeparators && i > 0) builder.append(':')
            builder.append(String.format("%02X", deviceIdentifier[i].toInt() and 0xFF))
        }
        return builder.toString()
    }

    fun pairingIdentifier(): String =
        UUID.nameUUIDFromBytes(concatenate("pairing", deviceIdentifier)).toString()

    fun displayIdentifier(): String =
        UUID.nameUUIDFromBytes(concatenate("display", deviceIdentifier)).toString()

    fun publicKeyHex(): String = ReceiverLog.hex(LegacyPairing.publicKeyForSeed(identitySeed))

    fun hostName(): String = "AirPlay-${deviceIdentifierText(false)}.local"

    fun raopInstanceName(): String = "${deviceIdentifierText(false)}@$name"

    fun airPlayTxt(): Map<String, String> {
        val txt = LinkedHashMap<String, String>()
        txt["deviceid"] = deviceIdentifierText(true)
        txt["features"] = FEATURES_TEXT
        txt["pw"] = "false"
        txt["flags"] = "0x4"
        txt["model"] = MODEL
        txt["pk"] = publicKeyHex()
        txt["pi"] = pairingIdentifier()
        txt["srcvers"] = SOURCE_VERSION
        txt["vv"] = "2"
        return txt
    }

    fun raopTxt(): Map<String, String> {
        val txt = LinkedHashMap<String, String>()
        txt["ch"] = "2"
        txt["cn"] = "0,1,2,3"
        txt["da"] = "true"
        txt["et"] = "0,3,5"
        txt["vv"] = "2"
        txt["ft"] = FEATURES_TEXT
        txt["am"] = MODEL
        txt["md"] = "0,1,2"
        txt["rhd"] = "5.6.0.0"
        txt["pw"] = "false"
        txt["sf"] = "0x4"
        txt["sr"] = "44100"
        txt["ss"] = "16"
        txt["sv"] = "false"
        txt["tp"] = "UDP"
        txt["txtvers"] = "1"
        txt["vs"] = SOURCE_VERSION
        txt["vn"] = "65537"
        txt["pk"] = publicKeyHex()
        return txt
    }

    companion object {
        const val FEATURES = 0x5A7FFEE6L
        const val FEATURES_TEXT = "0x5A7FFEE6,0x0"
        const val MODEL = "AppleTV3,2"
        const val SOURCE_VERSION = "220.68"

        private fun concatenate(label: String, value: ByteArray): ByteArray {
            val prefix = label.toByteArray(Charset.forName("US-ASCII"))
            val result = ByteArray(prefix.size + value.size)
            System.arraycopy(prefix, 0, result, 0, prefix.size)
            System.arraycopy(value, 0, result, prefix.size, value.size)
            return result
        }
    }
}
