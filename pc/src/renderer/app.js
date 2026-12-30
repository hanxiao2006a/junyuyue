'use strict';
/* 君语悦 PC 版渲染进程：8 页 + 开发者文档隐藏页 + 分享弹窗。
   按钮等分对称（grid 等分，最后一行拉满）；每个按钮都有真实功能。 */
const api = window.junyuyue;
const $ = sel => document.querySelector(sel);
const $$ = sel => [...document.querySelectorAll(sel)];
const PAGES = [
  ['home', '首页'], ['text', '文本翻译'], ['ocr', 'OCR识别'], ['voice', '语音字幕'],
  ['history', '历史收藏'], ['settings', '设置'], ['api', 'API与MCP'], ['help', '帮助'],
];
let settings = null, shared = null, currentPage = 'home';
let lastTranslation = { original: '', translated: '' };
let voiceOn = false, audioCtx = null, mediaStream = null, scriptNode = null, sourceNode = null;
let voskModel = null, voskRecognizer = null, voskModelUrl = null;

function toast(msg, ms = 3200) {
  const t = $('#toast');
  t.textContent = msg; t.hidden = false;
  clearTimeout(t._timer);
  t._timer = setTimeout(() => { t.hidden = true; }, ms);
}

/* ---------- 12 点击音效（WebAudio 合成，无音频文件） ---------- */
let actx = null;
function playSound(name) {
  if (!settings || !settings.soundOn) return;
  try {
    actx = actx || new (window.AudioContext || window.webkitAudioContext)();
    const t0 = actx.currentTime;
    const tone = (freq, dur, type = 'sine', gain = 0.18, delay = 0, slideTo = null) => {
      const o = actx.createOscillator(), g = actx.createGain();
      o.type = type; o.frequency.setValueAtTime(freq, t0 + delay);
      if (slideTo) o.frequency.exponentialRampToValueAtTime(slideTo, t0 + delay + dur);
      g.gain.setValueAtTime(gain, t0 + delay);
      g.gain.exponentialRampToValueAtTime(0.001, t0 + delay + dur);
      o.connect(g).connect(actx.destination);
      o.start(t0 + delay); o.stop(t0 + delay + dur + 0.02);
    };
    const noise = (dur, gain = 0.12, delay = 0) => {
      const buf = actx.createBuffer(1, actx.sampleRate * dur, actx.sampleRate);
      const d = buf.getChannelData(0);
      for (let i = 0; i < d.length; i++) d[i] = (Math.random() * 2 - 1) * (1 - i / d.length);
      const src = actx.createBufferSource(); src.buffer = buf;
      const g = actx.createGain(); g.gain.value = gain;
      src.connect(g).connect(actx.destination); src.start(t0 + delay);
    };
    switch (name) {
      case '清脆': tone(1568, 0.12); break;
      case '金币': tone(988, 0.08, 'square', 0.08); tone(1319, 0.22, 'square', 0.08, 0.08); break;
      case '木鱼': tone(420, 0.09, 'sine', 0.3, 0, 240); noise(0.03, 0.06); break;
      case '水滴': tone(900, 0.18, 'sine', 0.2, 0, 420); break;
      case '铃铛': tone(2093, 0.5, 'sine', 0.14); tone(2637, 0.4, 'sine', 0.07); break;
      case '鼓点': tone(150, 0.16, 'sine', 0.4, 0, 60); noise(0.05, 0.05); break;
      case '电音': tone(440, 0.16, 'sawtooth', 0.07, 0, 1320); break;
      case '气泡': tone(500, 0.12, 'sine', 0.2, 0, 980); break;
      case '叮咚': tone(1047, 0.18); tone(784, 0.28, 'sine', 0.18, 0.16); break;
      case '风铃': [1568, 2093, 2637, 3136].forEach((f, i) => tone(f, 0.4, 'sine', 0.09, i * 0.07)); break;
      case '按键': noise(0.04, 0.16); tone(1200, 0.03, 'square', 0.04); break;
      case '成功': [523, 659, 784, 1047].forEach((f, i) => tone(f, 0.22, 'triangle', 0.16, i * 0.09)); break;
      default: tone(1200, 0.1);
    }
  } catch { /* 音频不可用不挡功能 */ }
}
document.addEventListener('click', e => {
  if (e.target.closest('button') && settings) playSound(settings.clickSound);
});

/* ---------- 页面切换 ---------- */
function gotoPage(page) {
  currentPage = page;
  $$('.page').forEach(p => p.classList.toggle('active', p.dataset.page === page));
  $$('#tabs button').forEach(b => b.classList.toggle('active-tab', b.dataset.page === page));
  if (page === 'home') refreshHome();
  if (page === 'history') refreshHistory();
  if (page === 'api') refreshApi();
  if (page === 'voice') refreshModels();
}
function buildTabs() {
  $('#tabs').innerHTML = PAGES.map(([id, label]) =>
    `<button class="btn" data-page="${id}">${label}</button>`).join('');
  $$('#tabs button').forEach(b => b.addEventListener('click', () => gotoPage(b.dataset.page)));
  $$('[data-goto]').forEach(b => b.addEventListener('click', () => gotoPage(b.dataset.goto)));
}
function shortcutTable() {
  return '<table class="shortcuts"><tr><th>快捷键</th><th>作用</th><th>范围</th></tr>' +
    shared.shortcuts.map(s => `<tr><td>${s.keys}</td><td>${s.action}</td><td>${s.scope}</td></tr>`).join('') + '</table>';
}

