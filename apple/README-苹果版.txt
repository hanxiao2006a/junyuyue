君语悦 苹果版（SwiftUI 源码）说明
================================

定位：逆向 LunaTranslator 移动版功能，在 iOS 沙盒内能实现的部分。
中文界面，等分对称按钮。联系作者 QQ：710013903（设置页点按复制，三击打开开发者文档）。

已写源码功能
------------
1. 文本翻译多引擎：
   - Google 免费 gtx（translate.googleapis.com，免 Key，可能限流/变更）
   - MyMemory 免费（免 Key，有日限额，单次约 500 字符）
   - 大模型：OpenAI 兼容接口，设置里用户自填 Key / Base URL / Model
     （如 DeepSeek：Base https://api.deepseek.com/v1，Model deepseek-chat）
2. Vision OCR：拍照 / 相册选图，系统 Vision 框架离线识别（简繁中/英/日/韩），识别后可改再翻译。
3. 语音识别实时字幕翻译：SFSpeechRecognizer + 麦克风，整句自动翻译成字幕；约 1 分钟断连自动重启。
4. TTS 朗读：AVSpeechSynthesizer，译文朗读、可自动朗读、语速可调。
5. 历史收藏：本地保存（上限 500 条），左滑收藏/删除/朗读。
6. Anki TSV 导出：正面/背面/标签三列，系统分享面板导出；Anki 导入时分隔符选制表符。
7. 设置：默认引擎、大模型 Key/Base/Model、语速、自动朗读；帮助、联系作者、开发者文档（三击）。

如实说明：iOS 做不到的（沙盒限制，不是没写）
------------------------------------------
- 不能 HOOK / 注入其他 App 抓取游戏/软件内文本（LunaTranslator 桌面版核心玩法，iOS 无此权限）。
- 不能系统级悬浮窗覆盖其他 App 显示译文/字幕。
- 不能后台常驻监听其他 App 声音/画面。

替代办法
--------
1. 分享扩展（Share Extension，待加 target）：在其他 App 里选中文本→分享→君语悦翻译。
   本版未加该 target（需在 Xcode 里新建 Share Extension 并配 App Group），源码结构已预留翻译引擎复用。
2. 截图 OCR：在其他 App 截图存相册→君语悦「拍照OCR」相册选图识别翻译。
3. 语音字幕：本 App 字幕页听音翻译；iPad 可与视频 App 分屏并排看；iPhone 可画中画视频+本页字幕。
4. 剪贴板：复制文本→翻译页点「粘贴」一键翻译。

文件清单
--------
Junyuyue/JunyuyueApp.swift      App 入口
Junyuyue/ContentView.swift      五页界面：翻译/拍照OCR/语音字幕/历史收藏/设置帮助
Junyuyue/TranslationEngine.swift 三引擎
Junyuyue/SpeechManager.swift    语音识别字幕 + TTS
Junyuyue/OCRManager.swift       Vision OCR
Junyuyue/Models.swift           模型/语言/历史收藏/Anki TSV/设置存储
Junyuyue/Info.plist             相机/相册/麦克风/语音识别中文权限说明
project.yml                     XcodeGen 工程定义（Mac 上 xcodegen generate）
.github/workflows/ios-build.yml macos 未签名构建 CI

构建与安装（如实）
------------------
- 本地为 Linux，无 Xcode，未编译验证，不要当已编译成品。
- CI（macos-14）只做未签名编译验证，产物 Junyuyue-unsigned-app.zip 不能直接装 iPhone。
- 真机安装需：Mac + Xcode 用自己的 Apple ID 签名（免费签名 7 天），或付费开发者账号 TestFlight/上架。
- API Key 当前存 UserDefaults（仅本机）；正式上架建议改 Keychain。
- 缺 App 图标素材（Assets.xcassets 未建），上架前补。
