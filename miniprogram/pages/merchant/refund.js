const app = getApp();
const { request } = require('../../utils/request');
const { yuan, timeLabel } = require('../../utils/format');
const refundFlow = require('../../utils/refund-flow');
const refundHelp = require('../../utils/refund-help');

/**
 * 退款台账（P0-3 / FR-08）：小程序端只做三件事 —— 看、标记已退、提醒。
 *
 * <p>更正与导出只在网页后台：更正改的是账目历史，必须填原因、进审计，
 * 那是前台站着退钱的人不该顺手做掉的动作。
 *
 * <p>待退按「挂了多久」升序（服务端排的）：挂得最久的排最前，那才是要立刻处理的。
 * 页面不再算一遍天数，只认服务端给的 `pendingDays` / `overdue` ——
 * 两边各算一次，时区差一天就会让「逾期」这件事说不清。
 */
Page({
  data: {
    tab: 'refunding',
    list: [],
    total: 0,
    page: 1,
    pageSize: 20,
    loading: true,
    hasMore: true,
    busy: false,
  },

  onShow() {
    this.reload();
  },

  onPullDownRefresh() {
    this.reload(() => wx.stopPullDownRefresh());
  },

  onReachBottom() {
    if (!this.data.hasMore || this.data.loading) {
      return;
    }
    this.load(this.data.page + 1);
  },

  onSwitchTab(e) {
    const tab = e.currentTarget.dataset.tab;
    if (tab === this.data.tab) {
      return;
    }
    this.setData({ tab, list: [], total: 0, hasMore: true });
    this.reload();
  },

  reload(done) {
    this.setData({ page: 1, hasMore: true });
    this.load(1, done);
  },

  load(page, done) {
    this.setData({ loading: true });
    const url =
      '/admin/order/refunds?page=' + page
      + '&pageSize=' + this.data.pageSize
      + '&tab=' + this.data.tab;
    request({ url })
      .then((result) => {
        const rows = ((result && result.list) || []).map((row) => this.toRow(row));
        const list = page === 1 ? rows : this.data.list.concat(rows);
        const total = (result && result.total) || 0;
        this.setData({
          list,
          page,
          total,
          hasMore: list.length < total,
        });
      })
      .catch((err) => app.toastError(err))
      .then(() => {
        this.setData({ loading: false });
        if (done) {
          done();
        }
      });
  },

  /** 只做展示层换算，不参与任何金额加减 */
  toRow(row) {
    const pending = Number(row.pendingDays || 0);
    const refunded = row.payStatus === 'refunded';
    return Object.assign({}, row, {
      // 待退：应退 = 订单合计（还没退过）；已退：应退仍是合计，实退是 refundAmount
      totalText: yuan(row.totalAmount),
      // 有券的单：应退是券后价，摆出券名/原价，月底对账不拿菜单价当成少记了钱
      couponText: row.discountAmount > 0
        ? (row.couponName ? '券「' + row.couponName + '」' : '券') + ' −¥' + yuan(row.discountAmount)
        : '',
      originalText: row.discountAmount > 0 ? yuan(row.originalAmount) : '',
      refundText: row.refundAmount == null ? '' : yuan(row.refundAmount),
      diffText: row.diff ? yuan(row.diff) : '',
      // 挂了多久：当天叫「今天」，超过阈值的由服务端标 overdue
      pendingText: pending <= 0 ? '今天进入待退' : '已挂 ' + pending + ' 天',
      pendingClass: row.overdue ? 'late-red' : pending >= 1 ? 'late-warn' : 'late-ok',
      refundedText: refunded ? timeLabel(row.refundedAt) : '',
      // 少退了钱又没写备注：月底最容易被追问的那一行
      diffClass: row.diffUnexplained ? 'diff-warn' : '',
    });
  },

  onOpen(e) {
    const id = e.currentTarget.dataset.id;
    wx.navigateTo({ url: '/pages/merchant/order-detail?id=' + id });
  },

  /** 标记已退：金额 → 方式 → 原因 → 备注，四步与订单详情同一份实现 */
  onRefund(e) {
    const id = e.currentTarget.dataset.id;
    const row = this.data.list.filter((item) => item.orderId === id)[0];
    if (!row || this.data.busy) {
      return;
    }
    refundFlow
      .run(row.totalAmount)
      .then((result) => {
        this.setData({ busy: true });
        return request({
          url: '/admin/order/refund',
          method: 'POST',
          data: {
            orderId: id,
            refundAmount: result.amount,
            refundMethod: result.method,
            refundReason: result.reason,
            refundRemark: result.remark,
          },
        })
          .then(() => {
            wx.showToast({ title: '已标记退款', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err))
          .then(() => this.setData({ busy: false }));
      })
      .catch((err) => {
        // 中途点取消不是错误
        if (!err || !err.cancelled) {
          app.toastError(err);
        }
      });
  },

  /**
   * 撤销待退款（v3.70）：核实后钱其实没到账。
   *
   * 拒单时把「钱收到没有」点错了，这单才留在这里；只能标「标记已退」
   * 等于记一笔根本没发生的退款。原因必填，会发给顾客。
   */
  /** 同上：一页一个问号，讲清「标记已退」和「其实没收到」的区别 */
  onHelpRefundExit() {
    refundHelp.show();
  },

  onVoidRefunding(e) {
    const id = e.currentTarget.dataset.id;
    if (this.data.busy) {
      return;
    }
    wx.showModal({
      title: '撤销待退款',
      content: '',
      editable: true,
      placeholderText: '必填，例如：核对微信账单，没有这笔进账',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        const reason = (res.content || '').trim();
        if (!reason) {
          wx.showToast({ title: '请填写撤销原因', icon: 'none' });
          return;
        }
        this.setData({ busy: true });
        request({
          url: '/admin/order/refunding/cancel',
          method: 'POST',
          data: { orderId: id, reason },
        })
          .then(() => {
            wx.showToast({ title: '已撤销', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err))
          .then(() => this.setData({ busy: false }));
      },
    });
  },
});
