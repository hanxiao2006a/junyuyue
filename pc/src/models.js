'use strict';
/** Vosk 离线语音模型管理（规格与安卓 VoskAsr.kt 完全一致：官方直链/字节数/SHA-256）。
 *  PC 版不把三模型塞进 Setup（会多约 215MB），首次用时在语音页点下载，
 *  明示大小、显示进度、支持断点续传、下载后 SHA-256 校验，坏文件不装。
 *  模型存用户数据目录 asr-models，升级/卸载保留。3GB 预算内（全下约 255MB）。 */
const fs = require('fs');
const path = require('path');
const https = require('https');
const crypto = require('crypto');
const { execFile } = require('child_process');
const zlib = require('zlib');

const SPECS = [
  { id: 'vosk-model-en-us-0.22-lgraph', lang: 'en', label: '英语精准模型（约125MB）',
    fileName: 'vosk-model-en-us-0.22-lgraph.zip',
    url: 'https://alphacephei.com/vosk/models/vosk-model-en-us-0.22-lgraph.zip',
    sizeBytes: 130557655, sha256: 'd9838b4aaa82a75c4a17f5aca300eaca129aaab2a7cbf951bafbb500eb9c4334' },
  { id: 'vosk-model-small-en-us-0.15', lang: 'en', label: '英语轻量模型（约40MB）',
    fileName: 'vosk-model-small-en-us-0.15.zip',
    url: 'https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip',
    sizeBytes: 41205931, sha256: '30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498' },
  { id: 'vosk-model-small-cn-0.22', lang: 'zh-CN', label: '中文模型（约42MB）',
    fileName: 'vosk-model-small-cn-0.22.zip',
    url: 'https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip',
    sizeBytes: 43898754, sha256: '3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba' },
  { id: 'vosk-model-small-ja-0.22', lang: 'ja', label: '日文模型（约48MB）',
    fileName: 'vosk-model-small-ja-0.22.zip',
    url: 'https://alphacephei.com/vosk/models/vosk-model-small-ja-0.22.zip',
    sizeBytes: 49704573, sha256: 'efa092d280153a77615e9e0c7d7283e93e600de3d19d3bec686c57ef19d52eac' },
];

function langFor(fromLang) {
  if (fromLang === 'auto' || fromLang === 'en') return 'en';
  if (fromLang === 'zh-CN' || fromLang === 'ja') return fromLang;
  return null; // 其他语言暂无离线模型
}

