import Foundation
import SwiftUI

// MARK: - 君语悦 苹果版 数据模型
// 逆向 LunaTranslator 移动版功能映射：多引擎翻译 / OCR / 语音字幕 / TTS / 历史收藏 / Anki 导出

enum TranslationEngineKind: String, CaseIterable, Codable, Identifiable {
    case googleFree = "Google免费"
    case myMemory = "MyMemory免费"
    case llm = "大模型"
    var id: String { rawValue }
    var desc: String {
        switch self {
        case .googleFree: return "translate.googleapis.com gtx 接口，免 Key"
        case .myMemory: return "api.mymemory.translated.net，免 Key（有日限额）"
        case .llm: return "OpenAI 兼容接口，用户自填 Key / Base / Model"
        }
    }
}

struct LanguageOption: Identifiable, Hashable {
    let code: String          // 翻译接口用
    let name: String          // 中文名
    let speechCode: String    // TTS / 语音识别用 BCP-47
    var id: String { code }
    static let all: [LanguageOption] = [
        .init(code: "auto", name: "自动检测", speechCode: "zh-CN"),
        .init(code: "zh-CN", name: "简体中文", speechCode: "zh-CN"),
        .init(code: "zh-TW", name: "繁体中文", speechCode: "zh-TW"),
        .init(code: "en", name: "英语", speechCode: "en-US"),
        .init(code: "ja", name: "日语", speechCode: "ja-JP"),
        .init(code: "ko", name: "韩语", speechCode: "ko-KR"),
        .init(code: "fr", name: "法语", speechCode: "fr-FR"),
        .init(code: "de", name: "德语", speechCode: "de-DE"),
        .init(code: "es", name: "西班牙语", speechCode: "es-ES"),
        .init(code: "ru", name: "俄语", speechCode: "ru-RU"),
        .init(code: "pt", name: "葡萄牙语", speechCode: "pt-PT"),
        .init(code: "it", name: "意大利语", speechCode: "it-IT"),
        .init(code: "ar", name: "阿拉伯语", speechCode: "ar-SA"),
        .init(code: "th", name: "泰语", speechCode: "th-TH"),
        .init(code: "vi", name: "越南语", speechCode: "vi-VN"),
    ]
    static func by(code: String) -> LanguageOption {
        all.first { $0.code == code } ?? all[1]
    }
}

struct HistoryItem: Identifiable, Codable, Hashable {
    var id: UUID = UUID()
    var source: String
    var result: String
    var fromCode: String
    var toCode: String
    var engine: String
    var isFavorite: Bool = false
    var date: Date = Date()
}

@MainActor
final class AppStore: ObservableObject {
    @Published var history: [HistoryItem] = [] { didSet { save() } }
    @AppStorage("engine") var engineRaw: String = TranslationEngineKind.googleFree.rawValue
    @AppStorage("fromCode") var fromCode: String = "auto"
    @AppStorage("toCode") var toCode: String = "zh-CN"
    @AppStorage("llmBase") var llmBase: String = "https://api.deepseek.com/v1"
    @AppStorage("llmModel") var llmModel: String = "deepseek-chat"
    // Key 存 UserDefaults 仅为源码演示；正式版建议改 Keychain（见 README）
    @AppStorage("llmKey") var llmKey: String = ""
    @AppStorage("ttsRate") var ttsRate: Double = 0.5
    @AppStorage("autoSpeak") var autoSpeak: Bool = false
    @AppStorage("speechLang") var speechLang: String = "ja-JP"

    var engine: TranslationEngineKind {
        get { TranslationEngineKind(rawValue: engineRaw) ?? .googleFree }
        set { engineRaw = newValue.rawValue }
    }
    var favorites: [HistoryItem] { history.filter(\.isFavorite) }

    private let key = "junyuyue.history.v1"
    init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([HistoryItem].self, from: data) {
            history = decoded
        }
    }
    private func save() {
        if let data = try? JSONEncoder().encode(history) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
    func add(source: String, result: String) {
        let s = source.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !s.isEmpty, !result.isEmpty else { return }
        history.removeAll { $0.source == s && $0.result == result }
        history.insert(HistoryItem(source: s, result: result, fromCode: fromCode,
                                   toCode: toCode, engine: engineRaw), at: 0)
        if history.count > 500 { history = Array(history.prefix(500)) }
    }
    func toggleFavorite(_ item: HistoryItem) {
        guard let i = history.firstIndex(where: { $0.id == item.id }) else { return }
        history[i].isFavorite.toggle()
    }
    func delete(_ item: HistoryItem) { history.removeAll { $0.id == item.id } }
    func clearHistory(keepFavorites: Bool = true) {
        history = keepFavorites ? favorites : []
    }
    /// Anki 导入用 TSV：正面 \t 背面 \t 标签（制表符/换行转义为空格）
    func ankiTSV(favoritesOnly: Bool) -> String {
        let rows = favoritesOnly ? favorites : history
        return rows.map { item in
            let esc: (String) -> String = {
                $0.replacingOccurrences(of: "\t", with: " ")
                  .replacingOccurrences(of: "\n", with: "<br>")
            }
            return "\(esc(item.source))\t\(esc(item.result))\t君语悦 \(item.fromCode)-\(item.toCode)"
        }.joined(separator: "\n")
    }
}
