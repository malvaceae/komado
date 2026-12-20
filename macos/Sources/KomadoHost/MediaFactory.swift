import LiveKitWebRTC

enum MediaFactory {
    static func create() -> LKRTCPeerConnectionFactory {
        // 受信側がフレームを組み立てたらすぐに表示できるよう、RTPで再生待ち時間を0に指定する。
        LKRTCPeerConnectionFactory.configureFieldTrials("WebRTC-ForceSendPlayoutDelay/min_ms:0,max_ms:0/")
        return LKRTCPeerConnectionFactory(audioDeviceModuleType: .audioEngine, bypassVoiceProcessing: true,
                                          encoderFactory: LKRTCDefaultVideoEncoderFactory(), decoderFactory: LKRTCDefaultVideoDecoderFactory(),
                                          audioProcessingModule: nil)
    }
}
