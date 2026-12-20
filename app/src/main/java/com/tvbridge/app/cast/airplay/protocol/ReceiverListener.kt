package com.tvbridge.app.cast.airplay.protocol

interface ReceiverListener {

    fun onClientConnected(clientName: String?, clientModel: String?)

    fun onClientDisconnected()

    fun onMirroringStarted()

    fun onMirroringStopped()

    fun onVideoParameters(sequenceParameterSet: ByteArray, pictureParameterSet: ByteArray, width: Int, height: Int)

    fun onVideoFrame(accessUnit: ByteArray, timestampNanoseconds: Long, keyFrame: Boolean)

    fun onAudioStarted(compressionType: Int, samplesPerFrame: Int, screenAudio: Boolean)

    fun onAudioFrame(frame: ByteArray, rtpTimestamp: Long)

    fun onAudioFlush()

    fun onAudioStopped()

    fun onVolume(decibels: Float)

    fun onPhoto(image: ByteArray)

    fun onPhotoStopped()
}
