import SwiftUI
import PhotosUI
import UIKit

// MARK: - 主界面：翻译 / 拍照OCR / 语音字幕 / 历史收藏 / 设置（含帮助、联系作者、开发者文档）
// 按钮等分对称：同行按钮 .frame(maxWidth:.infinity) 等宽等高，不能等分时整行拉长
struct ContentView: View {
    var body: some View {
        TabView {
            TranslateView().tabItem { Label("翻译", systemImage: "character.book.closed") }
            OCRView().tabItem { Label("拍照OCR", systemImage: "camera.viewfinder") }
            SubtitleView().tabItem { Label("语音字幕", systemImage: "captions.bubble") }
            HistoryView().tabItem { Label("历史收藏", systemImage: "star") }
            SettingsView().tabItem { Label("设置", systemImage: "gearshape") }
        }
    }
}

// 等分对称按钮
struct EqualButton: View {
    let title: String
    var systemImage: String? = nil
    var prominent = false
    let action: () -> Void
    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let systemImage { Image(systemName: systemImage) }
                Text(title).lineLimit(1).minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity, minHeight: 48)
        }
        .buttonStyle(.bordered)
        .tint(prominent ? .accentColor : .secondary)
        .controlSize(.large)
    }
}

struct LanguageBar: View {
    @EnvironmentObject var store: AppStore
    var body: some View {
        HStack(spacing: 8) {
            Picker("源语言", selection: $store.fromCode) {
                ForEach(LanguageOption.all) { Text($0.name).tag($0.code) }
            }.frame(maxWidth: .infinity)
            Button {
                if store.fromCode != "auto" { swap(&store.fromCode, &store.toCode) }
            } label: { Image(systemName: "arrow.left.arrow.right") }
                .frame(width: 44, height: 44)
            Picker("目标语言", selection: $store.toCode) {
                ForEach(LanguageOption.all.filter { $0.code != "auto" }) { Text($0.name).tag($0.code) }
            }.frame(maxWidth: .infinity)
        }
        Picker("翻译引擎", selection: $store.engineRaw) {
            ForEach(TranslationEngineKind.allCases) { Text($0.rawValue).tag($0.rawValue) }
        }.pickerStyle(.segmented)
    }
}

// 共用翻译动作
@MainActor
func runTranslate(store: AppStore, speech: SpeechManager, text: String) async -> String {
    do {
        let out = try await TranslationEngine.translate(
            text: text, from: store.fromCode, to: store.toCode, kind: store.engine,
            llmBase: store.llmBase, llmModel: store.llmModel, llmKey: store.llmKey)
        store.add(source: text, result: out)
        if store.autoSpeak { speech.speak(out, langCode: store.toCode, rate: store.ttsRate) }
        return out
    } catch {
        return "翻译失败：\(error.localizedDescription)"
    }
}

// MARK: - 文本翻译
struct TranslateView: View {
    @EnvironmentObject var store: AppStore
    @EnvironmentObject var speech: SpeechManager
    @State private var input = ""
    @State private var output = ""
    @State private var busy = false
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    LanguageBar()
                    TextEditor(text: $input)
                        .frame(minHeight: 140)
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(.quaternary))
                        .overlay(alignment: .topLeading) {
                            if input.isEmpty {
                                Text("输入或粘贴要翻译的文本…").foregroundStyle(.secondary).padding(8)
                            }
                        }
                    HStack(spacing: 8) {
                        EqualButton(title: "粘贴", systemImage: "doc.on.clipboard") {
                            input = UIPasteboard.general.string ?? ""
                        }
                        EqualButton(title: "清空", systemImage: "trash") { input = ""; output = "" }
                        EqualButton(title: busy ? "翻译中…" : "翻译", systemImage: "globe", prominent: true) {
                            Task { busy = true; output = await runTranslate(store: store, speech: speech, text: input); busy = false }
                        }
                    }
                    Text(output.isEmpty ? "译文将显示在这里" : output)
                        .frame(maxWidth: .infinity, minHeight: 120, alignment: .topLeading)
                        .padding(10)
                        .background(.quaternary.opacity(0.4), in: RoundedRectangle(cornerRadius: 10))
                        .textSelection(.enabled)
                    HStack(spacing: 8) {
                        EqualButton(title: "朗读译文", systemImage: "speaker.wave.2") {
                            speech.speak(output, langCode: store.toCode, rate: store.ttsRate)
                        }
                        EqualButton(title: "复制译文", systemImage: "doc.on.doc") {
                            UIPasteboard.general.string = output
                        }
                        EqualButton(title: "收藏", systemImage: "star") {
                            if let first = store.history.first { store.toggleFavorite(first) }
                        }
                    }
                }.padding()
            }
            .navigationTitle("君语悦 · 翻译")
        }
    }
}

