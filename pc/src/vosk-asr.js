'use strict';
/** Vosk 本地语音识别（WASM 路线，无原生模块）。
 *  原生 vosk 包依赖 ffi-napi@4.0.3（2021 停更），与 Electron 31 头文件
 *  不兼容，Windows runner 原生编译必挂。改用 vosk-browser@0.0.8
 *  （Apache-2.0，约 5.8MB，WASM+Web Worker）在渲染进程识别；
 *  主进程只负责把已下载模型打包成 tar.gz 交给渲染进程加载。
 *  这样构建零原生编译，Electron 版本不用降级。 */
class VoskAsr {
  constructor(models) {
    this.models = models;
    this.loadError = '';
  }
  available() { return true; } // WASM 随包分发，不依赖系统原生库
  /** 准备识别会话：校验模型已下载，返回 tar.gz Buffer 给渲染进程。 */
  start(lang) {
    const dir = this.models.installedDir(lang);
    if (!dir) {
      const name = lang === 'en' ? '英语' : lang === 'zh-CN' ? '中文' : '日文';
      throw new Error(`还没下载${name}离线语音模型，请先在语音页点下载（明示大小、带进度）`);
    }
    const buf = this.models.tarGzBuffer(lang);
    if (!buf) throw new Error('模型打包失败，请删除模型后重新下载');
    return { dir, modelBuffer: buf };
  }
  stop() { /* 识别在渲染进程 Worker，主进程无状态可释放 */ }
  /** 测试：模型存在且 tar.gz 可生成即通过，WASM 真加载在渲染进程做。 */
  test(lang) {
    const { dir, modelBuffer } = this.start(lang);
    return `模型包就绪：${dir}（tar.gz ${Math.round(modelBuffer.length / 1048576)}MB，WASM 加载在语音页验证）`;
  }
}
module.exports = { VoskAsr };
