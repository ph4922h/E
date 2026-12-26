package br.familia.e.webrtc

import br.familia.e.BuildConfig
import org.webrtc.PeerConnection

data class OfferMediaDirections(
    val hasAudio: Boolean,
    val audioSendRecv: Boolean,
    val hasVideo: Boolean,
    val videoSendRecv: Boolean
)

object WebRtcConfig {
    fun buildIceServers(): List<PeerConnection.IceServer> {
        val servers = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )

        val rawTurnUrls = BuildConfig.TURN_URL.trim()
        if (rawTurnUrls.isNotEmpty()) {
            val urls = rawTurnUrls.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            if (urls.isNotEmpty()) {
                val builder = PeerConnection.IceServer.builder(urls)
                if (BuildConfig.TURN_USERNAME.isNotBlank()) {
                    builder.setUsername(BuildConfig.TURN_USERNAME.trim())
                }
                if (BuildConfig.TURN_CREDENTIAL.isNotBlank()) {
                    builder.setPassword(BuildConfig.TURN_CREDENTIAL.trim())
                }
                servers.add(builder.createIceServer())
            }
        }
        return servers
    }

    fun buildRtcConfiguration(): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(buildIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }
    }

    /**
     * Analisa as seções m=audio e m=video do offerSdp enviado por H
     * para detectar se cada mídia está em recvonly (padrão) ou sendrecv (duas vias).
     */
    fun inspectOfferDirections(offerSdp: String): OfferMediaDirections {
        var currentSection = ""
        var hasAudio = false
        var audioSendRecv = false
        var hasVideo = false
        var videoSendRecv = false

        for (rawLine in offerSdp.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("m=audio") -> {
                    currentSection = "audio"
                    hasAudio = true
                }
                line.startsWith("m=video") -> {
                    currentSection = "video"
                    hasVideo = true
                }
                line.startsWith("m=") -> {
                    currentSection = "other"
                }
                line == "a=sendrecv" || line == "a=sendonly" -> {
                    if (currentSection == "audio") audioSendRecv = true
                    if (currentSection == "video") videoSendRecv = true
                }
            }
        }

        return OfferMediaDirections(
            hasAudio = hasAudio,
            audioSendRecv = audioSendRecv,
            hasVideo = hasVideo,
            videoSendRecv = videoSendRecv
        )
    }

    fun offerIsTwoWay(offerSdp: String?): Boolean {
        if (offerSdp.isNullOrBlank()) return false
        val dirs = inspectOfferDirections(offerSdp)
        return dirs.audioSendRecv || dirs.videoSendRecv
    }
}