// MARK: - 拍照 / 相册 OCR
struct OCRView: View {
    @EnvironmentObject var store: AppStore
    @EnvironmentObject var speech: SpeechManager
    @State private var photoItem: PhotosPickerItem?
    @State private var image: UIImage?
    @State private var text = ""
    @State private var output = ""
    @State private var busy = false
    @State private var showCamera = false
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    LanguageBar()
                    if let image {
                        Image(uiImage: image).resizable().scaledToFit()
                            .frame(maxHeight: 260).clipShape(RoundedRectangle(cornerRadius: 10))
                    }
                    HStack(spacing: 8) {
                        EqualButton(title: "拍照", systemImage: "camera", prominent: true) { showCamera = true }
                        PhotosPicker(selection: $photoItem, matching: .images) {
                            Label("相册选图", systemImage: "photo")
                                .frame(maxWidth: .infinity, minHeight: 48)
                        }.buttonStyle(.bordered).controlSize(.large)
                    }
                    TextEditor(text: $text).frame(minHeight: 110)
                        .overlay(RoundedRectangle(cornerRadius: 10).stroke(.quaternary))
                        .overlay(alignment: .topLeading) {
                            if text.isEmpty { Text("识别出的文字（可修改后翻译）").foregroundStyle(.secondary).padding(8) }
                        }
                    EqualButton(title: busy ? "处理中…" : "翻译识别文字", systemImage: "globe", prominent: true) {
                        Task { busy = true; output = await runTranslate(store: store, speech: speech, text: text); busy = false }
                    }
                    Text(output).frame(maxWidth: .infinity, alignment: .topLeading)
                        .textSelection(.enabled)
                    HStack(spacing: 8) {
                        EqualButton(title: "朗读译文", systemImage: "speaker.wave.2") {
                            speech.speak(output, langCode: store.toCode, rate: store.ttsRate)
                        }
                        EqualButton(title: "复制译文", systemImage: "doc.on.doc") {
                            UIPasteboard.general.string = output
                        }
                    }
                }.padding()
            }
            .navigationTitle("拍照 OCR 翻译")
            .sheet(isPresented: $showCamera) {
                CameraPicker { img in image = img; recognize(img) }
            }
            .onChange(of: photoItem) { _, item in
                Task {
                    if let data = try? await item?.loadTransferable(type: Data.self),
                       let img = UIImage(data: data) {
                        image = img; recognize(img)
                    }
                }
            }
        }
    }
    private func recognize(_ img: UIImage) {
        Task {
            busy = true
            do {
                text = try await OCRManager.recognize(image: img)
                if text.isEmpty { text = "未识别到文字，换一张更清晰的图试试" }
            } catch { text = "OCR 失败：\(error.localizedDescription)" }
            busy = false
        }
    }
}

struct CameraPicker: UIViewControllerRepresentable {
    var onImage: (UIImage) -> Void
    @Environment(\.dismiss) var dismiss
    func makeUIViewController(context: Context) -> UIImagePickerController {
        let p = UIImagePickerController()
        p.sourceType = UIImagePickerController.isSourceTypeAvailable(.camera) ? .camera : .photoLibrary
        p.delegate = context.coordinator
        return p
    }
    func updateUIViewController(_ vc: UIImagePickerController, context: Context) {}
    func makeCoordinator() -> Coordinator { Coordinator(self) }
    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let parent: CameraPicker
        init(_ p: CameraPicker) { parent = p }
        func imagePickerController(_ picker: UIImagePickerController,
                                   didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            if let img = info[.originalImage] as? UIImage { parent.onImage(img) }
            parent.dismiss()
        }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { parent.dismiss() }
    }
}

