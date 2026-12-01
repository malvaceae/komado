import LiveKitWebRTC

enum MediaFactory {
    static func create() -> LKRTCPeerConnectionFactory {
        LKRTCPeerConnectionFactory(audioDeviceModuleType: .audioEngine, bypassVoiceProcessing: true,
                                   encoderFactory: LKRTCDefaultVideoEncoderFactory(),
                                   decoderFactory: LKRTCDefaultVideoDecoderFactory(), audioProcessingModule: nil)
    }
}
