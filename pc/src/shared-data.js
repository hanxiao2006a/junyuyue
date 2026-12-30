'use strict';
/** 君语悦 PC 版共享数据：语言 / 12 色 / 12 音效名 / 分享平台 / 快捷键 / 离线词典兜底。
 *  与安卓版 v1.0.8 对齐（颜色色值、音效名、14 语言、13 分享平台）。 */

const LANGUAGES = [
  { code: 'auto', label: '自动检测' },
  { code: 'zh-CN', label: '中文' },
  { code: 'en', label: '英语' },
  { code: 'ja', label: '日语' },
  { code: 'ko', label: '韩语' },
  { code: 'fr', label: '法语' },
  { code: 'de', label: '德语' },
  { code: 'es', label: '西班牙语' },
  { code: 'ru', label: '俄语' },
  { code: 'it', label: '意大利语' },
  { code: 'pt', label: '葡萄牙语' },
  { code: 'ar', label: '阿拉伯语' },
  { code: 'th', label: '泰语' },
  { code: 'vi', label: '越南语' },
];

const BUTTON_COLORS = [
  { name: '蓝紫', hex: '#6558D3' }, { name: '天蓝', hex: '#1E88E5' },
  { name: '青绿', hex: '#00A896' }, { name: '翠绿', hex: '#2EAB66' },
  { name: '金黄', hex: '#F2A900' }, { name: '橙色', hex: '#F06423' },
  { name: '中国红', hex: '#D93A2B' }, { name: '玫红', hex: '#E91E63' },
  { name: '粉色', hex: '#FF7BAC' }, { name: '紫色', hex: '#8E44AD' },
  { name: '深蓝', hex: '#283593' }, { name: '墨灰', hex: '#455A64' },
];

const CLICK_SOUNDS = ['清脆', '金币', '木鱼', '水滴', '铃铛', '鼓点',
  '电音', '气泡', '叮咚', '风铃', '按键', '成功'];

/** 一键分享 13 平台。PC 网页端没有个人发布 API，诚实标注每家真实做法：
 *  能开网页发布页的复制文案+打开页面；只能手机 App 发的复制文案+说明。 */
const SHARE_PLATFORMS = [
  { name: '微信', url: 'https://mp.weixin.qq.com/', note: '复制文案，打开微信公众平台粘贴发布；个人微信请在手机粘贴发送' },
  { name: 'QQ', url: 'https://qzone.qq.com/', note: '复制文案，打开 QQ 空间粘贴发布' },
  { name: '今日头条', url: 'https://mp.toutiao.com/', note: '复制文案，打开头条号后台粘贴发布' },
  { name: '抖音', url: 'https://creator.douyin.com/', note: '复制文案，打开抖音创作者中心粘贴' },
  { name: '快手', url: 'https://cp.kuaishou.com/', note: '复制文案，打开快手创作者平台粘贴' },
  { name: '视频号', url: 'https://channels.weixin.qq.com/', note: '复制文案，打开视频号助手粘贴' },
  { name: '小红书', url: 'https://creator.xiaohongshu.com/', note: '复制文案，打开小红书创作服务平台粘贴' },
  { name: '百度网盘', url: 'https://pan.baidu.com/', note: '复制文案，打开百度网盘；文件请在网盘里手动上传分享' },
  { name: '微云', url: 'https://www.weiyun.com/', note: '复制文案，打开微云；文件请手动上传分享' },
  { name: '阿里云盘', url: 'https://www.aliyundrive.com/', note: '复制文案，打开阿里云盘；文件请手动上传分享' },
  { name: '夸克网盘', url: 'https://pan.quark.cn/', note: '复制文案，打开夸克网盘；文件请手动上传分享' },
  { name: '迅雷网盘', url: 'https://pan.xunlei.com/', note: '复制文案，打开迅雷网盘；文件请手动上传分享' },
  { name: '115网盘', url: 'https://115.com/', note: '复制文案，打开 115 网盘；文件请手动上传分享' },
];

const SHORTCUTS = [
  { keys: 'Ctrl+Alt+J', action: '显示 / 隐藏君语悦主窗口（全局）', scope: '全局' },
  { keys: 'Ctrl+Alt+T', action: '翻译剪贴板文字，结果进主窗口+字幕悬浮窗（全局）', scope: '全局' },
  { keys: 'Ctrl+Alt+O', action: '截屏框选 OCR 识别（全局）', scope: '全局' },
  { keys: 'Ctrl+Alt+S', action: '显示 / 隐藏字幕悬浮窗（全局）', scope: '全局' },
  { keys: 'Ctrl+Alt+V', action: '开始 / 停止语音字幕（全局）', scope: '全局' },
  { keys: 'Ctrl+Enter', action: '文本翻译页：立即翻译', scope: '窗口内' },
  { keys: 'Ctrl+1 ~ Ctrl+8', action: '切换 8 个页面（首页/文本/OCR/语音/历史/设置/API/帮助）', scope: '窗口内' },
  { keys: 'Ctrl+Shift+C', action: '复制当前译文', scope: '窗口内' },
  { keys: 'Ctrl+Shift+F', action: '收藏当前翻译', scope: '窗口内' },
  { keys: 'Esc', action: '关闭弹窗 / 取消截屏框选', scope: '窗口内' },
];

/** 离线词典兜底：只收高频短句，命中才用并明确标注「离线词典」，
 *  不冒充完整离线翻译。完整本地翻译请在设置填本机大模型（Ollama 等）。 */
const OFFLINE_DICT = {
  'hello': '你好', 'hi': '你好', 'thank you': '谢谢', 'thanks': '谢谢',
  'good morning': '早上好', 'good night': '晚安', 'goodbye': '再见',
  'yes': '是的', 'no': '不是', 'ok': '好的', 'sorry': '对不起',
  'please': '请', 'excuse me': '打扰一下', 'how are you': '你好吗',
  'i love you': '我爱你', 'what is your name': '你叫什么名字',
  'where are you': '你在哪里', 'lets go': '我们走吧', "let's go": '我们走吧',
  'wait': '等一下', 'help me': '帮帮我', 'i dont know': '我不知道',
  "i don't know": '我不知道', 'be careful': '小心', 'come on': '快来',
  'こんにちは': '你好', 'ありがとう': '谢谢', 'ありがとうございます': '非常感谢',
  'おはよう': '早上好', 'おやすみ': '晚安', 'さようなら': '再见',
  'すみません': '对不起/打扰一下', 'はい': '是的', 'いいえ': '不是',
  '大丈夫': '没关系/没事', '頑張って': '加油', '行こう': '走吧',
  '待って': '等一下', '助けて': '救命/帮帮我', '分からない': '我不知道',
  '사랑해': '我爱你', '감사합니다': '谢谢', '안녕하세요': '你好',
};

module.exports = { LANGUAGES, BUTTON_COLORS, CLICK_SOUNDS, SHARE_PLATFORMS, SHORTCUTS, OFFLINE_DICT };
