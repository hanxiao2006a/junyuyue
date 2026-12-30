'use strict';
/** 预加载桥：渲染进程只能通过这里调主进程，不开 nodeIntegration。 */
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('junyuyue', {
  getSettings: () => ipcRenderer.invoke('settings:get'),
  updateSettings: patch => ipcRenderer.invoke('settings:update', patch),
  getSharedData: () => ipcRenderer.invoke('data:shared'),
  translate: (text, from, to, mode) => ipcRenderer.invoke('translate', { text, from, to, mode }),
  ocrImage: dataUrl => ipcRenderer.invoke('ocr:image', dataUrl),
  ocrPickFile: () => ipcRenderer.invoke('ocr:pick-file'),
  ocrScreenshotRegion: () => ipcRenderer.invoke('ocr:screenshot-region'),
  ocrScreenshotFull: () => ipcRenderer.invoke('ocr:screenshot-full'),
  historyList: () => ipcRenderer.invoke('history:list'),
  historyAdd: item => ipcRenderer.invoke('history:add', item),
  historyToggleFavorite: id => ipcRenderer.invoke('history:toggle-favorite', id),
  historyRemove: id => ipcRenderer.invoke('history:remove', id),
  historyClear: onlyNonFavorite => ipcRenderer.invoke('history:clear', onlyNonFavorite),
  exportAnki: () => ipcRenderer.invoke('history:export-anki'),
  exportText: (name, content) => ipcRenderer.invoke('file:export-text', { name, content }),
  modelsStatus: () => ipcRenderer.invoke('models:status'),
  modelsDownload: specId => ipcRenderer.invoke('models:download', specId),
  modelsImport: () => ipcRenderer.invoke('models:import'),
  modelsDeleteAll: () => ipcRenderer.invoke('models:delete-all'),
  modelsTest: lang => ipcRenderer.invoke('models:test', lang),
  voiceStart: lang => ipcRenderer.invoke('voice:start', lang),
  voiceStop: () => ipcRenderer.invoke('voice:stop'),
  voiceFeed: arrayBuffer => ipcRenderer.send('voice:feed', arrayBuffer),
  overlayToggle: () => ipcRenderer.invoke('overlay:toggle'),
  overlayShow: (original, translated) => ipcRenderer.invoke('overlay:show', { original, translated }),
  overlayApplySettings: () => ipcRenderer.invoke('overlay:apply-settings'),
  apiStatus: () => ipcRenderer.invoke('api:status'),
  apiSetEnabled: on => ipcRenderer.invoke('api:set-enabled', on),
  apiResetToken: () => ipcRenderer.invoke('api:reset-token'),
  copyText: text => ipcRenderer.invoke('clipboard:copy', text),
  readClipboard: () => ipcRenderer.invoke('clipboard:read'),
  openExternal: url => ipcRenderer.invoke('shell:open-external', url),
  setAutostart: on => ipcRenderer.invoke('app:set-autostart', on),
  appInfo: () => ipcRenderer.invoke('app:info'),
  // 主进程 → 渲染进程事件
  onVoiceResult: cb => ipcRenderer.on('voice:result', (_e, data) => cb(data)),
  onModelProgress: cb => ipcRenderer.on('models:progress', (_e, data) => cb(data)),
  onOcrProgress: cb => ipcRenderer.on('ocr:progress', (_e, data) => cb(data)),
  onNavigate: cb => ipcRenderer.on('app:navigate', (_e, page) => cb(page)),
  onClipboardTranslate: cb => ipcRenderer.on('app:clipboard-translate', (_e, data) => cb(data)),
  onVoiceToggle: cb => ipcRenderer.on('app:voice-toggle', () => cb()),
  onOcrResult: cb => ipcRenderer.on('app:ocr-result', (_e, data) => cb(data)),
});

contextBridge.exposeInMainWorld('junyuyueOverlay', {
  onSubtitle: cb => ipcRenderer.on('overlay:subtitle', (_e, data) => cb(data)),
  onSettings: cb => ipcRenderer.on('overlay:settings', (_e, data) => cb(data)),
});

contextBridge.exposeInMainWorld('junyuyueCapture', {
  onImage: cb => ipcRenderer.on('capture:image', (_e, dataUrl) => cb(dataUrl)),
  selected: dataUrl => ipcRenderer.send('capture:selected', dataUrl),
  cancel: () => ipcRenderer.send('capture:cancel'),
});
