'use strict';
/** 君语悦 PC 版主进程（Electron）。
 *  选型说明：Tauri 体积小（约 5–15MB）但要 Rust 重写后端 + Vosk FFI，
 *  Actions 构建链长、未经 Windows 真机验证风险高；Electron 体积大
 *  （Setup 预计 90–130MB）但 Node 生态稳：悬浮窗置顶、全局快捷键、
 *  托盘、HTTP API+MCP、Tesseract WASM、Vosk 原生模块都有现成路，
 *  界面与安卓/HTML 版同为 HTML/CSS/JS 逻辑，复用成本最低。故选 Electron。 */
const { app, BrowserWindow, ipcMain, globalShortcut, Tray, Menu,
  clipboard, shell, dialog, desktopCapturer, screen, nativeImage, session } = require('electron');
const path = require('path');
const fs = require('fs');
const { Store } = require('./store');
const { translateMode } = require('./translator');
const { ModelManager, langFor } = require('./models');
const { OcrEngine } = require('./ocr');
const { VoskAsr } = require('./vosk-asr');
const { ApiServer, PORT } = require('./api-server');
const shared = require('./shared-data');

let store, models, ocr, asr, api;
let mainWin = null, overlayWin = null, captureWin = null, tray = null;
let voiceActive = false, voiceLang = 'en';

const ICON = path.join(__dirname, '..', 'assets', 'icon.png');

function createMainWindow() {
  mainWin = new BrowserWindow({
    width: 1180, height: 820, minWidth: 860, minHeight: 600,
    title: '君语悦', icon: ICON, autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false,
    },
  });
  mainWin.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  mainWin.on('closed', () => { mainWin = null; });
}

function createOverlayWindow() {
  const display = screen.getPrimaryDisplay();
  const w = Math.min(900, display.workArea.width - 80);
  overlayWin = new BrowserWindow({
    width: w, height: 170,
    x: Math.round((display.workArea.width - w) / 2),
    y: display.workArea.height - 220,
    frame: false, transparent: true, alwaysOnTop: true,
    skipTaskbar: true, resizable: true, hasShadow: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false,
    },
  });
  overlayWin.setAlwaysOnTop(true, 'screen-saver');
  overlayWin.loadFile(path.join(__dirname, 'renderer', 'overlay.html'));
  overlayWin.on('closed', () => { overlayWin = null; });
  applyOverlaySettings();
  return overlayWin;
}

function applyOverlaySettings() {
  if (!overlayWin || overlayWin.isDestroyed()) return;
  const s = store.getSettings();
  overlayWin.setIgnoreMouseEvents(!!s.subtitleClickThrough, { forward: true });
  overlayWin.webContents.send('overlay:settings', {
    fontSize: s.subtitleFontSize, opacity: s.subtitleOpacity,
    showOriginal: s.subtitleShowOriginal, color: s.buttonColor,
  });
}

function showSubtitle(original, translated) {
  if (!overlayWin || overlayWin.isDestroyed()) createOverlayWindow();
  overlayWin.showInactive();
  const send = () => overlayWin.webContents.send('overlay:subtitle', { original, translated });
  if (overlayWin.webContents.isLoading()) overlayWin.webContents.once('did-finish-load', send);
  else send();
  applyOverlaySettings();
}

function toggleOverlay() {
  if (overlayWin && !overlayWin.isDestroyed() && overlayWin.isVisible()) overlayWin.hide();
  else showSubtitle('', '字幕悬浮窗已打开（可拖动，设置里调字号/透明度/穿透点击）');
  return !!(overlayWin && !overlayWin.isDestroyed() && overlayWin.isVisible());
}

async function captureScreenDataUrl() {
  const display = screen.getPrimaryDisplay();
  const scale = display.scaleFactor || 1;
  const sources = await desktopCapturer.getSources({
    types: ['screen'],
    thumbnailSize: {
      width: Math.round(display.size.width * scale),
      height: Math.round(display.size.height * scale),
    },
  });
  if (!sources.length) throw new Error('截屏失败：没拿到屏幕画面');
  const src = sources.find(s => String(s.display_id) === String(display.id)) || sources[0];
  return src.thumbnail.toDataURL();
}

async function ocrAndReport(dataUrl) {
  const s = store.getSettings();
  const buf = Buffer.from(String(dataUrl).split(',')[1] || '', 'base64');
  const text = await ocr.recognize(buf, s.ocrLangs, (pct, msg) => {
    if (mainWin) mainWin.webContents.send('ocr:progress', { pct, msg });
  });
  let translated = '';
  if (text) {
    const out = await translateMode(text, s.fromLang, s.toLang, s, null);
    translated = out.translated;
    store.addHistory({ original: text, translated, from: s.fromLang, to: s.toLang, source: 'OCR识别' });
  }
  if (mainWin) {
    mainWin.show(); mainWin.focus();
    mainWin.webContents.send('app:ocr-result', { text, translated });
  }
  if (text) showSubtitle(text, translated);
  return { text, translated };
}