class ModelManager {
  constructor(userDataDir) {
    this.root = path.join(userDataDir, 'asr-models');
    fs.mkdirSync(this.root, { recursive: true });
    this.downloading = new Set();
  }
  isValidModelDir(dir) {
    try {
      const mdl = path.join(dir, 'am', 'final.mdl');
      return fs.statSync(dir).isDirectory() &&
        fs.existsSync(mdl) && fs.statSync(mdl).size > 1000000 &&
        fs.existsSync(path.join(dir, 'conf', 'model.conf')) &&
        fs.existsSync(path.join(dir, 'graph'));
    } catch { return false; }
  }
  installedDir(lang) {
    const candidates = lang === 'en'
      ? ['vosk-model-en-us-0.22-lgraph', 'vosk-model-small-en-us-0.15', 'imported-en']
      : lang === 'zh-CN' ? ['vosk-model-small-cn-0.22', 'imported-zh-CN']
      : lang === 'ja' ? ['vosk-model-small-ja-0.22', 'imported-ja'] : [];
    for (const c of candidates) {
      const dir = path.join(this.root, c);
      if (this.isValidModelDir(dir)) return dir;
    }
    return null;
  }
  installedLabel(lang) {
    const dir = this.installedDir(lang);
    if (!dir) return '';
    const spec = SPECS.find(s => s.id === path.basename(dir));
    return spec ? spec.label : `导入模型（${path.basename(dir)}）`;
  }
  status() {
    const out = {};
    for (const lang of ['en', 'zh-CN', 'ja']) {
      out[lang] = { installed: !!this.installedDir(lang), bundled: false, label: this.installedLabel(lang) };
    }
    const parts = ['en', 'zh-CN', 'ja'].map(l =>
      `${l === 'en' ? '英语' : l === 'zh-CN' ? '中文' : '日文'}：${out[l].installed ? '已安装' : '未下载'}`);
    out.status = parts.join('；') + '。PC 版模型首次下载（明示大小+进度+校验），不占 Setup 体积。';
    return out;
  }
  list() {
    return SPECS.map(s => ({
      id: s.id, lang: s.lang, label: s.label, sizeBytes: s.sizeBytes,
      installed: !!this.installedDir(s.lang) &&
        path.basename(this.installedDir(s.lang)) === s.id,
      bundled: false,
    }));
  }
  dirSize(dir) {
    let total = 0;
    const walk = d => {
      for (const e of fs.readdirSync(d, { withFileTypes: true })) {
        const p = path.join(d, e.name);
        if (e.isDirectory()) walk(p); else total += fs.statSync(p).size;
      }
    };
    try { walk(dir); } catch { /* 忽略 */ }
    return total;
  }
  sha256File(file) {
    return new Promise((resolve, reject) => {
      const h = crypto.createHash('sha256');
      fs.createReadStream(file).on('data', d => h.update(d))
        .on('end', () => resolve(h.digest('hex'))).on('error', reject);
    });
  }
  unzip(zipFile, destDir) {
    return new Promise((resolve, reject) => {
      fs.mkdirSync(destDir, { recursive: true });
      const done = err => err ? reject(new Error(`解压失败：${err.message}`)) : resolve();
      if (process.platform === 'win32') {
        execFile('powershell.exe', ['-NoProfile', '-Command',
          `Expand-Archive -LiteralPath '${zipFile.replace(/'/g, "''")}' -DestinationPath '${destDir.replace(/'/g, "''")}' -Force`],
          { timeout: 300000 }, done);
      } else {
        execFile('unzip', ['-o', zipFile, '-d', destDir], { timeout: 300000 }, done);
      }
    });
  }
  /** 下载（断点续传）→ 校验大小+SHA-256 → 解压 → 验证目录结构。onProgress(pct, text) */
  async download(specId, onProgress) {
    const spec = SPECS.find(s => s.id === specId);
    if (!spec) throw new Error('没有这个模型');
    if (this.downloading.has(specId)) throw new Error('这个模型正在下载');
    this.downloading.add(specId);
    const part = path.join(this.root, spec.fileName + '.part');
    try {
      let existing = fs.existsSync(part) ? fs.statSync(part).size : 0;
      if (existing >= spec.sizeBytes) { fs.unlinkSync(part); existing = 0; }
      await new Promise((resolve, reject) => {
        const headers = existing > 0 ? { Range: `bytes=${existing}-` } : {};
        const req = https.get(spec.url, { headers }, res => {
          if (res.statusCode !== 200 && res.statusCode !== 206) {
            res.resume();
            return reject(new Error(`下载失败 HTTP ${res.statusCode}，请检查网络后重试（可断点续传）`));
          }
          const append = existing > 0 && res.statusCode === 206;
          let done = append ? existing : 0;
          const out = fs.createWriteStream(part, { flags: append ? 'a' : 'w' });
          const t0 = Date.now();
          res.on('data', chunk => {
            done += chunk.length;
            const pct = Math.min(100, Math.floor(done * 100 / spec.sizeBytes));
            const speed = Math.max(1, Math.round((done - (append ? existing : 0)) / 1024 /
              Math.max(1, (Date.now() - t0) / 1000)));
            onProgress && onProgress(pct,
              `下载${spec.label}：${pct}%（${Math.round(done / 1048576)}/${Math.round(spec.sizeBytes / 1048576)}MB，约${speed}KB/s）…`);
          });
          res.pipe(out);
          out.on('finish', () => out.close(resolve));
          out.on('error', reject);
        });
        req.on('error', e => reject(new Error(`下载中断：${e.message}。再点一次从断点接着下`)));
        req.setTimeout(60000, () => req.destroy(new Error('下载超时')));
      });
      const size = fs.statSync(part).size;
      if (size !== spec.sizeBytes) {
        throw new Error(`下载不完整：应${Math.round(spec.sizeBytes / 1048576)}MB，实际${Math.round(size / 1048576)}MB，再点一次续传`);
      }
      onProgress && onProgress(100, '下载完成，正在校验 SHA-256…');
      const sha = await this.sha256File(part);
      if (sha !== spec.sha256) {
        fs.unlinkSync(part);
        throw new Error('校验不过（文件损坏），已删除，请重新下载');
      }
      const zipFile = path.join(this.root, spec.fileName);
      fs.renameSync(part, zipFile);
      onProgress && onProgress(100, '校验通过，正在解压…');
      await this.unzip(zipFile, this.root);
      fs.unlinkSync(zipFile);
      if (!this.isValidModelDir(path.join(this.root, spec.id))) {
        throw new Error('解压后模型目录不完整，请删除后重新下载');
      }
      return `${spec.label} 安装完成`;
    } finally { this.downloading.delete(specId); }
  }
  /** 导入自己下载的模型 zip，按文件名识别语言（带 ja/cn/en）。 */
  async importZip(zipFile) {
    const name = path.basename(zipFile).toLowerCase();
    const lang = name.includes('ja') ? 'ja' : name.includes('cn') || name.includes('zh') ? 'zh-CN' : 'en';
    const before = new Set(fs.readdirSync(this.root));
    await this.unzip(zipFile, this.root);
    const added = fs.readdirSync(this.root).filter(d => !before.has(d) &&
      this.isValidModelDir(path.join(this.root, d)));
    if (!added.length) throw new Error('zip 里没找到有效的 Vosk 模型目录（要含 am/final.mdl 等）');
    const target = path.join(this.root, `imported-${lang}`);
    if (path.join(this.root, added[0]) !== target) {
      fs.rmSync(target, { recursive: true, force: true });
      fs.renameSync(path.join(this.root, added[0]), target);
    }
    return `导入成功：${lang} 模型（${added[0]}）`;
  }

