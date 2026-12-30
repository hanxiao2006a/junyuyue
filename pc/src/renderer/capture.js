'use strict';
/* 截屏框选：全屏显示截图，拖框选区，裁剪后把图片送回主进程 OCR。 */
let img = null, startX = 0, startY = 0, dragging = false;
const sel = document.getElementById('sel');
const shot = document.getElementById('shot');

window.junyuyueCapture.onImage(dataUrl => {
  shot.src = dataUrl;
  img = new Image();
  img.src = dataUrl;
});
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') window.junyuyueCapture.cancel();
});
document.addEventListener('mousedown', e => {
  dragging = true; startX = e.clientX; startY = e.clientY;
  sel.style.display = 'block';
  sel.style.left = `${startX}px`; sel.style.top = `${startY}px`;
  sel.style.width = '0'; sel.style.height = '0';
});
document.addEventListener('mousemove', e => {
  if (!dragging) return;
  const x = Math.min(startX, e.clientX), y = Math.min(startY, e.clientY);
  sel.style.left = `${x}px`; sel.style.top = `${y}px`;
  sel.style.width = `${Math.abs(e.clientX - startX)}px`;
  sel.style.height = `${Math.abs(e.clientY - startY)}px`;
});
document.addEventListener('mouseup', e => {
  if (!dragging) return;
  dragging = false;
  const x = Math.min(startX, e.clientX), y = Math.min(startY, e.clientY);
  const w = Math.abs(e.clientX - startX), h = Math.abs(e.clientY - startY);
  if (w < 12 || h < 12 || !img || !img.naturalWidth) {
    window.junyuyueCapture.cancel();
    return;
  }
  const scaleX = img.naturalWidth / window.innerWidth;
  const scaleY = img.naturalHeight / window.innerHeight;
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(w * scaleX);
  canvas.height = Math.round(h * scaleY);
  const ctx = canvas.getContext('2d');
  ctx.drawImage(img, x * scaleX, y * scaleY, w * scaleX, h * scaleY,
    0, 0, canvas.width, canvas.height);
  window.junyuyueCapture.selected(canvas.toDataURL('image/png'));
});
