/**
 * 小程序版本更新提示。
 *
 * 微信的更新机制里有三件事是反直觉的，本模块的所有取舍都由它们推出来：
 *
 * 1. 检查更新只在**冷启动**发生，且由微信触发 —— 没有「主动检查更新」的 API。
 *    所以只能挂在 `App.onLaunch` 上，写在 `onShow` 里做任何事都无效。
 * 2. `applyUpdate()` 只应用**已经下载完**的包，它不发起下载。
 *    没有待应用的包时调用它什么都不发生（不跳页、不回调、不报错）。
 * 3. 下载完成后**本次启动仍跑旧包**，要下一次冷启动才换成新包 ——
 *    这就是「让用户退出重进」经常要退两次的原因。
 *
 * 因此本模块只做一件事：在新包「已经躺在手机里但还没启用」的那段时间，
 * 把用户叫过来按一下开关。它不保证「所有人都是最新版」（那件事在技术上不成立，
 * 见需求文档 D-56），也不做强制更新、不拦任何请求。
 */

const privacy = require('./privacy');

const TITLE = '有新版本';
/** 要说清「重启才生效」：不说的话，用户会以为点了就只是关掉一个提示 */
const CONTENT = '更新已下载完成，重启小程序后生效。';

/**
 * 正在填东西的页面：这些页面上一弹窗，用户一点「立即重启」，他填的内容就没了。
 * 宁可不提示（包已下载好，下次冷启动还会再触发），也不要在他填到一半时打断。
 * 只做前缀匹配，不必写全四段路径。
 */
const EDITING_PAGES = [
  'pages/cart/index',
  'pages/order/confirm',
  'pages/address/edit',
  'pages/merchant/proxy-order',
  'pages/merchant/combo-edit',
];

/**
 * 当前是否停在「会丢输入」的页面。
 *
 * 用 `getCurrentPages()` 取栈顶而不是页面主动上报：上报要在每个编辑页加代码，
 * 加漏一个就静默失效；取栈顶是默认安全的。
 */
function isEditing() {
  const pages = getCurrentPages();
  if (!pages || !pages.length) {
    return false;
  }
  const route = pages[pages.length - 1].route || '';
  return EDITING_PAGES.some((p) => route.indexOf(p) === 0);
}

/**
 * 注册更新监听。只在 `App.onLaunch` 里调用一次。
 *
 * 全程 try：低版本基础库没有 `getUpdateManager`，而启动期抛异常会导致整包白屏 ——
 * 一个「提示更新」的功能不值得这个风险。
 */
function watchUpdate() {
  if (!wx.getUpdateManager) {
    return;
  }

  let manager;
  try {
    manager = wx.getUpdateManager();
  } catch (e) {
    console.warn('[更新] 获取更新管理器失败', e);
    return;
  }

  // 只在真机上有输出，开发者工具不实现这套 API —— 排查「到底查没查到新版本」全靠这行
  manager.onCheckForUpdate((res) => {
    console.log('[更新] 冷启动检查更新：' + (res.hasUpdate ? '有新版本' : '已是最新'));
  });

  manager.onUpdateReady(() => {
    // 隐私弹窗优先级更高：还没同意隐私政策时它可能正停在屏幕上，
    // 这时再弹一个 modal 会把它顶掉。那个闸门一旦被顶掉，
    // 用户之后所有「收集动作」都会被拦 —— 比「晚一版更新」严重得多。
    // 放弃这次提示是安全的：包已经下载好了，下次冷启动会再触发。
    if (!privacy.hasAgreed()) {
      console.log('[更新] 隐私未同意，本次不提示更新');
      return;
    }

    if (isEditing()) {
      console.log('[更新] 用户正在填单，本次不提示更新');
      return;
    }

    wx.showModal({
      title: TITLE,
      content: CONTENT,
      confirmText: '立即重启',
      cancelText: '稍后',
      success: (res) => {
        if (res.confirm) {
          // 会重启小程序：onLaunch 重跑、页面栈清空。
          // 上面的 isEditing 就是为这一步兜的，别绕过它直接调。
          manager.applyUpdate();
        }
      },
    });
  });

  // 下载失败不打扰用户：多数是弱网，下次冷启动微信会自己重试
  manager.onUpdateFailed(() => {
    console.warn('[更新] 新版本下载失败，下次冷启动重试');
  });
}

module.exports = { watchUpdate };
