'use strict';
/** 本地数据存储：设置 + 历史收藏，JSON 文件存用户数据目录。
 *  升级/卸载保留：Inno Setup 不删 %APPDATA%\君语悦，绿色版同样读这里。 */
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const DEFAULTS = {
  modelMode: 'local',            // local 本地（默认）/ online 线上，与安卓一致
  engine: 'free',                // online 时：free 免费引擎 / llm 大模型 API
  llmBase: 'https://api.deepseek.com/v1',
  llmModel: 'deepseek-chat',
  llmKey: '',
  localLlmBase: 'http://127.0.0.1:11434/v1', // 本机 Ollama 等 OpenAI 兼容接口
  localLlmModel: '',             // 填了才启用本机大模型翻译，如 qwen2.5:7b
  fromLang: 'auto',
  toLang: 'zh-CN',
  buttonColor: '#6558D3',
  clickSound: '清脆',
  soundOn: true,
  ocrLangs: 'chi_sim+eng',
  subtitleFontSize: 28,
  subtitleOpacity: 0.78,
  subtitleShowOriginal: true,
  subtitleClickThrough: false,
  voiceSource: 'mic',            // mic 麦克风 / system 系统声音（Windows 回环）
  apiEnabled: false,             // API+MCP 默认关，安全优先
  apiToken: '',
  autostart: false,
};

class Store {
  constructor(userDataDir) {
    this.dir = userDataDir;
    fs.mkdirSync(this.dir, { recursive: true });
    this.settingsFile = path.join(this.dir, 'settings.json');
    this.historyFile = path.join(this.dir, 'history.json');
    this.settings = { ...DEFAULTS, ...this._read(this.settingsFile, {}) };
    if (!this.settings.apiToken) {
      this.settings.apiToken = crypto.randomBytes(24).toString('hex');
      this._saveSettings();
    }
    this.history = this._read(this.historyFile, []);
    if (!Array.isArray(this.history)) this.history = [];
  }
  _read(file, fallback) {
    try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch { return fallback; }
  }
  _write(file, data) {
    const tmp = file + '.tmp';
    fs.writeFileSync(tmp, JSON.stringify(data, null, 2), 'utf8');
    fs.renameSync(tmp, file);
  }
  _saveSettings() { this._write(this.settingsFile, this.settings); }
  getSettings() { return { ...this.settings }; }
  updateSettings(patch) {
    for (const k of Object.keys(patch || {})) {
      if (k in DEFAULTS) this.settings[k] = patch[k];
    }
    this._saveSettings();
    return this.getSettings();
  }
  resetApiToken() {
    this.settings.apiToken = crypto.randomBytes(24).toString('hex');
    this._saveSettings();
    return this.settings.apiToken;
  }
  addHistory(item) {
    const entry = {
      id: Date.now().toString(36) + crypto.randomBytes(3).toString('hex'),
      original: String(item.original || ''),
      translated: String(item.translated || ''),
      from: item.from || 'auto', to: item.to || 'zh-CN',
      source: item.source || '文本翻译',
      favorite: !!item.favorite,
      time: new Date().toISOString(),
    };
    if (!entry.original && !entry.translated) return null;
    this.history.unshift(entry);
    if (this.history.length > 2000) this.history.length = 2000;
    this._write(this.historyFile, this.history);
    return entry;
  }
  listHistory() { return [...this.history]; }
  toggleFavorite(id) {
    const e = this.history.find(h => h.id === id);
    if (e) { e.favorite = !e.favorite; this._write(this.historyFile, this.history); }
    return e || null;
  }
  removeHistory(id) {
    this.history = this.history.filter(h => h.id !== id);
    this._write(this.historyFile, this.history);
  }
  clearHistory(onlyNonFavorite) {
    this.history = onlyNonFavorite ? this.history.filter(h => h.favorite) : [];
    this._write(this.historyFile, this.history);
  }
}
module.exports = { Store, DEFAULTS };
