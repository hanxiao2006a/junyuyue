'use strict';
/* 字幕悬浮窗：经 preload 桥接收主进程字幕与设置（字号/透明度/原文行/主题色）。 */
if (window.junyuyueOverlay) {
  window.junyuyueOverlay.onSubtitle(({ original, translated }) => {
    document.getElementById('original').textContent = original || '';
    document.getElementById('translated').textContent = translated || '';
  });
  window.junyuyueOverlay.onSettings(s => {
    document.documentElement.style.setProperty('--font', `${s.fontSize}px`);
    document.documentElement.style.setProperty('--opacity', s.opacity);
    document.documentElement.style.setProperty('--accent', s.color);
    document.getElementById('original').style.display = s.showOriginal ? '' : 'none';
  });
}
