'use strict';
/** 构建前自查：JS 语法、JSON、workflow YAML 关键项、Inno 脚本段落、
 *  页面/按钮计数、规格常量（12色/12音效/14语言/13平台/API路由）。
 *  本地 Linux 与 Actions windows runner 都能跑：node scripts/verify.js */
const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const root = path.join(__dirname, '..');
let failures = 0;
const ok = (cond, label) => {
  console.log(`${cond ? '✓' : '✗'} ${label}`);
  if (!cond) failures++;
};
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');

// 1. JS 语法
const jsFiles = [
  'src/main.js', 'src/preload.js', 'src/store.js', 'src/translator.js',
  'src/models.js', 'src/ocr.js', 'src/vosk-asr.js', 'src/api-server.js',
  'src/shared-data.js', 'src/renderer/app.js', 'src/renderer/overlay.js',
  'src/renderer/capture.js', 'scripts/verify.js',
];
for (const f of jsFiles) {
  try {
    execFileSync(process.execPath, ['--check', path.join(root, f)], { stdio: 'pipe' });
    ok(true, `JS 语法 ${f}`);
  } catch (e) {
    ok(false, `JS 语法 ${f}：${e.stderr}`);
  }
}

// 2. JSON
const pkg = JSON.parse(read('package.json'));
ok(pkg.version === '1.0.8', `package.json 版本 ${pkg.version}`);
ok(pkg.main === 'src/main.js', 'package.json main 入口');
ok(!!pkg.build && !!pkg.build.win, 'electron-builder win 配置存在');

// 3. 规格常量
const shared = require(path.join(root, 'src/shared-data.js'));
ok(shared.BUTTON_COLORS.length === 12, `按钮颜色 ${shared.BUTTON_COLORS.length} 种（应 12）`);
ok(shared.CLICK_SOUNDS.length === 12, `点击音效 ${shared.CLICK_SOUNDS.length} 种（应 12）`);
ok(shared.LANGUAGES.length === 14, `语言 ${shared.LANGUAGES.length} 种（应 14，含自动检测）`);
ok(shared.SHARE_PLATFORMS.length === 13, `分享平台 ${shared.SHARE_PLATFORMS.length} 个（应 13）`);
ok(shared.BUTTON_COLORS[0].hex === '#6558D3', '首色蓝紫 #6558D3 与安卓一致');

// 4. API/MCP 规格字符串
const apiSrc = read('src/api-server.js');
for (const s of ['18765', '/health', '/translate', '/ocr', '/asr/status', '/models',
  '/mcp', 'translate_text', 'ocr_image', 'list_models', '2025-03-26']) {
  ok(apiSrc.includes(s), `API 规格含 ${s}`);
}

// 5. 页面与按钮计数
const html = read('src/renderer/index.html');
const appJs = read('src/renderer/app.js');
const pages = (html.match(/class="page"/g) || []).length;
const htmlButtons = (html.match(/<button/g) || []).length;
const dynButtons = (appJs.match(/<button/g) || []).length;
ok(pages === 9, `页面 ${pages} 个（8 功能页 + 开发者文档隐藏页）`);
console.log(`  静态按钮 ${htmlButtons} 个，动态模板按钮 ${dynButtons} 处` +
  `（颜色12/音效12/分享13/历史每条4/首页8/导航8 运行时生成）`);

// 6. workflow YAML 关键项（无 YAML 解析器依赖，做结构自查）
const yml = read('.github/workflows/build-pc.yml');
ok(!yml.includes('\t'), 'workflow 无 Tab 缩进');
for (const s of ['windows-latest', 'electron-builder', 'ISCC', 'installer.iss',
  'Compress-Archive', 'upload-artifact', 'gh release']) {
  ok(yml.includes(s), `workflow 含 ${s}`);
}

// 7. Inno 脚本段落
const iss = read('installer.iss');
for (const s of ['[Setup]', '[Tasks]', '[Files]', '[Icons]', '[Registry]', '[Run]',
  'desktopicon', 'autostart', 'uninsdeletevalue', 'win-unpacked']) {
  ok(iss.includes(s), `installer.iss 含 ${s}`);
}

// 7.5 WASM 路线自查：不许再引入原生编译依赖
const pkgText = read('package.json');
ok(pkgText.includes('vosk-browser'), '依赖含 vosk-browser(WASM)');
ok(!/"vosk":/.test(pkgText) && !pkgText.includes('ffi-napi') && !pkgText.includes('ref-napi'),
  '无原生 vosk/ffi-napi/ref-napi 依赖');
ok(!yml.includes('install-app-deps'), 'workflow 无原生重编译步骤');
ok(html.includes('vosk-browser/dist/vosk.js'), '页面加载 vosk-browser WASM');
ok(appJs.includes('acceptWaveformFloat') && appJs.includes('voiceFinal'),
  '渲染进程 WASM 识别+整句回主进程');
ok(read('src/models.js').includes('ensureTarGz'), '模型 tar.gz 打包逻辑存在');

// 8. 图标与文档
for (const f of ['assets/icon.png', 'assets/icon.ico', 'docs/使用教程-PC版.txt',
  'docs/更新说明-v1.0.8.md', 'README构建说明.md']) {
  ok(fs.existsSync(path.join(root, f)), `文件存在 ${f}`);
}

console.log(failures ? `\n自查失败 ${failures} 项` : '\n自查全部通过');
process.exit(failures ? 1 : 0);
