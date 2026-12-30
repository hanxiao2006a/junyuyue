'use strict';
/** Vosk 本地语音识别（主进程）：渲染进程采集麦克风/系统声音，
 *  转 16kHz 单声道 PCM16 后经 IPC 送进来，这里喂 Vosk Recognizer。
 *  vosk 是原生模块（ffi-napi），构建时由 electron-builder install-app-deps
 *  按 Electron ABI 重编译；加载失败时如实报错，不假装能识别。 */
class VoskAsr {
  constructor(models) {
    this.models = models;
    this.vosk = null;
    this.model = null;
    this.recognizer = null;
    this.lang = '';
    this.loadError = '';
    try {
      this.vosk = require('vosk');
      if (this.vosk.setLogLevel) this.vosk.setLogLevel(-1);
    } catch (e) {
      this.loadError = `Vosk 原生模块加载失败：${e.message}。语音字幕暂不可用，文本翻译/OCR 不受影响。`;
    }
  }
  available() { return !!this.vosk; }
  /** 开始识别会话。lang: en/zh-CN/ja。返回模型目录名。 */
  start(lang) {
    if (!this.vosk) throw new Error(this.loadError || 'Vosk 不可用');
    const dir = this.models.installedDir(lang);
    if (!dir) {
      const name = lang === 'en' ? '英语' : lang === 'zh-CN' ? '中文' : '日文';
      throw new Error(`还没下载${name}离线语音模型，请先在语音页点下载（明示大小、带进度）`);
    }
    this.stop();
    this.model = new this.vosk.Model(dir);
    this.recognizer = new this.vosk.Recognizer({ model: this.model, sampleRate: 16000 });
    this.lang = lang;
    return dir;
  }
  /** 喂一帧 PCM16 Buffer。返回 {partial} 或 {final} 或 {}。 */
  feed(buffer) {
    if (!this.recognizer) return {};
    const done = this.recognizer.acceptWaveform(buffer);
    if (done) {
      const r = this.recognizer.result();
      return { final: (r && r.text || '').trim() };
    }
    const p = this.recognizer.partialResult();
    return { partial: (p && p.partial || '').trim() };
  }
  stop() {
    try { if (this.recognizer) this.recognizer.free(); } catch { /* 忽略 */ }
    try { if (this.model) this.model.free(); } catch { /* 忽略 */ }
    this.recognizer = null;
    this.model = null;
  }
  /** 测试识别：加载模型再释放，验证能跑。 */
  test(lang) {
    const dir = this.start(lang);
    this.stop();
    return `模型加载成功：${dir}`;
  }
}
module.exports = { VoskAsr };
