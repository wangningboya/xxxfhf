const { request } = require('../../utils/request');
const { couponExpireHint, couponExpireUrgent, couponExpireText, couponStartText } = require('../../utils/format');

/**
 * 我的优惠券（F-L08 / 优惠券需求 6.2）。
 *
 * 三个页签：未使用（含「使用中」）/ 已使用 / 已过期。
 * 一次请求拿全三页签 —— 券的张量级是几十张，不是几万张，切成三个接口只会让
 * 切页签变成三次往返，而切换本来就该是即时的。
 *
 * 「还有几天过期 / 是不是今天」都在 `utils/format.js` 的 `couponExpireHint()`：
 * 服务端只给 `expireAt` 这个绝对时刻，不再下发天数与「是否今天」——
 * 同一件事算两遍，手机时钟偏几小时时两边就会各说一句。
 */
const TABS = [
  { key: 'UNUSED', label: '未使用' },
  { key: 'USED', label: '已使用' },
  { key: 'EXPIRED', label: '已过期' },
];

/**
 * 状态说明。
 *
 * `LOCKED` 必须显示成「使用中」，不能显示成「未使用」：它此刻确实用不了，
 * 而用户看到「未使用」却发现下单选不到，只会来问系统是不是坏了。
 *
 * `effective === false` 的券（还没到生效日）显示成「未生效」：它和「未使用」
 * 看起来一样、用起来不一样，混成一句话就是「我明明有券却说不能用」。
 */
function statusText(row, tab) {
  // 券状态枚举一律大写（与服务端同写法）；比较前统一转一次，两侧写法岔开时不至于全显示成「未使用」
  const state = row.status == null ? '' : String(row.status).toUpperCase();
  if (state === 'LOCKED') {
    return '使用中';
  }
  if (tab === 'USED') {
    return '已使用';
  }
  if (tab === 'EXPIRED') {
    return '已过期';
  }
  if (row.effective === false) {
    return '未生效';
  }
  return '未使用';
}

function decorate(rows, tab) {
  return (rows || []).map((row) => {
    const state = row.status == null ? '' : String(row.status).toUpperCase();
    // 使用中：券挂在某张未完成订单上，此刻用不了。底部给出这单的订单号 ——
    // 只写「使用中」而它又在「未使用」页签里，用户既不知道是哪一单，
    // 也不知道券还会不会回来（订单取消 / 超时会自动退回）
    const locked = tab === 'UNUSED' && state === 'LOCKED';
    // 未生效的券：提示「哪天生效」而不是「还有几天过期」—— 用户此刻关心的是前者
    const notYet = tab === 'UNUSED' && row.effective === false;
    return {
      ...row,
      statusText: statusText(row, tab),
      orderText: locked && row.orderNo ? '订单 ' + row.orderNo : '',
      hintText: locked
        ? '取消或超时自动退回'
        : (tab === 'UNUSED' && !notYet ? couponExpireHint(row.expireAt) : ''),
      // 剩余 < 30 分钟加粗（2.7.10 第 5 条）：判据与文案同源，别在 wxml 里再算一次
      hintUrgent: !locked && tab === 'UNUSED' && !notYet
        ? couponExpireUrgent(row.expireAt)
        : false,
      // 起点与终点都走「精度跟随数据」：固定期券的起点可以是 15:00:00，
      // 截到日期就成了「说某天生效、其实那天下午才生效」（v3.105 那个 bug 的同款）
      effectText: notYet && row.startAt ? couponStartText(row.startAt) : '',
      expireText: row.expireAt ? couponExpireText(row.expireAt) : '',
    };
  });
}

Page({
  data: {
    tabs: TABS,
    tab: 'UNUSED',
    all: { UNUSED: [], USED: [], EXPIRED: [] },
    list: [],
    loading: false,
  },

  onShow() {
    this.load();
  },

  onPullDownRefresh() {
    this.load().then(() => wx.stopPullDownRefresh());
  },

  load() {
    this.setData({ loading: true });
    return request({ url: '/coupon/v1/mine' })
      .then((data) => {
        // 接口字段名是 unused / used / expired（接口契约，小写），页面内部键用大写的枚举值
        const all = {
          UNUSED: decorate(data && data.unused, 'UNUSED'),
          USED: decorate(data && data.used, 'USED'),
          EXPIRED: decorate(data && data.expired, 'EXPIRED'),
        };
        this.setData({ all, list: all[this.data.tab] || [], loading: false });
      })
      .catch((err) => {
        this.setData({ loading: false });
        getApp().toastError(err);
      });
  },

  onSwitchTab(e) {
    const tab = e.currentTarget.dataset.key;
    this.setData({ tab, list: this.data.all[tab] || [] });
  },

  onGoOrder() {
    wx.switchTab({ url: '/pages/index/index' });
  },
});