/* ---------- 设置应用 ---------- */
function applyColor(hex) { document.documentElement.style.setProperty('--accent', hex); }
async function saveSettings(patch) {
  settings = await api.updateSettings(patch);
  renderSettings();
  return settings;
}
function modeLabel() { return settings.modelMode === 'online' ? '线上模型' : '本地模型（默认）'; }
function renderSettings() {
  applyColor(settings.buttonColor);
  $('#btn-mode-toggle').textContent = modeLabel();
  $('#text-mode-hint').textContent = `当前：${modeLabel()}（点顶栏按钮切换）`;
  $('#btn-mode-local').classList.toggle('primary', settings.modelMode === 'local');
  $('#btn-mode-online').classList.toggle('primary', settings.modelMode === 'online');
  $('#mode-desc').textContent = settings.modelMode === 'local'
    ? '本地：语音识别本机 Vosk 离线；文本先查离线词典、再本机大模型（填了才用）、最后免费线上兜底，结果写明实际引擎。'
    : '线上：大模型 API（选 llm 且填 Key 时）优先，其次 Google/MyMemory 免费引擎；需联网，文本发往引擎服务器。';
  $('#engine-select').value = settings.engine;
  $('#llm-base').value = settings.llmBase;
  $('#llm-model').value = settings.llmModel;
  $('#llm-key').value = settings.llmKey;
  $('#local-llm-base').value = settings.localLlmBase;
  $('#local-llm-model').value = settings.localLlmModel;
  $('#from-lang').value = settings.fromLang;
  $('#to-lang').value = settings.toLang;
  $('#ocr-langs').value = settings.ocrLangs;
  $('#voice-source').value = settings.voiceSource;
  $('#sound-on').checked = settings.soundOn;
  $('#subtitle-font').value = settings.subtitleFontSize;
  $('#font-size-val').textContent = `${settings.subtitleFontSize}px`;
  $('#subtitle-opacity').value = settings.subtitleOpacity;
  $('#opacity-val').textContent = `${Math.round(settings.subtitleOpacity * 100)}%`;
  $('#subtitle-original').checked = settings.subtitleShowOriginal;
  $('#subtitle-clickthrough').checked = settings.subtitleClickThrough;
  $('#autostart').checked = settings.autostart;
  $$('#color-grid button').forEach(b =>
    b.style.outline = b.dataset.hex === settings.buttonColor ? '3px solid #1c1e26' : 'none');
  $$('#sound-grid button').forEach(b =>
    b.classList.toggle('primary', b.dataset.sound === settings.clickSound));
}

/* ---------- 首页 ---------- */
async function refreshHome() {
  try {
    const [m, a, info] = await Promise.all([api.modelsStatus(), api.apiStatus(), api.appInfo()]);
    $('#home-status').innerHTML =
      `翻译模式：${modeLabel()}<br>` +
      `语音模型：${m.status.status}<br>` +
      `Vosk 引擎：${m.voskAvailable ? '可用' : '不可用（' + m.voskError + '）'}<br>` +
      `API/MCP：${a.running ? '运行中 ' + a.baseUrl : '已关闭（默认关，API 页开启）'}<br>` +
      `版本：v${info.version} · 数据目录：${info.userData}`;
  } catch (e) { $('#home-status').textContent = `读取状态失败：${e.message}`; }
}

/* ---------- 文本翻译 ---------- */
async function doTranslate() {
  const text = $('#input-text').value.trim();
  if (!text) return toast('先输入或粘贴要翻译的文字');
  $('#btn-translate').disabled = true;
  $('#translate-engine').textContent = '翻译中…';
  try {
    const out = await api.translate(text, settings.fromLang, settings.toLang, null);
    $('#output-text').value = out.translated;
    lastTranslation = { original: text, translated: out.translated };
    $('#translate-engine').textContent = `实际引擎：${out.engineUsed}（${modeLabel()}）`;
  } catch (e) {
    $('#translate-engine').textContent = `翻译失败：${e.message}`;
    toast(`翻译失败：${e.message}`, 6000);
  } finally { $('#btn-translate').disabled = false; }
}
function speak(text, lang) {
  if (!text) return toast('没有可朗读的文字');
  const u = new SpeechSynthesisUtterance(text);
  u.lang = lang === 'auto' ? 'en-US' : lang;
  speechSynthesis.cancel();
  speechSynthesis.speak(u);
}

