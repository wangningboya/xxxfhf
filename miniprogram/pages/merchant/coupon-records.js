const app = getApp();
const { request } = require('../../utils/request');
const { yuan } = require('../../utils/format');

/**
 * 一张券的核销明细（F-L06 / F-L07）。
 *
 * 顶部四个数是这张券的「效果」：已发 / 已用 / 待用 / 让利额。
 * 只给「已发多少」看起来最像 KPI，但它回答不了「有没有人真的用了」——
 * 发 100 张用 0 张和发 100 张用 90 张，是两个完全不同的活动。
 *
 * 撤回只对「未使用」开放：使用中的正被订单占着，已用的撤回等于事后改账。
 */
const STATUS_FILTERS = [
  { key: '', label: '全部' },
  { key: 'UNUSED', label: '未使用' },
  { key: 'LOCKED', label: '使用中' },
  { key: 'USED', label: '已使用' },
  { key: 'EXPIRED', label: '已过期' },
  { key: 'REVOKED', label: '已撤回' },
];

function timeText(value) {
  return value ? String(value).replace('T', ' ').slice(0, 16) : '';
}

Page({
  data: {
    couponId: null,
    statusFilters: STATUS_FILTERS,
    status: '',
    stats: null,
    statsList: [],
    list: [],
    page: 1,
    pageSize: 20,
    total: 0,
    loading: false,
    finished: false,
    canManage: true,
  },

  onLoad(query) {
    const cached = wx.getStorageSync('meal_merchant') || {};
    const perms = cached.permissions;
    this.setData({
      couponId: query.id || '',
      canManage: !(perms && perms.indexOf('coupon.manage') < 0),
    });
    this.load(true);
  },

  onPullDownRefresh() {
    this.load(true).then(() => wx.stopPullDownRefresh());
  },

  onReachBottom() {
    if (this.data.finished || this.data.loading) {
      return;
    }
    this.load(false);
  },

  load(reset) {
    if (this.data.loading) {
      return Promise.resolve();
    }
    const page = reset ? 1 : this.data.page + 1;
    this.setData({ loading: true });
    const status = this.data.status ? '&status=' + this.data.status : '';
    return request({
      url: '/admin/coupon/' + this.data.couponId + '/records?page=' + page
        + '&pageSize=' + this.data.pageSize + status,
    })
      .then((data) => {
        const records = ((data && data.records && data.records.list) || []).map((row) => ({
          ...row,
          phoneText: row.phone || '无手机号',
          timeText: timeText(row.receivedAt),
          usedText: row.usedAt ? timeText(row.usedAt) : '',
          // 商家看的是精确时刻：这张券到底几点几分失效，对账时要能对上（用户端另有一套说法）
          expireText: timeText(row.expireAt),
          revocable: row.status != null && String(row.status).toUpperCase() === 'UNUSED',
        }));
        const stats = (data && data.stats) || null;
        this.setData({
          stats,
          statsList: stats
            ? [
                { label: '已发', value: String(stats.issued) },
                { label: '已用', value: String(stats.used) },
                { label: '待用', value: String(stats.unused + stats.locked) },
                { label: '让利', value: '¥' + yuan(stats.discountTotal) },
              ]
            : [],
          list: reset ? records : this.data.list.concat(records),
          page,
          total: (data && data.records && data.records.total) || 0,
          finished: records.length < this.data.pageSize,
          loading: false,
        });
      })
      .catch((err) => {
        this.setData({ loading: false });
        app.toastError(err);
      });
  },

  onStatus(e) {
    this.setData({ status: e.currentTarget.dataset.key });
    this.load(true);
  },

  onRevoke(e) {
    const itemId = String(e.currentTarget.dataset.id);
    wx.showModal({
      title: '撤回这张券？',
      content: '撤回后用户就看不到它了。原因只在内部记录，不会发给用户。',
      editable: true,
      placeholderText: '填写撤回原因（必填）',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        const reason = (res.content || '').trim();
        if (!reason) {
          wx.showToast({ title: '请填写撤回原因', icon: 'none' });
          return;
        }
        request({
          url: '/admin/coupon/revoke',
          method: 'POST',
          data: { itemId, reason },
        })
          .then(() => {
            wx.showToast({ title: '已撤回', icon: 'success' });
            this.load(true);
          })
          .catch((err) => app.toastError(err));
      },
    });
  },
});