// MARK: - 语音识别实时字幕翻译
struct SubtitleView: View {
    @EnvironmentObject var store: AppStore
    @EnvironmentObject var speech: SpeechManager
    @State private var subtitle = ""
    private let speechLangs: [(String, String)] = [
        ("日语", "ja-JP"), ("英语", "en-US"), ("简体中文", "zh-CN"),
        ("韩语", "ko-KR"), ("法语", "fr-FR"), ("德语", "de-DE"),
    ]
    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                LanguageBar()
                Picker("识别语言", selection: $store.speechLang) {
                    ForEach(speechLangs, id: \.1) { Text($0.0).tag($0.1) }
                }.pickerStyle(.segmented)
                ScrollView {
                    VStack(alignment: .leading, spacing: 10) {
                        Text(speech.transcript.isEmpty ? "点「开始字幕」后说话，原文实时显示在这里" : speech.transcript)
                            .font(.title3).frame(maxWidth: .infinity, alignment: .leading)
                        Divider()
                        Text(subtitle.isEmpty ? "译文字幕将显示在这里" : subtitle)
                            .font(.title2.bold()).frame(maxWidth: .infinity, alignment: .leading)
                            .textSelection(.enabled)
                    }.padding()
                }
                .background(.black.opacity(0.85), in: RoundedRectangle(cornerRadius: 12))
                .foregroundStyle(.white)
                if !speech.errorText.isEmpty {
                    Text(speech.errorText).font(.footnote).foregroundStyle(.orange)
                }
                HStack(spacing: 8) {
                    EqualButton(title: speech.isListening ? "停止字幕" : "开始字幕",
                                systemImage: speech.isListening ? "stop.circle" : "mic.circle",
                                prominent: true) {
                        if speech.isListening { speech.stopListening() }
                        else {
                            speech.onFinalSentence = { sentence in
                                Task { subtitle = await runTranslate(store: store, speech: speech, text: sentence) }
                            }
                            speech.startListening(localeID: store.speechLang)
                        }
                    }
                    EqualButton(title: "翻译当前句", systemImage: "globe") {
                        Task { subtitle = await runTranslate(store: store, speech: speech, text: speech.transcript) }
                    }
                    EqualButton(title: "朗读译文", systemImage: "speaker.wave.2") {
                        speech.speak(subtitle, langCode: store.toCode, rate: store.ttsRate)
                    }
                }
                Text("说明：iOS 不能在其他 App 上方悬浮字幕，请在本页看字幕；看视频时可用分屏/画中画旁置本 App（iPad 分屏最佳）。")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .padding()
            .navigationTitle("语音实时字幕")
            .onDisappear { speech.stopListening() }
        }
    }
}

// MARK: - 历史 / 收藏 / Anki 导出
struct HistoryView: View {
    @EnvironmentObject var store: AppStore
    @EnvironmentObject var speech: SpeechManager
    @State private var favOnly = false
    @State private var exportURL: IdentifiableURL?
    var items: [HistoryItem] { favOnly ? store.favorites : store.history }
    var body: some View {
        NavigationStack {
            VStack(spacing: 8) {
                Picker("", selection: $favOnly) {
                    Text("全部历史").tag(false); Text("仅收藏").tag(true)
                }.pickerStyle(.segmented).padding(.horizontal)
                HStack(spacing: 8) {
                    EqualButton(title: "导出Anki TSV", systemImage: "square.and.arrow.up") { export() }
                    EqualButton(title: "清空历史", systemImage: "trash") { store.clearHistory() }
                }.padding(.horizontal)
                List(items) { item in
                    VStack(alignment: .leading, spacing: 4) {
                        Text(item.source).font(.body)
                        Text(item.result).foregroundStyle(.secondary)
                        Text("\(item.fromCode)→\(item.toCode) · \(item.engine) · \(item.date.formatted())")
                            .font(.caption).foregroundStyle(.tertiary)
                    }
                    .swipeActions {
                        Button(item.isFavorite ? "取消收藏" : "收藏") { store.toggleFavorite(item) }
                            .tint(.orange)
                        Button("删除", role: .destructive) { store.delete(item) }
                        Button("朗读") { speech.speak(item.result, langCode: item.toCode, rate: store.ttsRate) }
                    }
                }
                .overlay { if items.isEmpty { Text("暂无记录，先去翻译一句吧").foregroundStyle(.secondary) } }
            }
            .navigationTitle("历史收藏")
            .sheet(item: $exportURL) { item in ShareSheet(items: [item.url]) }
        }
    }
    private func export() {
        let tsv = store.ankiTSV(favoritesOnly: favOnly)
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("君语悦-Anki导入.tsv")
        try? tsv.write(to: url, atomically: true, encoding: .utf8)
        exportURL = IdentifiableURL(url: url)
    }
}

