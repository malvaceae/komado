import AVFoundation
import KomadoProtocol
import PhotosUI
import SwiftUI
import UIKit
import Vision
import VisionKit

struct PairingScannerView: View {
    var onCode: (PairingInvitation) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var photo: PhotosPickerItem?
    @State private var photoError: String?
    @State private var cameraProblem: CameraProblem?
    @State private var cameraAttempt = 0
    @State private var cameraStatus = AVCaptureDevice.authorizationStatus(for: .video)
    @State private var torchOn = false

    private var scannerSupported: Bool { DataScannerViewController.isSupported }
    private var cameraAuthorized: Bool { cameraStatus == .authorized }
    private var cameraAvailable: Bool {
        scannerSupported && cameraAuthorized && DataScannerViewController.isAvailable
    }
    private var torchAvailable: Bool {
        cameraAvailable && (AVCaptureDevice.default(for: .video)?.hasTorch ?? false)
    }

    var body: some View {
        NavigationStack {
            Group {
                if cameraAvailable, let cameraProblem {
                    ContentUnavailableView {
                        Label(cameraProblem.message, systemImage: "camera")
                    } actions: {
                        Button("再試行") {
                            self.cameraProblem = nil
                            cameraAttempt += 1
                        }
                        photoButton
                    }
                } else if cameraAvailable {
                    ScannerRepresentable(onCode: onCode, onProblem: { cameraProblem = $0 })
                        .id(cameraAttempt)
                } else {
                    photoFallback
                }
            }
            .navigationTitle("QRコード読み取り")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { dismiss() } }
                if cameraAvailable {
                    ToolbarItemGroup(placement: .primaryAction) {
                        photoButton
                        if torchAvailable, cameraProblem == nil {
                            Button(torchOn ? "ライトを消す" : "ライト") { toggleTorch() }
                        }
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                Text(cameraAvailable && cameraProblem == nil ? "MacのQRコードを枠に合わせる" : "MacのQRコードを写した写真を選ぶ")
                    .font(.callout)
                    .padding()
            }
            .onChange(of: photo) { _, item in
                Task { await readPhoto(item) }
            }
            .task { await prepareCamera() }
            .onDisappear { setTorch(false) }
        }
    }

    private var photoFallback: some View {
        ContentUnavailableView {
            Label(fallbackTitle, systemImage: "camera")
        } description: {
            Text(photoError ?? fallbackDetail)
        } actions: {
            if scannerSupported && cameraStatus == .denied {
                Button("設定を開く") {
                    if let url = URL(string: UIApplication.openSettingsURLString) {
                        UIApplication.shared.open(url)
                    }
                }
            }
            photoButton
                .buttonStyle(.borderedProminent)
        }
    }

    private var fallbackTitle: String {
        if scannerSupported && cameraStatus == .denied {
            return "QRコードを読み取るには、カメラの使用許可が必要です。"
        }
        if scannerSupported && cameraAuthorized && !DataScannerViewController.isAvailable {
            return "カメラを使用できません。カメラの状態を確認してください。"
        }
        return "カメラを使用できません。"
    }

    private var fallbackDetail: String {
        if scannerSupported && cameraStatus == .denied {
            return "アプリの設定でカメラを許可するか、MacのQRコードを写した写真から読み取れます。"
        }
        return "MacのQRコードを写した写真から読み取れます。"
    }

    private var photoButton: some View {
        PhotosPicker(selection: $photo, matching: .images) {
            Text("写真から読み取る")
        }
    }

    private func prepareCamera() async {
        guard scannerSupported else { return }
        if cameraStatus == .notDetermined {
            _ = await AVCaptureDevice.requestAccess(for: .video)
        }
        cameraStatus = AVCaptureDevice.authorizationStatus(for: .video)
    }

    private func toggleTorch() {
        setTorch(!torchOn)
    }

