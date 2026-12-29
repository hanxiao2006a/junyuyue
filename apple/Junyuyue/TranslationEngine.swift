import Foundation

// MARK: - 翻译引擎：Google 免费 gtx / MyMemory 免费 / OpenAI 兼容大模型
enum TranslationError: LocalizedError {
    case empty, network(String), badResponse, needKey, http(Int, String)
    var errorDescription: String? {
        switch self {
        case .empty: return "原文为空"
        case .network(let m): return "网络错误：\(m)"
        case .badResponse: return "接口返回无法解析"
        case .needKey: return "请先在「设置」填写大模型 API Key"
        case .http(let c, let m): return "HTTP \(c)：\(m)"
        }
    }
}

enum TranslationEngine {
    static func translate(text: String, from: String, to: String,
                          kind: TranslationEngineKind,
                          llmBase: String, llmModel: String, llmKey: String) async throws -> String {
        let t = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { throw TranslationError.empty }
        switch kind {
        case .googleFree: return try await google(text: t, from: from, to: to)
        case .myMemory:   return try await myMemory(text: t, from: from, to: to)
        case .llm:        return try await llm(text: t, from: from, to: to,
                                               base: llmBase, model: llmModel, key: llmKey)
        }
    }

    // Google translate_a/single?client=gtx&dt=t —— 免费网页接口，可能限流/变更
    private static func google(text: String, from: String, to: String) async throws -> String {
        var c = URLComponents(string: "https://translate.googleapis.com/translate_a/single")!
        c.queryItems = [
            .init(name: "client", value: "gtx"),
            .init(name: "sl", value: from),
            .init(name: "tl", value: to),
            .init(name: "dt", value: "t"),
            .init(name: "q", value: text),
        ]
        let data = try await get(c.url!)
        // 返回 [[["译文","原文",...],...],...]
        guard let arr = try? JSONSerialization.jsonObject(with: data) as? [Any],
              let segs = arr.first as? [Any] else { throw TranslationError.badResponse }
        let out = segs.compactMap { ($0 as? [Any])?.first as? String }.joined()
        guard !out.isEmpty else { throw TranslationError.badResponse }
        return out
    }

    // MyMemory: GET /get?q=&langpair=ja|zh-CN （auto 时按 ja 兜底需用户选源语言更准）
    private static func myMemory(text: String, from: String, to: String) async throws -> String {
        let src = (from == "auto") ? "en" : from
        var c = URLComponents(string: "https://api.mymemory.translated.net/get")!
        c.queryItems = [
            .init(name: "q", value: String(text.prefix(500))),
            .init(name: "langpair", value: "\(src)|\(to)"),
        ]
        let data = try await get(c.url!)
        struct R: Decodable { struct D: Decodable { let translatedText: String }; let responseData: D }
        guard let r = try? JSONDecoder().decode(R.self, from: data),
              !r.responseData.translatedText.isEmpty else { throw TranslationError.badResponse }
        return r.responseData.translatedText
    }

    // OpenAI 兼容：POST {base}/chat/completions （DeepSeek/OpenAI/通义兼容模式等）
    private static func llm(text: String, from: String, to: String,
                            base: String, model: String, key: String) async throws -> String {
        let k = key.trimmingCharacters(in: .whitespaces)
        guard !k.isEmpty else { throw TranslationError.needKey }
        let b = base.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
        guard let url = URL(string: b + "/chat/completions") else { throw TranslationError.badResponse }
        let fromName = LanguageOption.by(code: from).name
        let toName = LanguageOption.by(code: to).name
        let body: [String: Any] = [
            "model": model.isEmpty ? "deepseek-chat" : model,
            "temperature": 0.2,
            "messages": [
                ["role": "system", "content": "你是专业翻译。把用户文本从\(fromName)翻译成\(toName)，只输出译文，不要解释、不要加引号，保留原文分段。"],
                ["role": "user", "content": text],
            ],
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Bearer \(k)", forHTTPHeaderField: "Authorization")
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        req.timeoutInterval = 60
        let (data, resp) = try await send(req)
        if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
            throw TranslationError.http(http.statusCode, String(data: data, encoding: .utf8) ?? "")
        }
        struct R: Decodable {
            struct C: Decodable { struct M: Decodable { let content: String }; let message: M }
            let choices: [C]
        }
        guard let r = try? JSONDecoder().decode(R.self, from: data),
              let out = r.choices.first?.message.content, !out.isEmpty
        else { throw TranslationError.badResponse }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func get(_ url: URL) async throws -> Data {
        var req = URLRequest(url: url)
        req.setValue("Mozilla/5.0", forHTTPHeaderField: "User-Agent")
        req.timeoutInterval = 30
        let (data, resp) = try await send(req)
        if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
            throw TranslationError.http(http.statusCode, String(data: data, encoding: .utf8) ?? "")
        }
        return data
    }
    private static func send(_ req: URLRequest) async throws -> (Data, URLResponse) {
        do { return try await URLSession.shared.data(for: req) }
        catch { throw TranslationError.network(error.localizedDescription) }
    }
}