async function startCaptureRegion() {
  if (captureWin && !captureWin.isDestroyed()) { captureWin.focus(); return; }
  const dataUrl = await captureScreenDataUrl();
  const display = screen.getPrimaryDisplay();
  captureWin = new BrowserWindow({
    x: display.bounds.x, y: display.bounds.y,
    width: display.bounds.width, height: display.bounds.height,
    frame: false, alwaysOnTop: true, skipTaskbar: true, resizable: false,
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false,
    },
  });
  captureWin.setAlwaysOnTop(true, 'screen-saver');
  captureWin.loadFile(path.join(__dirname, 'renderer', 'capture.html'));
  captureWin.webContents.once('did-finish-load', () => {
    captureWin.webContents.send('capture:image', dataUrl);
  });
  captureWin.on('closed', () => { captureWin = null; });
}

async function clipboardTranslate() {
  const text = clipboard.readText().trim();
  if (!text) { showSubtitle('', '剪贴板是空的：先复制一段外文，再按 Ctrl+Alt+T'); return; }
  const s = store.getSettings();
  try {
    const out = await translateMode(text, s.fromLang, s.toLang, s, null);
    store.addHistory({ original: text, translated: out.translated, from: s.fromLang, to: s.toLang, source: '剪贴板翻译' });
    showSubtitle(text, out.translated);
    if (mainWin) mainWin.webContents.send('app:clipboard-translate',
      { text, translated: out.translated, engineUsed: out.engineUsed });
  } catch (e) { showSubtitle(text, `翻译失败：${e.message}`); }
}

function registerShortcuts() {
  const reg = (accel, fn) => { try { globalShortcut.register(accel, fn); } catch { /* 被占用则跳过 */ } };
  reg('CommandOrControl+Alt+J', () => {
    if (!mainWin) createMainWindow();
    else if (mainWin.isVisible()) mainWin.hide();
    else { mainWin.show(); mainWin.focus(); }
  });
  reg('CommandOrControl+Alt+T', clipboardTranslate);
  reg('CommandOrControl+Alt+O', () => startCaptureRegion().catch(e => showSubtitle('', `截屏失败：${e.message}`)));
  reg('CommandOrControl+Alt+S', toggleOverlay);
  reg('CommandOrControl+Alt+V', () => {
    if (!mainWin) createMainWindow();
    if (mainWin) { mainWin.show(); mainWin.webContents.send('app:voice-toggle'); }
  });
}

function createTray() {
  try {
    const img = nativeImage.createFromPath(ICON).resize({ width: 16, height: 16 });
    tray = new Tray(img);
    tray.setToolTip('君语悦');
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: '打开君语悦', click: () => { if (!mainWin) createMainWindow(); mainWin.show(); mainWin.focus(); } },
      { label: '翻译剪贴板（Ctrl+Alt+T）', click: clipboardTranslate },
      { label: '截屏框选 OCR（Ctrl+Alt+O）', click: () => startCaptureRegion().catch(() => {}) },
      { label: '字幕悬浮窗开关（Ctrl+Alt+S）', click: toggleOverlay },
      { type: 'separator' },
      { label: '退出', click: () => app.quit() },
    ]));
    tray.on('double-click', () => { if (!mainWin) createMainWindow(); mainWin.show(); mainWin.focus(); });
  } catch { /* 托盘失败不挡主功能 */ }
}