/* ---------- OCR ---------- */
async function runOcr(dataUrl) {
  if (!dataUrl) return;
  const img = $('#ocr-preview');
  img.src = dataUrl; img.hidden = false;
  $('#ocr-status').textContent = '识别中…（首次会下载语言数据）';
  try {
    const { text } = await api.ocrImage(dataUrl);
    $('#ocr-text').value = text;
    $('#ocr-status').textContent = text ? '识别完成' : '没识别到文字：把框收紧到纯文字区域再试';
    if (text) await translateOcr();
  } catch (e) { $('#ocr-status').textContent = `OCR 失败：${e.message}`; }
}
async function translateOcr() {
  const text = $('#ocr-text').value.trim();
  if (!text) return toast('先识别出文字再翻译');
  try {
    const out = await api.translate(text, settings.fromLang, settings.toLang, null);
    $('#ocr-translated').value = out.translated;
    lastTranslation = { original: text, translated: out.translated };
  } catch (e) { toast(`翻译失败：${e.message}`, 6000); }
}

/* ---------- 语音字幕 ---------- */
async function refreshModels() {
  try {
    const m = await api.modelsStatus();
    $('#model-status').textContent =
      `${m.status.status} Vosk 引擎：${m.voskAvailable ? '可用' : '不可用——' + m.voskError}`;
  } catch (e) { $('#model-status').textContent = `读取模型状态失败：${e.message}`; }
}
function addVoiceLine(original, translated) {
  const div = document.createElement('div');
  div.className = 'voice-line';
  div.innerHTML = `<div class="orig"></div><div class="tran"></div>`;
  div.querySelector('.orig').textContent = original;
  div.querySelector('.tran').textContent = translated;
  const box = $('#voice-lines');
  box.appendChild(div);
  box.scrollTop = box.scrollHeight;
}
async function startVoice() {
  if (voiceOn) return;
  try {
    const from = settings.fromLang;
    const started = await api.voiceStart(from); // 模型没下在这里如实报错，并拿到 tar.gz 模型包
    if (!window.Vosk || !window.Vosk.createModel) throw new Error('Vosk WASM 引擎未加载，请重装最新版');
    $('#voice-status').textContent = '正在加载离线语音模型（WASM，首次稍慢）…';
    const blob = new Blob([started.modelBuffer], { type: 'application/gzip' });
    voskModelUrl = URL.createObjectURL(blob);
    voskModel = await window.Vosk.createModel(voskModelUrl);
    voskRecognizer = new voskModel.KaldiRecognizer(16000);
    voskRecognizer.on('partialresult', m => {
      const partial = m && m.result && m.result.partial;
      if (partial) $('#voice-status').textContent = `听着：${partial}`;
    });
    voskRecognizer.on('result', m => {
      const text = m && m.result && (m.result.text || '').trim();
      if (text) api.voiceFinal(text); // 主进程翻译+历史+悬浮窗
    });
    voskRecognizer.on('error', m => {
      $('#voice-status').textContent = `识别出错：${(m && m.error) || '未知错误'}`;
    });
    if (settings.voiceSource === 'system') {
      mediaStream = await navigator.mediaDevices.getDisplayMedia({ video: true, audio: true });
      mediaStream.getVideoTracks().forEach(t => t.stop());
      if (!mediaStream.getAudioTracks().length) {
        throw new Error('没拿到系统声音（回环采集失败），请切回麦克风模式并外放');
      }
    } else {
      mediaStream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: false, noiseSuppression: false, autoGainControl: true },
      });
    }
    audioCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 16000 });
    sourceNode = audioCtx.createMediaStreamSource(mediaStream);
    scriptNode = audioCtx.createScriptProcessor(4096, 1, 1);
    const inRate = audioCtx.sampleRate;
    scriptNode.onaudioprocess = ev => {
      const input = ev.inputBuffer.getChannelData(0);
      let peak = 0;
      for (let i = 0; i < input.length; i++) peak = Math.max(peak, Math.abs(input[i]));
      $('#voice-meter').style.width = `${Math.min(100, Math.round(peak * 140))}%`;
      const ratio = inRate / 16000;
      const outLen = Math.floor(input.length / ratio);
      const f32 = new Float32Array(outLen);
      for (let i = 0; i < outLen; i++) f32[i] = input[Math.floor(i * ratio)];
      try { voskRecognizer.acceptWaveformFloat(f32, 16000); } catch { /* 单帧失败不中断 */ }
    };
    sourceNode.connect(scriptNode);
    scriptNode.connect(audioCtx.destination);
    voiceOn = true;
    $('#btn-voice-start').disabled = true;
    $('#btn-voice-stop').disabled = false;
    $('#voice-status').textContent =
      `识别中（${from === 'auto' ? '自动→按英语听' : from}，${settings.voiceSource === 'system' ? '系统声音' : '麦克风外放'}，本地WASM离线）…`;
  } catch (e) {
    await stopVoice(true);
    $('#voice-status').textContent = `开始失败：${e.message}`;
    toast(`语音字幕开始失败：${e.message}`, 7000);
  }
}
async function stopVoice(silent) {
  voiceOn = false;
  try { if (scriptNode) scriptNode.disconnect(); } catch { /* 忽略 */ }
  try { if (sourceNode) sourceNode.disconnect(); } catch { /* 忽略 */ }
  try { if (mediaStream) mediaStream.getTracks().forEach(t => t.stop()); } catch { /* 忽略 */ }
  try { if (audioCtx) await audioCtx.close(); } catch { /* 忽略 */ }
  scriptNode = sourceNode = mediaStream = audioCtx = null;
  try { if (voskRecognizer) voskRecognizer.retrieveFinalResult(); } catch { /* 忽略 */ }
  try { if (voskRecognizer) voskRecognizer.remove(); } catch { /* 忽略 */ }
  try { if (voskModel) voskModel.terminate(); } catch { /* 忽略 */ }
  if (voskModelUrl) URL.revokeObjectURL(voskModelUrl);
  voskModel = voskRecognizer = voskModelUrl = null;
  try { await api.voiceStop(); } catch { /* 忽略 */ }
  $('#btn-voice-start').disabled = false;
  $('#btn-voice-stop').disabled = true;
  $('#voice-meter').style.width = '0';
  if (!silent) $('#voice-status').textContent = '已停止';
}