    private func setTorch(_ on: Bool) {
        guard let device = AVCaptureDevice.default(for: .video), device.hasTorch else {
            torchOn = false
            return
        }
        do {
            try device.lockForConfiguration()
            device.torchMode = on ? .on : .off
            device.unlockForConfiguration()
            torchOn = on
        } catch {
            torchOn = false
        }
    }

    private func readPhoto(_ item: PhotosPickerItem?) async {
        guard let item else { return }
        do {
            guard let data = try await item.loadTransferable(type: Data.self),
                  let image = UIImage(data: data),
                  let payload = PairingQRDecoder.payload(from: image),
                  let invitation = try? PairingInvitation.decode(payload) else {
                photoError = "QRコードを読み取れませんでした。MacでQRコードを再発行してください。"
                photo = nil
                return
            }
            onCode(invitation)
        } catch {
            photoError = "QRコードを読み取れませんでした。MacでQRコードを再発行してください。"
            photo = nil
        }
    }
}

enum PairingQRDecoder {
    static func payload(from image: UIImage) -> Data? {
        if let cgImage = image.cgImage {
            let request = VNDetectBarcodesRequest()
            request.symbologies = [.qr]
            try? VNImageRequestHandler(cgImage: cgImage, orientation: .up, options: [:]).perform([request])
            let codes = (request.results ?? []).compactMap { observation -> Data? in
                observation.payloadData ?? observation.payloadStringValue?.data(using: .utf8)
            }
            if codes.count == 1 { return codes[0] }
        }
        let ciImage = CIImage(image: image) ?? image.cgImage.map { CIImage(cgImage: $0) }
        guard let ciImage,
              let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                        options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]) else { return nil }
        let codes = detector.features(in: ciImage).compactMap { ($0 as? CIQRCodeFeature)?.messageString?.data(using: .utf8) }
        guard codes.count == 1 else { return nil }
        return codes[0]
    }
}

enum CameraProblem {
    case waiting, unavailable

    var message: String {
        switch self {
        case .waiting: "カメラの使用を待っています。ほかのアプリでカメラを使っている場合は閉じてください。"
        case .unavailable: "カメラを使用できません。カメラの状態を確認してください。"
        }
    }
}

private struct ScannerRepresentable: UIViewControllerRepresentable {
    var onCode: (PairingInvitation) -> Void
    var onProblem: (CameraProblem) -> Void

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(recognizedDataTypes: [.barcode(symbologies: [.qr])],
                                                qualityLevel: .balanced, recognizesMultipleItems: false,
                                                isHighFrameRateTrackingEnabled: false, isHighlightingEnabled: true)
        scanner.delegate = context.coordinator
        do {
            try scanner.startScanning()
        } catch {
            DispatchQueue.main.async { onProblem(.unavailable) }
        }
        return scanner
    }

    func updateUIViewController(_ uiViewController: DataScannerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onCode: onCode, onProblem: onProblem) }

    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let onCode: (PairingInvitation) -> Void
        let onProblem: (CameraProblem) -> Void
        private var delivered = false

        init(onCode: @escaping (PairingInvitation) -> Void, onProblem: @escaping (CameraProblem) -> Void) {
            self.onCode = onCode
            self.onProblem = onProblem
        }

        func dataScanner(_ dataScanner: DataScannerViewController, didAdd addedItems: [RecognizedItem], allItems: [RecognizedItem]) {
            guard !delivered else { return }
            // Komadoの招待ではないQRコードは無視して読み取りを続ける。
            for item in addedItems {
                if case let .barcode(barcode) = item,
                   let data = barcode.observation.payloadData ?? barcode.payloadStringValue?.data(using: .utf8),
                   let invitation = try? PairingInvitation.decode(data) {
                    delivered = true
                    onCode(invitation)
                    return
                }
            }
        }

        func dataScanner(_ dataScanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable) {
            switch error {
            case .cameraRestricted: onProblem(.unavailable)
            default: onProblem(.waiting)
            }
        }
    }
}
