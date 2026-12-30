'use strict';
/** OCR 选型：Tesseract.js（WASM，本地识别）。
 *  为什么不用 Windows OCR：Windows.Media.Ocr 要走 WinRT 原生桥，
 *  Electron 里需额外原生模块、语言包依赖系统安装，未经真机验证风险高。
 *  Tesseract.js 纯 WASM 随包走，中文/英文/日文/韩文语言数据首次使用时
 *  下载并缓存到用户数据目录（每种约 2–15MB，界面显示进度），之后离线可用。
 *  诚实标注：准确率不如安卓 ML Kit，描边字/花纹背景容易错，框紧纯文字区最准。 */
const path = require('path');
const fs = require('fs');

class OcrEngine {
  constructor(userDataDir) {
    this.cachePath = path.join(userDataDir, 'ocr-lang');
    fs.mkdirSync(this.cachePath, { recursive: true });
    this.worker = null;
    this.workerLangs = '';
    this.onProgress = null;
  }
  async _ensureWorker(langs) {
    if (this.worker && this.workerLangs === langs) return this.worker;
    if (this.worker) { try { await this.worker.terminate(); } catch { /* 忽略 */ } this.worker = null; }
    let createWorker;
    try {
      ({ createWorker } = require('tesseract.js'));
    } catch (e) {
      throw new Error(`OCR 引擎加载失败：${e.message}`);
    }
    const opts = {
      cachePath: this.cachePath,
      logger: m => {
        if (this.onProgress && m && typeof m.progress === 'number') {
          this.onProgress(Math.round(m.progress * 100), `OCR ${m.status || ''} ${Math.round(m.progress * 100)}%`);
        }
      },
    };
    // 打包后 tesseract.js 在 app.asar.unpacked，显式指 worker/core 路径防找不到
    try {
      opts.workerPath = require.resolve('tesseract.js/src/worker-script/node/index.js');
    } catch { /* 用默认 */ }
    this.worker = await createWorker(langs, 1, opts);
    this.workerLangs = langs;
    return this.worker;
  }
  /** image: Buffer / dataURL / 文件路径 */
  async recognize(image, langs, onProgress) {
    this.onProgress = onProgress || null;
    const worker = await this._ensureWorker(langs || 'chi_sim+eng');
    const { data } = await worker.recognize(image);
    return (data && data.text || '').trim();
  }
  async terminate() {
    if (this.worker) { try { await this.worker.terminate(); } catch { /* 忽略 */ } this.worker = null; }
  }
}
module.exports = { OcrEngine };