/* ---------- 历史收藏 ---------- */
async function refreshHistory() {
  const list = await api.historyList();
  const q = $('#history-search').value.trim().toLowerCase();
  const favOnly = $('#history-fav-only').checked;
  const rows = list.filter(h =>
    (!favOnly || h.favorite) &&
    (!q || h.original.toLowerCase().includes(q) || h.translated.toLowerCase().includes(q)));
  const box = $('#history-list');
  if (!rows.length) { box.innerHTML = '<p class="hint">暂无记录。翻译、OCR、语音字幕的结果会自动存到这里。</p>'; return; }
  box.innerHTML = '';
  for (const h of rows) {
    const div = document.createElement('div');
    div.className = 'history-item';
    div.innerHTML = `<div class="orig"></div><div class="tran"></div>
      <div class="meta">${h.source} · ${h.from} → ${h.to} · ${new Date(h.time).toLocaleString()}</div>
      <div class="grid grid-4">
        <button class="btn" data-act="fav">${h.favorite ? '⭐ 已收藏' : '☆ 收藏'}</button>
        <button class="btn" data-act="copy">复制译文</button>
        <button class="btn" data-act="overlay">发到字幕窗</button>
        <button class="btn danger" data-act="del">删除</button>
      </div>`;
    div.querySelector('.orig').textContent = h.original;
    div.querySelector('.tran').textContent = h.translated;
    div.querySelector('[data-act="fav"]').addEventListener('click', async () => {
      await api.historyToggleFavorite(h.id); refreshHistory();
    });
    div.querySelector('[data-act="copy"]').addEventListener('click', async () => {
      await api.copyText(h.translated); toast('译文已复制');
    });
    div.querySelector('[data-act="overlay"]').addEventListener('click', () =>
      api.overlayShow(h.original, h.translated));
    div.querySelector('[data-act="del"]').addEventListener('click', async () => {
      await api.historyRemove(h.id); refreshHistory();
    });
    box.appendChild(div);
  }
}

/* ---------- API 与 MCP ---------- */
async function refreshApi() {
  try {
    const a = await api.apiStatus();
    $('#api-status').innerHTML =
      `状态：${a.running ? '运行中' : '已关闭'}<br>局域网地址：${a.baseUrl}（端口 ${a.port}）<br>` +
      `MCP 地址：${a.baseUrl}/mcp`;
    $('#api-token').value = a.token;
    $('#btn-api-toggle').textContent = a.running ? '关闭 API/MCP 服务' : '开启 API/MCP 服务';
    $('#api-rest-doc').textContent =
      `GET  /health     → {"ok":true,"app":"君语悦","version":"1.0.8","port":18765,"modelMode":"local"}\n` +
      `POST /translate  参数 text(必填)/from(默认auto)/to(默认zh-CN)/engine(local|online)\n` +
      `POST /ocr        参数 image_base64(必填)/translate/from/to/engine\n` +
      `GET  /asr/status → 英语/中文/日文模型 installed/bundled/label + status\n` +
      `GET  /models     → {"models":[{id,lang,label,sizeBytes,installed,bundled}...]}\n` +
      `全部带请求头 Authorization: Bearer <Token>（或 X-API-Key）`;
    return a;
  } catch (e) { $('#api-status').textContent = `读取失败：${e.message}`; }
}

/* ---------- 一键分享 ---------- */
function openShare(text) {
  $('#share-text').value = text ||
    '君语悦 PC 版 v1.0.8：文本翻译、截屏 OCR、语音字幕悬浮窗（本地 Vosk 英/中/日离线识别）、API+MCP 接口。联系作者 QQ 710013903';
  $('#share-note').textContent = '';
  $('#share-modal').hidden = false;
}
function buildShare() {
  $('#share-grid').innerHTML = shared.sharePlatforms.map((p, i) =>
    `<button class="btn" data-share="${i}">${p.name}</button>`).join('');
  $$('#share-grid button').forEach(b => b.addEventListener('click', async () => {
    const p = shared.sharePlatforms[Number(b.dataset.share)];
    await api.copyText($('#share-text').value);
    $('#share-note').textContent = `${p.name}：文案已复制。${p.note}`;
    try { await api.openExternal(p.url); } catch (e) { toast(`打开${p.name}失败：${e.message}`); }
  }));
}