struct IdentifiableURL: Identifiable { let url: URL; var id: String { url.absoluteString } }

struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ vc: UIActivityViewController, context: Context) {}
}

// MARK: - 设置 / 帮助 / 联系作者 / 开发者文档
struct SettingsView: View {
    @EnvironmentObject var store: AppStore
    @State private var tapCount = 0
    @State private var showDevDoc = false
    @State private var copied = false
    var body: some View {
        NavigationStack {
            Form {
                Section("翻译引擎") {
                    Picker("默认引擎", selection: $store.engineRaw) {
                        ForEach(TranslationEngineKind.allCases) { Text($0.rawValue).tag($0.rawValue) }
                    }
                    Text(store.engine.desc).font(.footnote).foregroundStyle(.secondary)
                }
                Section("大模型（OpenAI 兼容）") {
                    TextField("Base URL，如 https://api.deepseek.com/v1", text: $store.llmBase)
                        .autocapitalization(.none).autocorrectionDisabled()
                    TextField("Model，如 deepseek-chat / gpt-4o-mini", text: $store.llmModel)
                        .autocapitalization(.none).autocorrectionDisabled()
                    SecureField("API Key（只存本机）", text: $store.llmKey)
                    Text("Key 只保存在本机并直连你填的服务商，不经过作者服务器。正式上架版建议改存 Keychain。")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                Section("朗读") {
                    Toggle("翻译后自动朗读", isOn: $store.autoSpeak)
                    HStack { Text("语速"); Slider(value: $store.ttsRate, in: 0.2...0.8) }
                }
                Section("帮助") {
                    Text("1. 文本翻译：选语言与引擎，输入后点翻译。\n2. 拍照OCR：拍照或相册选图，识别后可改再翻译（截图翻译同理：先截图存相册再选图）。\n3. 语音字幕：选识别语言，点开始字幕说话，整句自动翻译。\n4. 历史收藏：左滑收藏/删除/朗读，可导出 Anki TSV（Anki 里文件→导入，字段分隔符选制表符）。\n5. 大模型：设置里填 Key/Base/Model 后引擎切到「大模型」。\n6. iOS 限制：不能注入其他 App、不能悬浮窗，见 README 说明与替代办法。")
                        .font(.footnote)
                }
                Section("关于") {
                    // 联系作者：单击复制 QQ；三击打开开发者文档
                    Button {
                        tapCount += 1
                        if tapCount >= 3 { tapCount = 0; showDevDoc = true }
                        else {
                            UIPasteboard.general.string = "710013903"
                            copied = true
                            DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { copied = false }
                        }
                    } label: {
                        HStack {
                            Text("联系作者 QQ：710013903")
                            Spacer()
                            Text(copied ? "已复制" : "点按复制").foregroundStyle(.secondary)
                        }
                    }
                    Text("君语悦 苹果版 v1.0.0 源码（未签名构建，需自签/上架）")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("设置")
            .sheet(isPresented: $showDevDoc) { DeveloperDocView() }
        }
    }
}

struct DeveloperDocView: View {
    @Environment(\.dismiss) var dismiss
    var body: some View {
        NavigationStack {
            ScrollView {
                Text("""
                开发者文档（君语悦 苹果版）
                打开方式：设置页三击「联系作者」。

                开发进度
                v1.0.0 源码首版：文本翻译三引擎（Google免费gtx / MyMemory免费 / OpenAI兼容大模型）、
                Vision OCR 拍照+相册、语音识别实时字幕翻译、TTS 朗读、历史收藏、Anki TSV 导出、
                设置（大模型 Key/Base/Model、语速、自动朗读）、帮助、联系作者 QQ 710013903。
                等分对称按钮、中文界面。

                平台限制（如实）
                iOS 沙盒：不能 HOOK 注入其他 App 抓文本，不能系统级悬浮窗覆盖其他 App。
                替代：分享扩展（待加 target）、截图存相册后 OCR、语音字幕页 + iPad 分屏。

                待办
                分享扩展 target、Keychain 存 Key、App 图标与上架素材、真机签名测试。
                本地无 Xcode，未编译验证；CI 为 macos 未签名构建。
                """)
                .frame(maxWidth: .infinity, alignment: .leading).padding()
            }
            .navigationTitle("开发者文档")
            .toolbar { Button("关闭") { dismiss() } }
        }
    }
}
