import AVFoundation
import CoreMedia
import CoreVideo
import LiveKitWebRTC
import UIKit

final class SampleBufferVideoView: UIView, LKRTCVideoRenderer {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }

    private var displayLayer: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }
    private(set) var videoSize = CGSize.zero
    var onVideoSize: ((CGSize) -> Void)?
    var onFirstFrame: (() -> Void)?
    private var firstFrameSent = false

    override init(frame: CGRect) {
        super.init(frame: frame)
        isOpaque = true
        backgroundColor = .black
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = UIColor.black.cgColor
    }

    required init?(coder: NSCoder) { nil }

    nonisolated func setSize(_ size: CGSize) {
        DispatchQueue.main.async { [weak self] in
            self?.updateVideoSize(size)
        }
    }

    nonisolated func renderFrame(_ frame: LKRTCVideoFrame?) {
        guard let frame, let sample = Self.sampleBuffer(from: frame) else { return }
        nonisolated(unsafe) let pending = sample
        let size = CGSize(width: CGFloat(frame.width), height: CGFloat(frame.height))
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.updateVideoSize(size)
            if self.displayLayer.status == .failed { self.displayLayer.flush() }
            self.displayLayer.enqueue(pending)
            if !self.firstFrameSent {
                self.firstFrameSent = true
                self.onFirstFrame?()
            }
        }
    }

    private func updateVideoSize(_ size: CGSize) {
        guard size.width > 0, size.height > 0, size != videoSize else { return }
        videoSize = size
        onVideoSize?(size)
    }

    nonisolated private static func sampleBuffer(from frame: LKRTCVideoFrame) -> CMSampleBuffer? {
        guard let pixelBuffer = pixelBuffer(from: frame) else { return nil }
        var format: CMVideoFormatDescription?
        guard CMVideoFormatDescriptionCreateForImageBuffer(allocator: kCFAllocatorDefault,
                                                           imageBuffer: pixelBuffer,
                                                           formatDescriptionOut: &format) == noErr,
              let format else { return nil }
        var timing = CMSampleTimingInfo(duration: .invalid,
                                        presentationTimeStamp: CMTime(value: frame.timeStampNs, timescale: 1_000_000_000),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(allocator: kCFAllocatorDefault,
                                                       imageBuffer: pixelBuffer,
                                                       formatDescription: format,
                                                       sampleTiming: &timing,
                                                       sampleBufferOut: &sample) == noErr,
              let sample else { return nil }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) as? [NSMutableDictionary],
           let first = attachments.first {
            first[kCMSampleAttachmentKey_DisplayImmediately] = true
        }
        return sample
    }

    nonisolated private static func pixelBuffer(from frame: LKRTCVideoFrame) -> CVPixelBuffer? {
        if let buffer = frame.buffer as? LKRTCCVPixelBuffer { return buffer.pixelBuffer }
        return pixelBuffer(from: frame.buffer.toI420())
    }

    nonisolated private static func pixelBuffer(from buffer: LKRTCYUVPlanarBuffer) -> CVPixelBuffer? {
        let width = Int(buffer.width)
        let height = Int(buffer.height)
        var pixelBuffer: CVPixelBuffer?
        let attributes: [CFString: Any] = [
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            kCVPixelBufferMetalCompatibilityKey: true
        ]
        guard CVPixelBufferCreate(kCFAllocatorDefault, width, height,
                                  kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                                  attributes as CFDictionary, &pixelBuffer) == kCVReturnSuccess,
              let pixelBuffer else { return nil }
        CVPixelBufferLockBaseAddress(pixelBuffer, [])
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, []) }
        guard let yDest = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 0),
              let uvDest = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 1) else { return nil }
        let yStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 0)
        let uvStride = CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 1)
        for row in 0..<height {
            memcpy(yDest.advanced(by: row * yStride),
                   buffer.dataY.advanced(by: row * Int(buffer.strideY)),
                   width)
        }
        let chromaHeight = Int(buffer.chromaHeight)
        let chromaWidth = Int(buffer.chromaWidth)
        for row in 0..<chromaHeight {
            let dest = uvDest.advanced(by: row * uvStride).assumingMemoryBound(to: UInt8.self)
            let u = buffer.dataU.advanced(by: row * Int(buffer.strideU))
            let v = buffer.dataV.advanced(by: row * Int(buffer.strideV))
            for column in 0..<chromaWidth {
                dest[column * 2] = u[column]
                dest[column * 2 + 1] = v[column]
            }
        }
        return pixelBuffer
    }
}