/* ---------- 开发者文档 ---------- */
const DEV_DOC = `君语悦 PC 版开发者文档
版本：v1.0.8（PC 首版，Electron，Windows x64）
联系作者：QQ 710013903

开发进度：
- 安卓版 v1.0.0–v1.0.8：文本翻译/OCR框选/实时字幕/语音字幕/历史收藏/设置/帮助，
  12 按钮颜色、12 点击音效、14 语言、Vosk 英/中/日三模型、本地/线上切换、
  API+MCP（端口 18765，Token 鉴权，REST 5 接口 + MCP 4 工具，协议 2025-03-26）。
- PC 版 v1.0.8：Setup.exe 安装向导 + 绿色版 zip；文本翻译/截屏 OCR/语音字幕
  悬浮窗置顶/历史收藏+Anki/12色12音效/全局快捷键/托盘/API+MCP 同安卓规格。
  选型 Electron（体积大但构建稳、界面逻辑与安卓/HTML 同源）；
  OCR 用 Tesseract.js 本地 WASM；语音模型首次下载（官方直链+SHA-256 校验），
  不塞进 Setup。系统声音回环未经 Windows 真机验证，失败请用麦克风外放。

已知边界（不做假按钮）：
- PC 无安卓 ML Kit 离线翻译：本地文本翻译靠离线词典+本机大模型（Ollama 等），
  没装时免费线上引擎兜底并写明实际引擎。
- 分享 13 平台无个人发布 API：复制文案+打开发布页，网盘手动上传。
- 安装包未做代码签名：Windows SmartScreen 可能提示，点「更多信息→仍要运行」。`;
function renderDevDoc() {
  $('#dev-doc').innerHTML = DEV_DOC.split('\n').map(l => `<p>${l || '&nbsp;'}</p>`).join('');
}
/** 联系作者三连：鼠标三连右键 / 双指三连点 → 开发者文档 */
function bindDevEntry(el) {
  let rightClicks = [], touches = [];
  el.addEventListener('contextmenu', e => {
    e.preventDefault();
    const now = Date.now();
    rightClicks = rightClicks.filter(t => now - t < 1500);
    rightClicks.push(now);
    if (rightClicks.length >= 3) { rightClicks = []; gotoPage('dev'); toast('开发者文档'); }
  });
  el.addEventListener('touchstart', e => {
    if (e.touches.length === 2) {
      const now = Date.now();
      touches = touches.filter(t => now - t < 1500);
      touches.push(now);
      if (touches.length >= 3) { touches = []; gotoPage('dev'); toast('开发者文档'); }
    }
  });
}

