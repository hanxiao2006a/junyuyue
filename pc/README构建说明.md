# 君语悦 PC 版 v1.0.8 构建说明

云机是 Linux 无 Windows 真机，**构建靠 GitHub Actions windows runner**，
本机只做源码与自查。Windows 真机构建/运行未经验证，发布后请 Han 真机实测。

## 选型：Electron（不用 Tauri）

| | Electron（已选） | Tauri（未选） |
|---|---|---|
| Setup 体积 | 预计 90–130MB（Chromium+Node） | 约 5–15MB |
| 后端 | Node：HTTP API/MCP、文件、子进程现成 | Rust 重写后端 + Vosk FFI |
| 悬浮窗/全局快捷键/托盘 | 内置 API | 插件拼装 |
| OCR | Tesseract.js WASM 随包 | 同样要接 WASM 或原生 |
| 语音 | vosk 原生模块 + install-app-deps 重编译 | vosk Rust 绑定成熟度低 |
| 界面复用 | HTML/CSS/JS 与安卓/HTML 版同源逻辑 | 界面可复用，后端全重写 |
| Actions 构建风险 | 低：node + electron-builder + Inno | 高：Rust 工具链 + WebView2 + FFI |

结论：体积让步，换构建与功能落地确定性。语音模型不进 Setup
（首次下载，省约 215MB），把体积代价压到只剩 Electron 本体。

## 目录结构

```
pc/
├── package.json                  # 依赖 + electron-builder 配置
├── installer.iss                 # Inno Setup 脚本（选盘/快捷方式/自启/保留数据）
├── .github/workflows/build-pc.yml# Actions：装依赖→自查→打包→Inno→绿色zip→Release
├── src/
│   ├── main.js                   # 主进程：窗口/悬浮窗/截屏/快捷键/托盘/IPC
│   ├── preload.js                # 渲染进程桥（contextIsolation）
│   ├── store.js                  # 设置+历史收藏 JSON 存储
│   ├── translator.js             # 本地/线上翻译引擎链
│   ├── models.js                 # Vosk 模型下载/校验/导入/删除
│   ├── ocr.js                    # Tesseract.js 本地 OCR
│   ├── vosk-asr.js               # Vosk 原生识别会话
│   ├── api-server.js             # API+MCP（18765，Token，同安卓规格）
│   ├── shared-data.js            # 14语言/12色/12音效/13平台/快捷键/词典
│   └── renderer/                 # index/app/styles + overlay + capture
├── assets/icon.png / icon.ico    # 君语悦图标（蓝白麦克风）
├── docs/使用教程-PC版.txt        # 随包教程（也是安装向导许可页）
├── docs/更新说明-v1.0.8.md       # Release 说明
└── scripts/verify.js             # 构建前自查
```

## 怎么发布（父代理执行）

1. 把 `pc/` 整个目录放进 junyuyue 仓库根目录（保持 `pc/` 子目录名，
   workflow 的 working-directory 按 `pc` 写），并把
   `pc/.github/workflows/build-pc.yml` 同时放到仓库根 `.github/workflows/`
   （GitHub 只认仓库根的 workflow；`pc/.github` 里这份是随源码存档的副本）。
2. 推送后在 Actions 页手动运行「构建君语悦 PC 版」，勾选挂 Release
   （标签默认 `pc-v1.0.8`）；或推 `pc-v1.0.8` 标签自动构建+发布。
3. workflow 步骤：checkout → Node 20 → `npm install` → `node scripts/verify.js`
   → `electron-builder install-app-deps`（vosk 原生重编译）
   → `electron-builder --win dir --x64` → ISCC 编译 `installer.iss`
   → 绿色版 zip → 上传 Artifacts → `gh release` 挂 Setup+绿色版。
4. 产物：`Junyuyue-PC-Setup-v1.0.8.exe`（安装向导，默认形态）+
   `Junyuyue-PC-v1.0.8-green.zip`（绿色版，额外形态）。

## 本地自查（Linux 可跑）

```bash
cd pc && node scripts/verify.js
```

查 JS 语法、JSON、规格常量（12色/12音效/14语言/13平台）、
API 路由字符串、页面/按钮计数、workflow 与 Inno 脚本关键项。
不装依赖、不构建 Windows 包。

## 体积估算

- Electron 运行时 win-x64 约 180MB（解压后程序目录），
  electron-builder dir 产物预计 190–230MB（含 tesseract.js/vosk）。
- Setup.exe（LZMA2 ultra 压缩）预计 **90–130MB**。
- 绿色版 zip 预计 **100–140MB**。
- 语音模型不进安装包：英精准 125MB / 英轻量 40MB / 中 42MB / 日 48MB，
  首次下载到 `%APPDATA%\君语悦\asr-models`，全下约 255MB（预算 3GB 内）。
- OCR 语言数据首次下载每种约 2–15MB，缓存到 `%APPDATA%\君语悦\ocr-lang`。

## 已知风险（如实标注）

1. **Windows 真机未验证**：构建、安装、悬浮窗、截屏、麦克风、
   系统声音回环、Vosk 原生模块加载，都要 Han 真机实测后才算数。
2. vosk 的 ffi-napi 原生编译依赖 runner 的 VS 构建工具 + Python，
   `install-app-deps` 失败时 workflow 会红——那时语音功能要改
   vosk-browser WASM 路线，文本/OCR/API 不受影响（代码已做加载失败降级提示）。
3. 安装包未代码签名，SmartScreen 会提示「更多信息→仍要运行」。
4. Inno 向导用英文语言文件（保证 runner 能编译），App 本体全中文。
5. PC 无 ML Kit 离线翻译，本地文本翻译边界见教程/更新说明。
