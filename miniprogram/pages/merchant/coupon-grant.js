const app = getApp();
const { request } = require('../../utils/request');

/**
 * 给一个人发券（F-L02 / 优惠券需求 7.2）。
 *
 * 小程序端只做「逐个发」：手机上勾 200 人不现实，批量发放留在网页后台。
 *
 * 两条口径决定了这个页面的形状：
 * - **只发「已审核通过」的账号**。待审核 / 已驳回 / 已停用的人都发不出去，服务端会逐人报错
 *   并列出名单；这里直接把列表筛成 approved，省得商家点了一圈才发现一半发不出去。
 * - **一次发放一个批次号**（`batchNo`）。同批同人只落一行，所以网络卡顿后重复点「发放」
 *   不会发出两张 —— 批次号在这个页面进入时生成一次，重试时复用。
 */
Page({
  data: {
    couponId: null,
    couponName: '',
    keyword: '',
    users: [],
    loading: false,
    /** 本次发放的批次号：进页面定一次，重试复用 */
    batchNo: '',
    /** 已发成功的用户 ID，用于把按钮变成「已发放」而不是让它可再点一次 */
    grantedIds: [],
    sending: false,
  },

  onLoad(query) {
    this.setData({
      // id 保持服务端字符串契约，不转 Number（严格比较会不等、长 id 会丢精度）
      couponId: query.id || '',
      couponName: decodeURIComponent(query.name || ''),
      batchNo: 'b' + Date.now() + Math.floor(Math.random() * 10000),
    });
    this.loadUsers();
  },

  loadUsers() {
    this.setData({ loading: true });
    const kw = encodeURIComponent(this.data.keyword || '');
    // 发券选人专用出口（v3.123），权限只要 coupon.manage。
    // 参数名是 auditStatus 不是 status：这个接口按「审核状态」筛，写错名字不会报错，
    // 只会静默返回全部用户，然后发券时一个个被服务端跳过
    request({
      url: '/admin/coupon/users?page=1&pageSize=50&keyword=' + kw
        + '&auditStatus=approved',
    })
      .then((page) => {
        const aduitText = (status) => {
          if (status === 'approved') {
            return '已通过';
          }
          if (status === 'pending') {
            return '待审核';
          }
          if (status === 'rejected') {
            return '已驳回';
          }
          return '已停用';
        };
        this.setData({
          users: ((page && page.list) || []).map((u) => ({
            ...u,
            auditText: aduitText(u.auditStatus),
            granted: this.data.grantedIds.indexOf(u.userId) >= 0,
          })),
          loading: false,
        });
      })
      .catch((err) => {
        this.setData({ loading: false });
        app.toastError(err);
      });
  },

  onKeyword(e) {
    this.setData({ keyword: e.detail.value || '' });
  },

  onSearch() {
    this.loadUsers();
  },

  onGrant(e) {
    if (this.data.sending) {
      return;
    }
    // userId 服务端按字符串下发，必须归一成字符串再比较，否则这里静默 return、发放按钮点了没反应
    const userId = String(e.currentTarget.dataset.id);
    const user = this.data.users.find((item) => String(item.userId) === userId);
    if (!user || user.granted) {
      return;
    }
    wx.showModal({
      title: '确认发放',
      content: '把「' + (this.data.couponName || '这张券') + '」发给 ' + (user.nickName || '该用户') + '？',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        this.send(userId);
      },
    });
  },

  send(userId) {
    this.setData({ sending: true });
    request({
      url: '/admin/coupon/' + this.data.couponId + '/grant',
      method: 'POST',
      data: { userIds: [userId], batchNo: this.data.batchNo },
    })
      .then((result) => {
        this.setData({ sending: false });
        const granted = (result && result.granted) || 0;
        if (granted > 0) {
          const grantedIds = this.data.grantedIds.concat([userId]);
          this.setData({
            grantedIds,
            users: this.data.users.map((item) => (item.userId === userId
              ? Object.assign({}, item, { granted: true })
              : item)),
          });
          wx.showToast({ title: '已发放', icon: 'success' });
          return;
        }
        // 服务端跳过的原因必须原样给商家看：只说「发放失败」，他只能再来问一遍
        const detail = (result && result.skippedDetail) || [];
        wx.showModal({
          title: '没有发出去',
          content: detail.length ? detail[0] : '这张券当前不可发放',
          showCancel: false,
        });
      })
      .catch((err) => {
        this.setData({ sending: false });
        app.toastError(err);
      });
  },
});