  /** vosk-browser(WASM) 只吃 tar.gz 模型包：把已解压模型目录打成
   *  model/ 前缀的 ustar+gzip（worker 解包时 strip 首层目录）。
   *  纯 JS 实现，无原生依赖。返回 tar.gz 路径，已有且比模型新则复用。 */
  ensureTarGz(lang) {
    const dir = this.installedDir(lang);
    if (!dir) return null;
    const out = path.join(this.root, `${path.basename(dir)}.tar.gz`);
    try {
      if (fs.existsSync(out) && fs.statSync(out).mtimeMs >= fs.statSync(dir).mtimeMs &&
          fs.statSync(out).size > 1000000) return out;
    } catch { /* 重新打包 */ }
    const chunks = [];
    const header = (name, size, type) => {
      const h = Buffer.alloc(512, 0);
      h.write(name.slice(0, 100), 0, 100, 'utf8');
      h.write('0000644\0', 100, 8, 'ascii');
      h.write('0000000\0', 108, 8, 'ascii');
      h.write('0000000\0', 116, 8, 'ascii');
      h.write(size.toString(8).padStart(11, '0') + ' ', 124, 12, 'ascii');
      h.write('00000000000 ', 136, 12, 'ascii');
      h.write('        ', 148, 8, 'ascii');
      h.write(type, 156, 1, 'ascii');
      h.write('ustar\0', 257, 6, 'ascii');
      h.write('00', 263, 2, 'ascii');
      let sum = 0;
      for (const b of h) sum += b;
      h.write(sum.toString(8).padStart(6, '0') + '\0 ', 148, 8, 'ascii');
      return h;
    };
    const walk = (d, rel) => {
      for (const e of fs.readdirSync(d, { withFileTypes: true })) {
        const full = path.join(d, e.name);
        const name = `${rel}/${e.name}`;
        if (e.isDirectory()) { chunks.push(header(name + '/', 0, '5')); walk(full, name); }
        else if (e.isFile()) {
          const data = fs.readFileSync(full);
          chunks.push(header(name, data.length, '0'), data);
          const pad = (512 - (data.length % 512)) % 512;
          if (pad) chunks.push(Buffer.alloc(pad, 0));
        }
      }
    };
    walk(dir, 'model');
    chunks.push(Buffer.alloc(1024, 0));
    fs.writeFileSync(out, zlib.gzipSync(Buffer.concat(chunks), { level: 6 }));
    return out;
  }
  /** 读 tar.gz 为 Buffer 交渲染进程 WASM 加载。 */
  tarGzBuffer(lang) {
    const f = this.ensureTarGz(lang);
    return f ? fs.readFileSync(f) : null;
  }
  deleteAll() {
    let freed = 0;
    for (const e of fs.readdirSync(this.root)) {
      const p = path.join(this.root, e);
      freed += fs.statSync(p).isDirectory() ? this.dirSize(p) : fs.statSync(p).size;
      fs.rmSync(p, { recursive: true, force: true });
    }
    return `已删除全部语音模型，释放约 ${Math.round(freed / 1048576)}MB`;
  }
}
module.exports = { ModelManager, SPECS, langFor };
