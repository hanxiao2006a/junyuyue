import Foundation
import Vision
import UIKit

// MARK: - Vision OCR：拍照 / 相册选图识别（中/英/日/韩等，离线系统框架）
enum OCRManager {
    /// 识别图片文字，按行返回拼接文本。languages 为 Vision 语言代码。
    static func recognize(image: UIImage,
                          languages: [String] = ["zh-Hans", "zh-Hant", "en-US", "ja-JP", "ko-KR"]) async throws -> String {
        guard let cg = image.cgImage else {
            throw NSError(domain: "OCR", code: 1,
                          userInfo: [NSLocalizedDescriptionKey: "图片无法读取"])
        }
        return try await withCheckedThrowingContinuation { cont in
            let req = VNRecognizeTextRequest { request, error in
                if let error { cont.resume(throwing: error); return }
                let obs = (request.results as? [VNRecognizedTextObservation]) ?? []
                // 按纵坐标从上到下排序（Vision 原点在左下）
                let lines = obs
                    .sorted { $0.boundingBox.origin.y > $1.boundingBox.origin.y }
                    .compactMap { $0.topCandidates(1).first?.string }
                cont.resume(returning: lines.joined(separator: "\n"))
            }
            req.recognitionLevel = .accurate
            req.usesLanguageCorrection = true
            req.recognitionLanguages = languages
            let handler = VNImageRequestHandler(cgImage: cg,
                                                orientation: cgOrientation(image.imageOrientation),
                                                options: [:])
            DispatchQueue.global(qos: .userInitiated).async {
                do { try handler.perform([req]) }
                catch { cont.resume(throwing: error) }
            }
        }
    }
    private static func cgOrientation(_ o: UIImage.Orientation) -> CGImagePropertyOrientation {
        switch o {
        case .up: return .up
        case .down: return .down
        case .left: return .left
        case .right: return .right
        case .upMirrored: return .upMirrored
        case .downMirrored: return .downMirrored
        case .leftMirrored: return .leftMirrored
        case .rightMirrored: return .rightMirrored
        @unknown default: return .up
        }
    }
}
