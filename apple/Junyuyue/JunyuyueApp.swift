import SwiftUI

// 君语悦 苹果版 —— 逆向 LunaTranslator 移动版（iOS 沙盒内可实现部分）
// 不能 HOOK 注入其他 App、不能系统级悬浮窗，替代方案见 README-苹果版.txt
@main
struct JunyuyueApp: App {
    @StateObject private var store = AppStore()
    @StateObject private var speech = SpeechManager()
    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(store)
                .environmentObject(speech)
        }
    }
}
