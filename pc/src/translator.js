'use strict';
/** 翻译引擎（与安卓 Engine.kt 对齐思路）：
 *  本地模式（默认）：离线词典命中 → 本机大模型（Ollama 等，设置填了才用）
 *                    → Google 免费 → MyMemory 免费兜底（失败不硬报错，逐个试）。
 *  线上模式：大模型 API（设置选 llm 且填 Key）→ Google → MyMemory → 离线词典。
 *  诚实标注：PC 没有安卓 ML Kit 离线翻译；没装本机大模型时「本地」最终会走
 *  免费线上引擎兜底，结果里 engineUsed 会写明实际用的引擎，不冒充离线。 */
const { OFFLINE_DICT } = require('./shared-data');

async function fetchText(url, opts, timeoutMs = 20000) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { ...opts, signal: ctrl.signal });
    const text = await res.text();
    if (!res.ok) throw new Error(`HTTP ${res.status}：${text.slice(0, 160)}`);
    return text;
  } finally { clearTimeout(timer); }
}

function dictLookup(text, to) {
  if (to !== 'zh-CN' && to !== 'zh') return '';
  const key = text.trim().toLowerCase().replace(/[.!?。！？]+$/, '');
  return OFFLINE_DICT[key] || OFFLINE_DICT[text.trim()] || '';
}

async function google(text, from, to) {
  const url = 'https://translate.googleapis.com/translate_a/single?client=gtx' +
    `&sl=${encodeURIComponent(from)}&tl=${encodeURIComponent(to)}&dt=t&q=${encodeURIComponent(text)}`;
  const arr = JSON.parse(await fetchText(url));
  const out = (arr[0] || []).map(seg => seg[0] || '').join('');
  if (!out) throw new Error('Google 无结果');
  return out;
}

async function myMemory(text, from, to) {
  const src = from === 'auto' ? 'en' : from;
  const pair = `${src}|${to}`;
  const url = `https://api.mymemory.translated.net/get?q=${encodeURIComponent(text)}&langpair=${encodeURIComponent(pair)}`;
  const obj = JSON.parse(await fetchText(url));
  const out = obj && obj.responseData && obj.responseData.translatedText || '';
  if (!out || out.includes('MYMEMORY WARNING') || out.includes('QUERY LENGTH LIMIT')) {
    throw new Error('MyMemory 免费额度已用完');
  }
  return out;
}

async function llmChat(base, model, key, text, from, to) {
  const prompt = `把下面文本从 ${from} 翻译成 ${to}，只输出译文，不要解释：\n${text}`;
  const body = JSON.stringify({
    model, temperature: 0.2,
    messages: [{ role: 'user', content: prompt }],
  });
  const headers = { 'Content-Type': 'application/json' };
  if (key) headers.Authorization = `Bearer ${key}`;
  const raw = await fetchText(`${base.replace(/\/$/, '')}/chat/completions`,
    { method: 'POST', headers, body }, 60000);
  const obj = JSON.parse(raw);
  const out = obj.choices && obj.choices[0] && obj.choices[0].message &&
    obj.choices[0].message.content || '';
  if (!out.trim()) throw new Error('大模型无结果');
  return out.trim();
}

/** modeOverride: API/MCP 临时指定 local/online，不改用户设置（同安卓）。 */
async function translateMode(text, from, to, settings, modeOverride) {
  const t = String(text || '').trim();
  if (!t) return { translated: '', engineUsed: '空文本', mode: modeOverride || settings.modelMode };
  const mode = modeOverride || settings.modelMode || 'local';
  const steps = [];
  if (mode === 'online') {
    if (settings.engine === 'llm' && settings.llmKey) {
      steps.push(['线上大模型', () => llmChat(settings.llmBase, settings.llmModel, settings.llmKey, t, from, to)]);
    }
    steps.push(['Google免费', () => google(t, from, to)]);
    steps.push(['MyMemory免费', () => myMemory(t, from, to)]);
    steps.push(['离线词典', async () => dictLookup(t, to) || (() => { throw new Error('词典未收录'); })()]);
  } else {
    steps.push(['离线词典', async () => dictLookup(t, to) || (() => { throw new Error('词典未收录'); })()]);
    if (settings.localLlmModel) {
      steps.push(['本机大模型', () => llmChat(settings.localLlmBase, settings.localLlmModel, '', t, from, to)]);
    }
    steps.push(['Google免费兜底', () => google(t, from, to)]);
    steps.push(['MyMemory免费兜底', () => myMemory(t, from, to)]);
  }
  const errors = [];
  for (const [name, fn] of steps) {
    try {
      const out = await fn();
      if (out && out.trim()) return { translated: out.trim(), engineUsed: name, mode };
      errors.push(`${name} 无结果`);
    } catch (e) { errors.push(`${name}：${e.message}`); }
  }
  throw new Error(`全部引擎失败（${errors.join('；')}）。请检查网络，或在设置切到线上模式/填本机大模型后重试`);
}

module.exports = { translateMode };