function registerIpc() {
  ipcMain.handle('settings:get', () => store.getSettings());
  ipcMain.handle('settings:update', (_e, patch) => {
    const s = store.updateSettings(patch);
    applyOverlaySettings();
    return s;
  });
  ipcMain.handle('data:shared', () => ({
    languages: shared.LANGUAGES, colors: shared.BUTTON_COLORS,
    sounds: shared.CLICK_SOUNDS, sharePlatforms: shared.SHARE_PLATFORMS,
    shortcuts: shared.SHORTCUTS,
  }));
  ipcMain.handle('translate', async (_e, { text, from, to, mode }) => {
    const out = await translateMode(text, from, to, store.getSettings(), mode || null);
    store.addHistory({ original: text, translated: out.translated, from, to, source: '文本翻译' });
    return out;
  });
  ipcMain.handle('ocr:image', async (_e, dataUrl) => {
    const s = store.getSettings();
    const buf = Buffer.from(String(dataUrl).split(',')[1] || '', 'base64');
    const text = await ocr.recognize(buf, s.ocrLangs, (pct, msg) => {
      if (mainWin) mainWin.webContents.send('ocr:progress', { pct, msg });
    });
    return { text };
  });
  ipcMain.handle('ocr:pick-file', async () => {
    const r = await dialog.showOpenDialog(mainWin, {
      title: '选一张图片做 OCR', properties: ['openFile'],
      filters: [{ name: '图片', extensions: ['png', 'jpg', 'jpeg', 'bmp', 'webp', 'gif'] }],
    });
    if (r.canceled || !r.filePaths.length) return null;
    const buf = fs.readFileSync(r.filePaths[0]);
    const ext = path.extname(r.filePaths[0]).slice(1).toLowerCase().replace('jpg', 'jpeg');
    return `data:image/${ext};base64,${buf.toString('base64')}`;
  });
  ipcMain.handle('ocr:screenshot-region', async () => { await startCaptureRegion(); return true; });
  ipcMain.handle('ocr:screenshot-full', async () => ocrAndReport(await captureScreenDataUrl()));
  ipcMain.on('capture:selected', async (_e, dataUrl) => {
    if (captureWin && !captureWin.isDestroyed()) captureWin.close();
    if (dataUrl) {
      try { await ocrAndReport(dataUrl); }
      catch (err) { showSubtitle('', `OCR 失败：${err.message}`); }
    }
  });
  ipcMain.on('capture:cancel', () => {
    if (captureWin && !captureWin.isDestroyed()) captureWin.close();
  });
  ipcMain.handle('history:list', () => store.listHistory());
  ipcMain.handle('history:add', (_e, item) => store.addHistory(item));
  ipcMain.handle('history:toggle-favorite', (_e, id) => store.toggleFavorite(id));
  ipcMain.handle('history:remove', (_e, id) => { store.removeHistory(id); return true; });
  ipcMain.handle('history:clear', (_e, onlyNonFavorite) => { store.clearHistory(!!onlyNonFavorite); return true; });
  ipcMain.handle('history:export-anki', async () => {
    const rows = store.listHistory().filter(h => h.favorite);
    const list = rows.length ? rows : store.listHistory();
    if (!list.length) throw new Error('还没有历史记录可导出');
    const esc = v => `"${String(v || '').replace(/"/g, '""').replace(/\r?\n/g, ' ')}"`;
    const csv = '﻿' + list.map(h =>
      [esc(h.original), esc(h.translated), esc(''), esc(h.source), esc(h.time)].join(',')).join('\r\n');
    const r = await dialog.showSaveDialog(mainWin, {
      title: '导出 Anki CSV（原文/译文/注音/来源/时间）',
      defaultPath: 'junyuyue-anki.csv',
      filters: [{ name: 'CSV', extensions: ['csv'] }],
    });
    if (r.canceled || !r.filePath) return null;
    fs.writeFileSync(r.filePath, csv, 'utf8');
    return { path: r.filePath, count: list.length, favoritesOnly: rows.length > 0 };
  });
  ipcMain.handle('file:export-text', async (_e, { name, content }) => {
    const r = await dialog.showSaveDialog(mainWin, {
      title: '导出文件', defaultPath: name || 'junyuyue.txt',
      filters: [{ name: '文本', extensions: ['txt', 'md', 'csv'] }],
    });
    if (r.canceled || !r.filePath) return null;
    fs.writeFileSync(r.filePath, String(content || ''), 'utf8');
    return r.filePath;
  });
  ipcMain.handle('models:status', () => ({
    status: models.status(), list: models.list(),
    voskAvailable: asr.available(), voskError: asr.loadError,
  }));
  ipcMain.handle('models:download', async (_e, specId) => {
    const msg = await models.download(specId, (pct, text) => {
      if (mainWin) mainWin.webContents.send('models:progress', { pct, text });
    });
    return msg;
  });
  ipcMain.handle('models:import', async () => {
    const r = await dialog.showOpenDialog(mainWin, {
      title: '导入 Vosk 模型 zip（从 alphacephei.com/vosk/models 下载）',
      properties: ['openFile'], filters: [{ name: 'zip', extensions: ['zip'] }],
    });
    if (r.canceled || !r.filePaths.length) return null;
    return models.importZip(r.filePaths[0]);
  });
  ipcMain.handle('models:delete-all', () => { asr.stop(); voiceActive = false; return models.deleteAll(); });
  ipcMain.handle('models:test', (_e, lang) => asr.test(langFor(lang) || 'en'));
  ipcMain.handle('voice:start', (_e, fromLang) => {
    const lang = langFor(fromLang);
    if (!lang) throw new Error('这个语言暂无离线语音模型（只有英语/中文/日文），请先在文本页选好语言');
    const dir = asr.start(lang);
    voiceActive = true; voiceLang = lang;
    showSubtitle('', `语音字幕已开始（${lang} 离线识别），对着麦克风说话…`);
    return { lang, dir };
  });
  ipcMain.handle('voice:stop', () => { asr.stop(); voiceActive = false; return true; });
  ipcMain.on('voice:feed', async (_e, arrayBuffer) => {
    if (!voiceActive) return;
    try {
      const buf = Buffer.from(arrayBuffer);
      const r = asr.feed(buf);
      if (r.partial && mainWin) mainWin.webContents.send('voice:result', { partial: r.partial });
      if (r.final) {
        const s = store.getSettings();
        let translated = '';
        try {
          translated = (await translateMode(r.final, voiceLang, s.toLang, s, null)).translated;
        } catch (err) { translated = `（翻译失败：${err.message}）`; }
        store.addHistory({ original: r.final, translated, from: voiceLang, to: s.toLang, source: '语音字幕' });
        showSubtitle(r.final, translated);
        if (mainWin) mainWin.webContents.send('voice:result', { final: r.final, translated });
      }
    } catch (err) {
      if (mainWin) mainWin.webContents.send('voice:result', { error: err.message });
    }
  });
  ipcMain.handle('overlay:toggle', () => toggleOverlay());
  ipcMain.handle('overlay:show', (_e, { original, translated }) => { showSubtitle(original, translated); return true; });
  ipcMain.handle('overlay:apply-settings', () => { applyOverlaySettings(); return true; });
  ipcMain.handle('api:status', () => ({
    running: api.running, port: PORT, baseUrl: api.baseUrl(),
    enabled: store.getSettings().apiEnabled, token: store.getSettings().apiToken,
  }));
  ipcMain.handle('api:set-enabled', async (_e, on) => {
    if (on) {
      const url = await api.start(); // 失败抛错，开关状态不假报
      store.updateSettings({ apiEnabled: true });
      return { running: true, baseUrl: url };
    }
    await api.stop();
    store.updateSettings({ apiEnabled: false });
    return { running: false, baseUrl: api.baseUrl() };
  });
  ipcMain.handle('api:reset-token', () => store.resetApiToken());
  ipcMain.handle('clipboard:copy', (_e, text) => { clipboard.writeText(String(text || '')); return true; });
  ipcMain.handle('clipboard:read', () => clipboard.readText());
  ipcMain.handle('shell:open-external', (_e, url) => {
    if (!/^https?:\/\//.test(String(url))) throw new Error('只打开 http/https 链接');
    return shell.openExternal(String(url));
  });
  ipcMain.handle('app:set-autostart', (_e, on) => {
    app.setLoginItemSettings({ openAtLogin: !!on, path: process.execPath });
    store.updateSettings({ autostart: !!on });
    return !!on;
  });
  ipcMain.handle('app:info', () => ({
    version: app.getVersion(), platform: process.platform,
    userData: app.getPath('userData'), electron: process.versions.electron,
  }));
}

const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (!mainWin) createMainWindow();
    if (mainWin) { if (mainWin.isMinimized()) mainWin.restore(); mainWin.show(); mainWin.focus(); }
  });
  app.whenReady().then(async () => {
    const userData = app.getPath('userData');
    store = new Store(userData);
    models = new ModelManager(userData);
    ocr = new OcrEngine(userData);
    asr = new VoskAsr(models);
    api = new ApiServer({
      store, models,
      translate: (text, from, to, engine) => translateMode(text, from, to, store.getSettings(), engine),
      ocr: async base64 => {
        const clean = String(base64).replace(/^data:image\/\w+;base64,/, '');
        return ocr.recognize(Buffer.from(clean, 'base64'), store.getSettings().ocrLangs, null);
      },
    });
    // 系统声音回环（Windows）：渲染进程 getDisplayMedia 时给主屏+回环音频
    try {
      session.defaultSession.setDisplayMediaRequestHandler((request, callback) => {
        desktopCapturer.getSources({ types: ['screen'] }).then(sources => {
          callback({ video: sources[0], audio: 'loopback' });
        }).catch(() => callback({}));
      });
    } catch { /* 老版本 Electron 无此 API 时系统声音不可用，麦克风不受影响 */ }
    registerIpc();
    createMainWindow();
    createTray();
    registerShortcuts();
    if (store.getSettings().apiEnabled) {
      api.start().catch(() => store.updateSettings({ apiEnabled: false }));
    }
    app.on('activate', () => { if (!mainWin) createMainWindow(); });
  });
  app.on('window-all-closed', () => { /* 有托盘时不退出，托盘菜单可退出 */ });
  app.on('before-quit', async () => {
    globalShortcut.unregisterAll();
    try { asr && asr.stop(); } catch { /* 忽略 */ }
    try { ocr && await ocr.terminate(); } catch { /* 忽略 */ }
    try { api && await api.stop(); } catch { /* 忽略 */ }
  });
}
