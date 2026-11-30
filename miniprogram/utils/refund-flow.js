const payMethod = require('./pay-method');

/**
 * 退款四步（P0-3）：金额 → 方式 → 原因 → 备注。
 *
 * <p>抽成公共模块，是因为订单详情和退款台账两处都要走这一串弹窗。
 * 各写一份的结果是：小程序某次只改了其中一边，另一边提交的退款缺方式，
 * 后端直接 400 —— 而那时用户正站在顾客面前退钱。
 *
 * <p>方式走字典（{@link payMethod}），原因与后端 `RefundReason` 一一对应：
 * 原因不像方式那样允许商家自定义，它是统计口径，多一个「其它说法」就统计不出来。
 *
 * 全部取消时 reject `{ cancelled: true }`，调用方据此不弹错误提示。
 */

/** 与后端 com.xxxfhf.meal.order.domain.RefundReason 保持一致，改一处就是改两处 */
const REASONS = [
  { code: 'cancel', label: '订单取消' },
  { code: 'undelivered', label: '漏送少送' },
  { code: 'quality', label: '质量问题' },
  { code: 'duplicate', label: '重复付款' },
  { code: 'other', label: '其他' },
];

function cancelled() {
  return { cancelled: true };
}

/**
 * 走完四步。
 *
 * @param {number} totalCent 订单合计（分），作为金额默认值与上限
 * @returns {Promise<{amount:number, method:string, reason:string, remark:string|null}>}
 */
function run(totalCent) {
  const total = Number(totalCent || 0);
  const defText = (total / 100).toFixed(2);

  return askAmount(defText, total)
    .then((amount) => askMethod().then((method) => ({ amount, method })))
    .then((acc) => askReason().then((reason) => Object.assign(acc, { reason })))
    .then((acc) => askRemark().then((remark) => Object.assign(acc, { remark })));
}

/** 第一步：退多少。默认全额，允许改成部分退（少送一份、扣掉配送费） */
function askAmount(defText, total) {
  return new Promise((resolve, reject) => {
    wx.showModal({
      title: '退款金额（元）',
      editable: true,
      content: defText,
      placeholderText: '实际退给顾客的金额',
      success: (res) => {
        if (!res.confirm) {
          reject(cancelled());
          return;
        }
        const raw = (res.content || '').trim() || defText;
        const value = Number(raw);
        if (!isFinite(value) || value <= 0) {
          wx.showToast({ title: '退款金额必须大于 0', icon: 'none' });
          reject(cancelled());
          return;
        }
        const cent = Math.round(value * 100);
        if (total > 0 && cent > total) {
          wx.showToast({ title: '不能超过订单合计', icon: 'none' });
          reject(cancelled());
          return;
        }
        resolve(cent);
      },
      fail: () => reject(cancelled()),
    });
  });
}

/** 第二步：钱从哪个口袋出去 */
function askMethod() {
  return payMethod.pick();
}

/** 第三步：为什么退 */
function askReason() {
  return new Promise((resolve, reject) => {
    wx.showActionSheet({
      itemList: REASONS.map((item) => item.label),
      success: (res) => resolve(REASONS[res.tapIndex].code),
      fail: () => reject(cancelled()),
    });
  });
}

/** 第四步：备注（选填）。点「不填」照样往下走 */
function askRemark() {
  return new Promise((resolve, reject) => {
    wx.showModal({
      title: '退款备注（选填）',
      editable: true,
      placeholderText: '退到哪个账户、为什么少退',
      cancelText: '不填',
      confirmText: '确认退款',
      success: (res) => {
        const remark = res.confirm ? (res.content || '').trim() : '';
        resolve(remark || null);
      },
      fail: () => reject(cancelled()),
    });
  });
}

module.exports = { run, REASONS };