/* ---------- 初始化与事件绑定 ---------- */
async function init() {
  [settings, shared] = await Promise.all([api.getSettings(), api.getSharedData()]);
  buildTabs();
  const langOptions = shared.languages.map(l => `<option value="${l.code}">${l.label}</option>`).join('');
  $('#from-lang').innerHTML = langOptions;
  $('#to-lang').innerHTML = langOptions;
  $('#home-features').innerHTML = [
    ['文本翻译', 'text'], ['OCR识别', 'ocr'], ['语音字幕', 'voice'], ['历史收藏', 'history'],
    ['设置（12色12音效）', 'settings'], ['API与MCP', 'api'], ['帮助教程', 'help'], ['字幕悬浮窗', null],
  ].map(([label, page]) => `<button class="btn" data-feature="${page || 'overlay'}">${label}</button>`).join('');
  $$('#home-features button').forEach(b => b.addEventListener('click', () => {
    if (b.dataset.feature === 'overlay') api.overlayToggle();
    else gotoPage(b.dataset.feature);
  }));
  $('#home-shortcuts').innerHTML = shortcutTable();
  $('#help-shortcuts').innerHTML = shortcutTable();
  $('#color-grid').innerHTML = shared.colors.map(c =>
    `<button class="btn color-swatch" data-hex="${c.hex}" style="background:${c.hex}">${c.name}</button>`).join('');
  $$('#color-grid button').forEach(b => b.addEventListener('click', async () => {
    await saveSettings({ buttonColor: b.dataset.hex });
    toast(`按钮颜色已换成${b.textContent}`);
  }));
  $('#sound-grid').innerHTML = shared.sounds.map(s =>
    `<button class="btn" data-sound="${s}">${s}</button>`).join('');
  $$('#sound-grid button').forEach(b => b.addEventListener('click', async () => {
    await saveSettings({ clickSound: b.dataset.sound, soundOn: true });
    playSound(b.dataset.sound);
    toast(`点击音效：${b.dataset.sound}`);
  }));
  buildShare();
  renderDevDoc();
  renderSettings();
  gotoPage('home');
  const info = await api.appInfo();
  $('#app-info').textContent = `君语悦 PC 版 v${info.version} · Electron ${info.electron} · 数据目录 ${info.userData}（升级/卸载保留）`;

  // 顶栏
  $('#btn-mode-toggle').addEventListener('click', async () => {
    await saveSettings({ modelMode: settings.modelMode === 'online' ? 'local' : 'online' });
    toast(`已切换到${modeLabel()}`);
  });
  $('#btn-overlay-top').addEventListener('click', () => api.overlayToggle());
  $('#btn-share-top').addEventListener('click', () => openShare());
  const contact = async () => { await api.copyText('710013903'); toast('作者 QQ 710013903 已复制'); };
  $('#btn-contact-top').addEventListener('click', contact);
  $('#btn-contact').addEventListener('click', contact);
  bindDevEntry($('#btn-contact-top'));
  bindDevEntry($('#btn-contact'));

  // 文本翻译
  $('#from-lang').addEventListener('change', e => saveSettings({ fromLang: e.target.value }));
  $('#to-lang').addEventListener('change', e => saveSettings({ toLang: e.target.value }));
  $('#btn-swap-lang').addEventListener('click', async () => {
    const from = settings.fromLang === 'auto' ? 'zh-CN' : settings.fromLang;
    await saveSettings({ fromLang: settings.toLang, toLang: from });
  });
  $('#btn-translate').addEventListener('click', doTranslate);
  $('#btn-paste').addEventListener('click', async () => {
    $('#input-text').value = await api.readClipboard();
  });
  $('#btn-clear-input').addEventListener('click', () => {
    $('#input-text').value = ''; $('#output-text').value = ''; $('#translate-engine').textContent = '';
  });
  $('#btn-speak-original').addEventListener('click', () =>
    speak($('#input-text').value, settings.fromLang));
  $('#btn-copy-output').addEventListener('click', async () => {
    await api.copyText($('#output-text').value); toast('译文已复制');
  });
  $('#btn-speak-output').addEventListener('click', () =>
    speak($('#output-text').value, settings.toLang));
  $('#btn-favorite-output').addEventListener('click', async () => {
    if (!lastTranslation.translated) return toast('先翻译一句再收藏');
    const list = await api.historyList();
    const hit = list.find(h => h.original === lastTranslation.original &&
      h.translated === lastTranslation.translated);
    if (hit && !hit.favorite) await api.historyToggleFavorite(hit.id);
    else if (!hit) await api.historyAdd({ ...lastTranslation, from: settings.fromLang, to: settings.toLang, source: '文本翻译', favorite: true });
    toast('已收藏 ⭐');
  });
  $('#btn-output-overlay').addEventListener('click', () =>
    api.overlayShow($('#input-text').value, $('#output-text').value));

  // OCR
  $('#btn-ocr-region').addEventListener('click', async () => {
    $('#ocr-status').textContent = '截屏框选中：拖框住文字区域，松手识别，Esc 取消';
    try { await api.ocrScreenshotRegion(); } catch (e) { toast(`截屏失败：${e.message}`); }
  });
  $('#btn-ocr-full').addEventListener('click', async () => {
    $('#ocr-status').textContent = '全屏识别中…';
    try {
      const r = await api.ocrScreenshotFull();
      $('#ocr-text').value = r.text; $('#ocr-translated').value = r.translated;
      $('#ocr-status').textContent = r.text ? '识别完成' : '没识别到文字';
    } catch (e) { $('#ocr-status').textContent = `OCR 失败：${e.message}`; }
  });
  $('#btn-ocr-file').addEventListener('click', async () => {
    const dataUrl = await api.ocrPickFile();
    if (dataUrl) runOcr(dataUrl);
  });
  $('#btn-ocr-paste').addEventListener('click', async () => {
    try {
      const items = await navigator.clipboard.read();
      for (const item of items) {
        const type = item.types.find(t => t.startsWith('image/'));
        if (type) {
          const blob = await item.getType(type);
          const reader = new FileReader();
          reader.onload = () => runOcr(reader.result);
          reader.readAsDataURL(blob);
          return;
        }
      }
      toast('剪贴板里没有图片：先截图或复制一张图片');
    } catch (e) { toast(`读剪贴板图片失败：${e.message}`); }
  });
  $('#btn-ocr-translate').addEventListener('click', translateOcr);
  $('#btn-ocr-copy').addEventListener('click', async () => {
    await api.copyText($('#ocr-text').value); toast('原文已复制');
  });
  $('#btn-ocr-favorite').addEventListener('click', async () => {
    if (!$('#ocr-text').value.trim()) return toast('先识别出文字');
    await api.historyAdd({
      original: $('#ocr-text').value, translated: $('#ocr-translated').value,
      from: settings.fromLang, to: settings.toLang, source: 'OCR识别', favorite: true,
    });
    toast('已收藏 ⭐');
  });
  $('#btn-ocr-overlay').addEventListener('click', () =>
    api.overlayShow($('#ocr-text').value, $('#ocr-translated').value));
  $('#ocr-langs').addEventListener('change', e => saveSettings({ ocrLangs: e.target.value }));
  api.onOcrProgress(({ pct, msg }) => {
    $('#ocr-progress-wrap').hidden = false;
    $('#ocr-progress').style.width = `${pct}%`;
    $('#ocr-status').textContent = msg;
    if (pct >= 100) setTimeout(() => { $('#ocr-progress-wrap').hidden = true; }, 800);
  });
  api.onOcrResult(({ text, translated }) => {
    gotoPage('ocr');
    $('#ocr-text').value = text;
    $('#ocr-translated').value = translated;
    $('#ocr-status').textContent = text ? '截屏识别完成' : '没识别到文字：框紧纯文字区域再试';
    lastTranslation = { original: text, translated };
  });

  // 语音
  $('#voice-source').addEventListener('change', e => saveSettings({ voiceSource: e.target.value }));
  $('#btn-voice-start').addEventListener('click', startVoice);
  $('#btn-voice-stop').addEventListener('click', () => stopVoice(false));
  $('#btn-voice-overlay').addEventListener('click', () => api.overlayToggle());
  $('#btn-voice-clear').addEventListener('click', () => { $('#voice-lines').innerHTML = ''; });
  api.onVoiceResult(data => {
    if (data.partial) $('#voice-status').textContent = `听着：${data.partial}`;
    if (data.final) {
      addVoiceLine(data.final, data.translated);
      $('#voice-status').textContent = '识别中…';
    }
    if (data.error) $('#voice-status').textContent = `识别出错：${data.error}`;
  });
  api.onVoiceToggle(() => { gotoPage('voice'); voiceOn ? stopVoice(false) : startVoice(); });
  $$('[data-model]').forEach(b => b.addEventListener('click', async () => {
    b.disabled = true;
    $('#model-progress-wrap').hidden = false;
    try {
      const msg = await api.modelsDownload(b.dataset.model);
      toast(msg, 5000);
    } catch (e) { toast(`模型下载失败：${e.message}`, 7000); }
    b.disabled = false;
    $('#model-progress-wrap').hidden = true;
    refreshModels();
  }));
  api.onModelProgress(({ pct, text }) => {
    $('#model-progress-wrap').hidden = false;
    $('#model-progress').style.width = `${pct}%`;
    $('#model-progress-text').textContent = text;
  });
  $('#btn-model-import').addEventListener('click', async () => {
    try {
      const msg = await api.modelsImport();
      if (msg) toast(msg, 5000);
    } catch (e) { toast(`导入失败：${e.message}`, 7000); }
    refreshModels();
  });
  $('#btn-model-test').addEventListener('click', async () => {
    try { toast(await api.modelsTest(settings.fromLang), 6000); }
    catch (e) { toast(`测试失败：${e.message}`, 7000); }
  });
  $('#btn-model-delete').addEventListener('click', async () => {
    if (!confirm('删除全部离线语音模型？之后要用需重新下载。')) return;
    await stopVoice(true);
    toast(await api.modelsDeleteAll(), 5000);
    refreshModels();
  });

  // 历史
  $('#btn-history-refresh').addEventListener('click', refreshHistory);
  $('#history-search').addEventListener('input', refreshHistory);
  $('#history-fav-only').addEventListener('change', refreshHistory);
  $('#btn-history-anki').addEventListener('click', async () => {
    try {
      const r = await api.exportAnki();
      if (r) toast(`已导出 ${r.count} 条${r.favoritesOnly ? '（收藏）' : ''}到 ${r.path}`, 6000);
    } catch (e) { toast(e.message); }
  });
  $('#btn-history-clear-normal').addEventListener('click', async () => {
    if (!confirm('清空全部非收藏记录？收藏的保留。')) return;
    await api.historyClear(true); refreshHistory(); toast('已清空非收藏');
  });
  $('#btn-history-clear-all').addEventListener('click', async () => {
    if (!confirm('清空全部历史和收藏？不可恢复。')) return;
    await api.historyClear(false); refreshHistory(); toast('已清空全部');
  });

  // 设置
  $('#btn-mode-local').addEventListener('click', () => saveSettings({ modelMode: 'local' }));
  $('#btn-mode-online').addEventListener('click', () => saveSettings({ modelMode: 'online' }));
  $('#btn-save-engine').addEventListener('click', async () => {
    await saveSettings({
      engine: $('#engine-select').value,
      llmBase: $('#llm-base').value.trim(), llmModel: $('#llm-model').value.trim(),
      llmKey: $('#llm-key').value.trim(),
      localLlmBase: $('#local-llm-base').value.trim(),
      localLlmModel: $('#local-llm-model').value.trim(),
    });
    toast('引擎设置已保存');
  });
  $('#btn-test-engine').addEventListener('click', async () => {
    $('#engine-test-result').textContent = '测试中…';
    try {
      const out = await api.translate('Hello, how are you today?', 'en', 'zh-CN', null);
      $('#engine-test-result').textContent = `测试成功（${out.engineUsed}）：${out.translated}`;
    } catch (e) { $('#engine-test-result').textContent = `测试失败：${e.message}`; }
  });
  $('#sound-on').addEventListener('change', e => saveSettings({ soundOn: e.target.checked }));
  $('#subtitle-font').addEventListener('input', e =>
    saveSettings({ subtitleFontSize: Number(e.target.value) }));
  $('#subtitle-opacity').addEventListener('input', e =>
    saveSettings({ subtitleOpacity: Number(e.target.value) }));
  $('#subtitle-original').addEventListener('change', e =>
    saveSettings({ subtitleShowOriginal: e.target.checked }));
  $('#subtitle-clickthrough').addEventListener('change', e =>
    saveSettings({ subtitleClickThrough: e.target.checked }));
  $('#btn-subtitle-preview').addEventListener('click', () =>
    api.overlayShow('Hello, this is Junyuyue subtitle preview.', '你好，这是君语悦字幕悬浮窗预览。'));
  $('#btn-subtitle-toggle').addEventListener('click', () => api.overlayToggle());
  $('#autostart').addEventListener('change', async e => {
    await api.setAutostart(e.target.checked);
    settings = await api.getSettings();
    toast(e.target.checked ? '已开启开机自启' : '已关闭开机自启');
  });

  // API
  $('#btn-api-toggle').addEventListener('click', async () => {
    const a = await api.apiStatus();
    try {
      const r = await api.apiSetEnabled(!a.running);
      toast(r.running ? `API/MCP 已开启：${r.baseUrl}` : 'API/MCP 已关闭', 5000);
    } catch (e) { toast(`操作失败：${e.message}`, 7000); }
    refreshApi();
  });
  $('#btn-api-refresh').addEventListener('click', refreshApi);
  $('#btn-api-copy-token').addEventListener('click', async () => {
    await api.copyText($('#api-token').value); toast('Token 已复制');
  });
  $('#btn-api-reset-token').addEventListener('click', async () => {
    if (!confirm('重置 Token？旧 Token 立即失效，已接入的软件要换新 Token。')) return;
    $('#api-token').value = await api.apiResetToken();
    toast('Token 已重置');
  });
  $('#btn-api-copy-mcp').addEventListener('click', async () => {
    const a = await api.apiStatus();
    await api.copyText(JSON.stringify({
      mcpServers: { junyuyue: { url: `${a.baseUrl}/mcp`, headers: { Authorization: `Bearer ${a.token}` } } },
    }, null, 2));
    toast('MCP 配置已复制');
  });
  $('#btn-api-copy-curl').addEventListener('click', async () => {
    const a = await api.apiStatus();
    await api.copyText(
      `curl -X POST ${a.baseUrl}/translate -H "Authorization: Bearer ${a.token}" -H "Content-Type: application/json" -d '{"text":"hello","from":"en","to":"zh-CN","engine":"local"}'`);
    toast('curl 示例已复制');
  });
  $('#btn-api-test-health').addEventListener('click', async () => {
    const a = await api.apiStatus();
    if (!a.running) { $('#api-test-result').textContent = '服务没开启，先点上面开启。'; return; }
    try {
      const res = await fetch(`http://127.0.0.1:${a.port}/health`,
        { headers: { Authorization: `Bearer ${a.token}` } });
      $('#api-test-result').textContent = `/health 返回：${await res.text()}`;
    } catch (e) { $('#api-test-result').textContent = `测试失败：${e.message}`; }
  });

  // 帮助/分享/开发者
  $('#btn-help-share').addEventListener('click', () => openShare());
  $('#btn-dev-share').addEventListener('click', () => openShare(DEV_DOC));
  $('#btn-help-export').addEventListener('click', async () => {
    const p = await api.exportText('使用教程-君语悦PC版.txt',
      document.querySelector('[data-page="help"] .help-text').innerText +
      '\n\n联系作者：QQ 710013903\n');
    if (p) toast(`教程已导出到 ${p}`, 5000);
  });
  $('#btn-dev-export-txt').addEventListener('click', async () => {
    const p = await api.exportText('开发者文档-君语悦PC版.txt', DEV_DOC);
    if (p) toast(`已导出到 ${p}`, 5000);
  });
  $('#btn-dev-export-md').addEventListener('click', async () => {
    const p = await api.exportText('开发者文档-君语悦PC版.md', `# 开发者文档\n\n${DEV_DOC}`);
    if (p) toast(`已导出到 ${p}`, 5000);
  });
  $('#btn-share-copy').addEventListener('click', async () => {
    await api.copyText($('#share-text').value); toast('文案已复制');
  });
  $('#btn-share-export').addEventListener('click', async () => {
    const p = await api.exportText('君语悦分享文案.txt', $('#share-text').value);
    if (p) toast(`已导出到 ${p}`, 5000);
  });
  $('#btn-share-close').addEventListener('click', () => { $('#share-modal').hidden = true; });

  // 主进程事件
  api.onNavigate(page => gotoPage(page));
  api.onClipboardTranslate(({ text, translated, engineUsed }) => {
    $('#input-text').value = text;
    $('#output-text').value = translated;
    $('#translate-engine').textContent = `剪贴板翻译（${engineUsed}）`;
    lastTranslation = { original: text, translated };
  });

  // 窗口内快捷键
  document.addEventListener('keydown', e => {
    if (e.key === 'Escape') { $('#share-modal').hidden = true; return; }
    if (e.ctrlKey && e.key === 'Enter' && currentPage === 'text') { e.preventDefault(); doTranslate(); }
    if (e.ctrlKey && /^[1-8]$/.test(e.key)) { e.preventDefault(); gotoPage(PAGES[Number(e.key) - 1][0]); }
    if (e.ctrlKey && e.shiftKey && (e.key === 'C' || e.key === 'c')) {
      e.preventDefault();
      api.copyText($('#output-text').value || lastTranslation.translated).then(() => toast('译文已复制'));
    }
    if (e.ctrlKey && e.shiftKey && (e.key === 'F' || e.key === 'f')) {
      e.preventDefault(); $('#btn-favorite-output').click();
    }
  });
}
init().catch(e => toast(`初始化失败：${e.message}`, 8000));
