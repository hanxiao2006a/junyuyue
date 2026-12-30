'use strict';
/** 开放 API + MCP 服务（与安卓 ApiService.kt 同规格）：
 *  端口固定 18765，局域网可访问，不做公网穿透；全部接口 Token 鉴权
 *  （Authorization: Bearer <Token> 或 X-API-Key），默认关闭（安全优先）。
 *  REST：GET /health、POST /translate、POST /ocr、GET /asr/status、GET /models
 *  MCP：POST /mcp，Streamable HTTP 无状态，JSON-RPC 2.0，协议 2025-03-26，
 *       工具 translate_text / ocr_image / list_models / health。
 *  安全：请求体上限 10MB、每 IP 每分钟 120 次限流、Token 不写日志、常量时间比较。 */
const http = require('http');
const os = require('os');
const crypto = require('crypto');

const PORT = 18765;
const MAX_BODY = 10 * 1024 * 1024;
const RATE_PER_MIN = 120;
const VERSION = '1.0.8';

function lanIp() {
  const ifaces = os.networkInterfaces();
  for (const list of Object.values(ifaces)) {
    for (const a of list || []) {
      if (a.family === 'IPv4' && !a.internal) return a.address;
    }
  }
  return '127.0.0.1';
}

class ApiServer {
  /** deps: { store, translate(text,from,to,engine)->{translated,mode}, ocr(base64)->text, models } */
  constructor(deps) {
    this.deps = deps;
    this.server = null;
    this.rate = new Map();
  }
  get running() { return !!this.server; }
  baseUrl() { return `http://${lanIp()}:${PORT}`; }
  start() {
    return new Promise((resolve, reject) => {
      if (this.server) return resolve(this.baseUrl());
      const srv = http.createServer((req, res) => this._handle(req, res));
      srv.once('error', e => {
        this.server = null;
        reject(new Error(e.code === 'EADDRINUSE'
          ? `端口 ${PORT} 已被占用（可能另一个君语悦/程序在用），关掉占用程序后重试`
          : `API 服务启动失败：${e.message}`));
      });
      srv.listen(PORT, '0.0.0.0', () => { this.server = srv; resolve(this.baseUrl()); });
    });
  }
  stop() {
    return new Promise(resolve => {
      if (!this.server) return resolve();
      const srv = this.server;
      this.server = null;
      srv.close(() => resolve());
    });
  }
  _rateOk(ip) {
    const now = Date.now();
    const list = (this.rate.get(ip) || []).filter(t => now - t <= 60000);
    if (list.length >= RATE_PER_MIN) { this.rate.set(ip, list); return false; }
    list.push(now);
    this.rate.set(ip, list);
    return true;
  }
  _authorized(req) {
    const expected = this.deps.store.getSettings().apiToken;
    const auth = req.headers.authorization || '';
    const got = auth.startsWith('Bearer ') ? auth.slice(7).trim()
      : (req.headers['x-api-key'] || '').trim();
    if (!got || !expected) return false;
    const a = Buffer.from(got), b = Buffer.from(expected);
    return a.length === b.length && crypto.timingSafeEqual(a, b);
  }
  _send(res, code, obj) {
    const body = obj == null ? '' : JSON.stringify(obj);
    res.writeHead(code, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body),
      Connection: 'close',
    });
    res.end(body);
  }
  _handle(req, res) {
    const ip = req.socket.remoteAddress || '?';
    const chunks = [];
    let size = 0;
    req.on('data', c => {
      size += c.length;
      if (size > MAX_BODY) {
        this._send(res, 413, { error: '请求体超过10MB上限' });
        req.destroy();
        return;
      }
      chunks.push(c);
    });
    req.on('end', async () => {
      if (res.writableEnded) return;
      try {
        if (!this._rateOk(ip)) return this._send(res, 429, { error: '请求太频繁，每分钟上限120次' });
        if (!this._authorized(req)) {
          return this._send(res, 401, { error: 'Token不对或没带Token（Authorization: Bearer <Token>）' });
        }
        const url = new URL(req.url, 'http://localhost');
        const body = Buffer.concat(chunks).toString('utf8');
        await this._route(req.method, url.pathname, body, res);
      } catch (e) {
        if (!res.writableEnded) this._send(res, 500, { error: `服务器错误：${e.message}` });
      }
    });
    req.on('error', () => { /* 客户端断开，忽略 */ });
  }
  _health() {
    return { ok: true, app: '君语悦', version: VERSION, port: PORT,
      modelMode: this.deps.store.getSettings().modelMode };
  }
  async _route(method, pathName, body, res) {
    if (method === 'GET' && pathName === '/health') return this._send(res, 200, this._health());
    if (method === 'GET' && pathName === '/asr/status') return this._send(res, 200, this.deps.models.status());
    if (method === 'GET' && pathName === '/models') return this._send(res, 200, { models: this.deps.models.list() });
    if (method === 'POST' && pathName === '/translate') {
      const req = JSON.parse(body || '{}');
      if (!req.text || !String(req.text).trim()) return this._send(res, 400, { error: '缺参数 text' });
      const from = req.from || 'auto', to = req.to || 'zh-CN';
      const engine = req.engine === 'online' ? 'online' : req.engine === 'local' ? 'local' : '';
      const out = await this.deps.translate(String(req.text), from, to, engine || null);
      return this._send(res, 200, {
        text: String(req.text), translated: out.translated, from, to,
        engine: engine || this.deps.store.getSettings().modelMode,
        engineUsed: out.engineUsed,
      });
    }
    if (method === 'POST' && pathName === '/ocr') {
      const req = JSON.parse(body || '{}');
      if (!req.image_base64) return this._send(res, 400, { error: '缺参数 image_base64' });
      const text = await this.deps.ocr(String(req.image_base64));
      const result = { text };
      if (req.translate && text) {
        const engine = req.engine === 'online' ? 'online' : req.engine === 'local' ? 'local' : null;
        const out = await this.deps.translate(text, req.from || 'auto', req.to || 'zh-CN', engine);
        result.translated = out.translated;
      }
      return this._send(res, 200, result);
    }
    if (method === 'POST' && pathName === '/mcp') return this._handleMcp(body, res);
    return this._send(res, 404, { error: `没有这个接口：${method} ${pathName}` });
  }
  // ---- MCP over HTTP（Streamable HTTP 无状态，JSON-RPC 2.0） ----
  _rpcResult(id, result) { return { jsonrpc: '2.0', id: id === undefined ? null : id, result }; }
  _rpcError(id, code, message) { return { jsonrpc: '2.0', id: id === undefined ? null : id, error: { code, message } }; }
  _toolsList() {
    const str = description => ({ type: 'string', description });
    return [
      { name: 'translate_text', description: '翻译文本。engine=local本地（默认）/online线上',
        inputSchema: { type: 'object', required: ['text'], properties: {
          text: str('要翻译的文本'), from: str('源语言代码，如 en/ja/zh-CN/auto'),
          to: str('目标语言代码，如 zh-CN'), engine: str('local 或 online，可空') } } },
      { name: 'ocr_image', description: 'OCR识别图片文字，可选顺带翻译',
        inputSchema: { type: 'object', required: ['image_base64'], properties: {
          image_base64: str('图片的base64'),
          translate: { type: 'boolean', description: '是否顺带翻译' },
          from: str('源语言代码'), to: str('目标语言代码'), engine: str('local 或 online，可空') } } },
      { name: 'list_models', description: '列出离线语音模型及安装状态',
        inputSchema: { type: 'object', properties: {}, required: [] } },
      { name: 'health', description: '健康检查：版本、端口、当前模型模式',
        inputSchema: { type: 'object', properties: {}, required: [] } },
    ];
  }
  async _callTool(name, args) {
    if (name === 'translate_text') {
      if (!args.text || !String(args.text).trim()) throw new Error('缺参数 text');
      const engine = args.engine === 'online' ? 'online' : args.engine === 'local' ? 'local' : null;
      const out = await this.deps.translate(String(args.text), args.from || 'auto', args.to || 'zh-CN', engine);
      return { translated: out.translated, engineUsed: out.engineUsed };
    }
    if (name === 'ocr_image') {
      if (!args.image_base64) throw new Error('缺参数 image_base64');
      const text = await this.deps.ocr(String(args.image_base64));
      const o = { text };
      if (args.translate && text) {
        const engine = args.engine === 'online' ? 'online' : args.engine === 'local' ? 'local' : null;
        o.translated = (await this.deps.translate(text, args.from || 'auto', args.to || 'zh-CN', engine)).translated;
      }
      return o;
    }
    if (name === 'list_models') return { models: this.deps.models.list() };
    if (name === 'health') return this._health();
    throw new Error(`没有这个工具：${name}`);
  }
  async _handleMcp(body, res) {
    let req;
    try { req = JSON.parse(body || '{}'); } catch {
      return this._send(res, 400, this._rpcError(null, -32700, 'JSON解析失败'));
    }
    const id = 'id' in req ? req.id : null;
    const method = req.method || '';
    const params = req.params || {};
    if (method === 'initialize') {
      return this._send(res, 200, this._rpcResult(id, {
        protocolVersion: '2025-03-26',
        capabilities: { tools: { listChanged: false } },
        serverInfo: { name: 'junyuyue', version: VERSION },
      }));
    }
    if (method === 'notifications/initialized') return this._send(res, 202, null);
    if (method === 'ping') return this._send(res, 200, this._rpcResult(id, {}));
    if (method === 'tools/list') return this._send(res, 200, this._rpcResult(id, { tools: this._toolsList() }));
    if (method === 'tools/call') {
      try {
        const out = await this._callTool(params.name || '', params.arguments || {});
        return this._send(res, 200, this._rpcResult(id, {
          content: [{ type: 'text', text: JSON.stringify(out) }],
          structuredContent: out, isError: false,
        }));
      } catch (e) {
        return this._send(res, 200, this._rpcResult(id, {
          content: [{ type: 'text', text: `工具出错：${e.message}` }], isError: true,
        }));
      }
    }
    return this._send(res, 200, this._rpcError(id, -32601, `不支持的方法：${method}`));
  }
}
module.exports = { ApiServer, PORT, VERSION, lanIp };
