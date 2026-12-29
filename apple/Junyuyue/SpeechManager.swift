import Foundation
import AVFoundation
import Speech

// MARK: - 语音识别实时字幕 + TTS 朗读
// 权限：Info.plist 需 NSMicrophoneUsageDescription / NSSpeechRecognitionUsageDescription
@MainActor
final class SpeechManager: NSObject, ObservableObject {
    @Published var transcript: String = ""       // 实时识别原文
    @Published var isListening = false
    @Published var errorText: String = ""
    /// 一句说完（isFinal 或停顿）时回调，ContentView 拿去翻译成字幕
    var onFinalSentence: ((String) -> Void)?

    private let audioEngine = AVAudioEngine()
    private var recognizer: SFSpeechRecognizer?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var task: SFSpeechRecognitionTask?
    private let synthesizer = AVSpeechSynthesizer()
    private var lastFinal = ""

    func requestPermissions() async -> Bool {
        let speechOK = await withCheckedContinuation { cont in
            SFSpeechRecognizer.requestAuthorization { cont.resume(returning: $0 == .authorized) }
        }
        let micOK = await AVAudioApplication.requestRecordPermission()
        if !speechOK { errorText = "语音识别未授权：设置→隐私与安全性→语音识别→君语悦" }
        if !micOK { errorText = "麦克风未授权：设置→隐私与安全性→麦克风→君语悦" }
        return speechOK && micOK
    }

    func startListening(localeID: String) {
        Task {
            guard await requestPermissions() else { return }
            stopListening()
            recognizer = SFSpeechRecognizer(locale: Locale(identifier: localeID))
            guard let recognizer, recognizer.isAvailable else {
                errorText = "该语言语音识别不可用（\(localeID)），换一种识别语言试试"; return
            }
            do {
                let session = AVAudioSession.sharedInstance()
                try session.setCategory(.record, mode: .measurement, options: .duckOthers)
                try session.setActive(true, options: .notifyOthersOnDeactivation)
                let req = SFSpeechAudioBufferRecognitionRequest()
                req.shouldReportPartialResults = true
                if recognizer.supportsOnDeviceRecognition { req.requiresOnDeviceRecognition = false }
                request = req
                let input = audioEngine.inputNode
                let format = input.outputFormat(forBus: 0)
                input.removeTap(onBus: 0)
                input.installTap(onBus: 0, bufferSize: 1024, format: format) { [weak self] buf, _ in
                    self?.request?.append(buf)
                }
                audioEngine.prepare()
                try audioEngine.start()
                isListening = true
                errorText = ""
                task = recognizer.recognitionTask(with: req) { [weak self] result, error in
                    Task { @MainActor in
                        guard let self else { return }
                        if let result {
                            self.transcript = result.bestTranscription.formattedString
                            if result.isFinal, !self.transcript.isEmpty,
                               self.transcript != self.lastFinal {
                                self.lastFinal = self.transcript
                                self.onFinalSentence?(self.transcript)
                            }
                        }
                        if let error {
                            // 系统约 1 分钟会断一次，自动重启保持字幕不断
                            if self.isListening {
                                self.errorText = "识别重连中…（\(error.localizedDescription)）"
                                let lang = localeID
                                self.stopListening(keepFlag: true)
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
                                    self.startListening(localeID: lang)
                                }
                            }
                        }
                    }
                }
            } catch {
                errorText = "启动录音失败：\(error.localizedDescription)"
                isListening = false
            }
        }
    }

    func stopListening(keepFlag: Bool = false) {
        if audioEngine.isRunning { audioEngine.stop() }
        audioEngine.inputNode.removeTap(onBus: 0)
        request?.endAudio()
        task?.cancel()
        request = nil; task = nil
        if !keepFlag { isListening = false }
    }

    // MARK: TTS
    func speak(_ text: String, langCode: String, rate: Double) {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        synthesizer.stopSpeaking(at: .immediate)
        let u = AVSpeechUtterance(string: t)
        u.voice = AVSpeechSynthesisVoice(language: LanguageOption.by(code: langCode).speechCode)
        u.rate = Float(max(0.1, min(0.9, rate)))  // AVSpeech 默认约 0.5
        try? AVAudioSession.sharedInstance().setCategory(.playback, options: .duckOthers)
        try? AVAudioSession.sharedInstance().setActive(true)
        synthesizer.speak(u)
    }
    func stopSpeaking() { synthesizer.stopSpeaking(at: .immediate) }
}
