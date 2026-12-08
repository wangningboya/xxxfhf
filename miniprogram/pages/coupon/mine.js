const { request } = require('../../utils/request');

/**
 * 我的优惠券（F-L08 / 优惠券需求 6.2）。
 *
 * 三个页签：未使用（含「使用中」）/ 已使用 / 已过期。
 * 一次请求拿全三页签 —— 券的张量级是几十张，不是几万张，切成三个接口只会让
 * 切页签变成三次往返，而切换本来就该是即时的。
 *
 * 「还有几天过期」由服务端给出天数（`daysLeft`），页面只负责措辞：
 * 天数存成字段就要维护，而它本来每一秒都在变。
 */
const TABS = [
  { key: 'UNUSED', label: '未使用' },
  { key: 'USED', label: '已使用' },
  { key: 'EXPIRED', label: '已过期' },
];

/** 天数 → 文案。3 天内才提示，平时不打扰 */
function expireHint(daysLeft) {
  if (daysLeft === null || daysLeft === undefined) {
    return '';
  }
  if (daysLeft <= 0) {
    return '今天到期';
  }
  return daysLeft <= 3 ? '还有 ' + daysLeft + ' 天过期' : '';
}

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
    // 未生效的券：提示「哪天生效」而不是「还有几天过期」—— 用户此刻关心的是前者
    const notYet = tab === 'UNUSED' && row.effective === false;
    return {
      ...row,
      statusText: statusText(row, tab),
      hintText: tab === 'UNUSED' && !notYet ? expireHint(row.daysLeft) : '',
      effectText: notYet && row.startAt ? String(row.startAt).slice(0, 10) + ' 生效' : '',
      expireText: row.expireAt ? String(row.expireAt).slice(0, 10) : '',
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
    return request({ url: '/coupon/mine' })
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
