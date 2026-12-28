package com.tvbridge.app.cast.upnp

import com.tvbridge.app.cast.CastSession
import com.tvbridge.app.cast.PlaybackSpeedPolicy
import com.tvbridge.app.cast.TransportActions

class SoapRouter(private val session: CastSession, private val syncAudio: () -> Unit = {}) {

    data class Result(val httpStatus: Int, val body: String)

    @JvmOverloads
    fun route(request: SoapRequest?, senderHost: String? = null): Result {
        if (request == null) return Result(400, SoapResponses.fault(402, "Invalid Args"))
        val (service, action, args) = request
        return when (service) {
            UpnpService.AVT -> routeAvt(action, args, senderHost)
            UpnpService.RCS -> routeRcs(action, args)
            UpnpService.CM -> routeCm(action, args)
        }
    }

    private fun ok(action: String, service: UpnpService) =
        Result(200, SoapResponses.empty(action, service))

    private fun invalidAction() = Result(401, SoapResponses.fault(401, "Invalid Action"))

    private fun transportLocked() = Result(500, SoapResponses.fault(705, "Transport is locked"))

    private fun routeAvt(action: String, args: Map<String, String>, senderHost: String?): Result = when (action) {
        "SetAVTransportURI" -> {
            val uri = args["CurrentURI"]?.trim().orEmpty()
            val parsed = runCatching { java.net.URI(uri) }.getOrNull()
            if (uri.isNotEmpty() && (parsed?.host == null || parsed.scheme?.lowercase() !in setOf("http", "https"))) {
                Result(400, SoapResponses.fault(714, "Illegal MIME-type"))
            } else if (!session.setUri(uri, args["CurrentURIMetaData"], senderHost)) {
                transportLocked()
            } else {
                if (session.currentUri != null) session.play()
                ok(action, UpnpService.AVT)
            }
        }
        "SetNextAVTransportURI" -> {
            val uri = args["NextURI"]?.trim().orEmpty()
            val parsed = runCatching { java.net.URI(uri) }.getOrNull()
            if (uri.isNotEmpty() && (parsed?.host == null || parsed.scheme?.lowercase() !in setOf("http", "https"))) {
                Result(400, SoapResponses.fault(714, "Illegal MIME-type"))
            } else if (!session.setNextUri(uri, args["NextURIMetaData"], senderHost)) {
                transportLocked()
            } else {
                ok(action, UpnpService.AVT)
            }
        }
        "Play" -> {
            if (!session.play()) {
                transportLocked()
            } else {
                PlaybackSpeedPolicy.parseExplicitUpnpSpeed(args["Speed"])?.let {
                    session.setPlaybackSpeed(it, fromUpnp = true)
                }
                ok(action, UpnpService.AVT)
            }
        }
        "Pause" -> {
            session.pause()
            ok(action, UpnpService.AVT)
        }
        "Stop" -> {
            session.stop()
            ok(action, UpnpService.AVT)
        }
        "Seek" -> {
            val unit = args["Unit"]
            if (unit != "REL_TIME" && unit != "ABS_TIME") {
                Result(500, SoapResponses.fault(710, "Seek mode not supported"))
            } else {
                val target = UpnpTime.parseHmsToMs(args["Target"])
                if (target == null) {
                    Result(500, SoapResponses.fault(711, "Illegal seek target"))
                } else if (session.currentUri == null || session.isLive()) {
                    Result(500, SoapResponses.fault(701, "Transition not available"))
                } else {
                    session.seekTo(target)
                    ok(action, UpnpService.AVT)
                }
            }
        }
        "GetPositionInfo" -> Result(
            200,
            SoapResponses.getPositionInfo(
                track = if (session.currentUri != null) 1 else 0,
                relTimeMs = session.positionMs(),
                durationMs = session.durationMs(),
                trackMetaData = session.currentMetaData,
                currentUri = session.currentUri,
            ),
        )
        "GetTransportInfo" -> Result(
            200,
            SoapResponses.getTransportInfo(
                state = session.state.name,
                currentSpeed = PlaybackSpeedPolicy.formatUpnpSpeed(session.playbackSpeed),
            ),
        )
        "GetMediaInfo" -> Result(
            200,
            SoapResponses.getMediaInfo(
                nrTracks = if (session.currentUri != null) 1 else 0,
                durationMs = session.durationMs(),
                currentUri = session.currentUri,
                currentUriMetaData = session.currentMetaData,
                next = session.nextMedia,
            ),
        )
        "GetTransportSettings" -> Result(200, SoapResponses.getTransportSettings())
        "GetDeviceCapabilities" -> Result(200, SoapResponses.getDeviceCapabilities())
        "GetCurrentTransportActions" -> Result(
            200,
            SoapResponses.getCurrentTransportActions(
                TransportActions.forState(session.state, session.currentUri != null, session.isLive()),
            ),
        )
        else -> invalidAction()
    }

    private fun routeRcs(action: String, args: Map<String, String>): Result = when (action) {
        "SetVolume" -> {
            if (isMasterChannel(args["Channel"])) {
                args["DesiredVolume"]?.toIntOrNull()?.let { session.setVolume(it) }
            }
            ok(action, UpnpService.RCS)
        }
        "GetVolume" -> {
            syncAudio()
            Result(200, SoapResponses.getVolume(session.volume))
        }
        "SetMute" -> {
            if (isMasterChannel(args["Channel"])) {
                parseUpnpBoolean(args["DesiredMute"])?.let { session.setMute(it) }
            }
            ok(action, UpnpService.RCS)
        }
        "GetMute" -> {
            syncAudio()
            Result(200, SoapResponses.getMute(session.muted))
        }
        "ListPresets" -> Result(200, SoapResponses.listPresets())
        "SelectPreset" -> ok(action, UpnpService.RCS)
        "GetVolumeDBRange" -> Result(200, SoapResponses.getVolumeDbRange())
        else -> invalidAction()
    }

    private fun isMasterChannel(channel: String?): Boolean =
        channel.isNullOrBlank() || channel.equals("Master", ignoreCase = true)

    private fun parseUpnpBoolean(raw: String?): Boolean? = when (raw?.trim()?.lowercase()) {
        "1", "true", "yes" -> true
        "0", "false", "no" -> false
        else -> null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun routeCm(action: String, args: Map<String, String>): Result = when (action) {
        "GetProtocolInfo" -> Result(200, SoapResponses.getProtocolInfo())
        "GetCurrentConnectionIDs" -> Result(200, SoapResponses.getCurrentConnectionIDs())
        "GetCurrentConnectionInfo" -> Result(
            200,
            SoapResponses.getCurrentConnectionInfo(SINK_PROTOCOL_SAMPLE),
        )
        else -> invalidAction()
    }

    private companion object {

        const val SINK_PROTOCOL_SAMPLE = "http-get:*:video/mp4:*"
    }
}
