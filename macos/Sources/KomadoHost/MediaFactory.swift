import LiveKitWebRTC

enum MediaFactory {
    static func create(preferVP8: Bool = false) -> LKRTCPeerConnectionFactory {
        let encoder = LKRTCDefaultVideoEncoderFactory()
        if preferVP8, let codec = LKRTCDefaultVideoEncoderFactory.supportedCodecs().first(where: { $0.name == "VP8" }) {
            encoder.preferredCodec = codec
        }
        return LKRTCPeerConnectionFactory(audioDeviceModuleType: .audioEngine, bypassVoiceProcessing: true,
                                          encoderFactory: encoder, decoderFactory: LKRTCDefaultVideoDecoderFactory(),
                                          audioProcessingModule: nil)
    }
}
