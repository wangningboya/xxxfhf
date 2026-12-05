const { request } = require('./request');

/**
 * 商家端地址表单的校验与四个提交动作（v3.82）。
 *
 * 为什么抽出来：「用户与地址」页（按用户展开）与「地址审核」页（跨用户队列）
 * 都要改地址、都要切状态。两处各写一份 11 位正则和四个接口地址，
 * 总有一次只改了其中一边 —— 那之后就只剩「哪边才对」的争论。
 *
 * 这里只放**前端能独立判断**的部分：服务端仍会再校验一次（含区域是否存在 / 是否停用、
 * 手机号规范化、内容安全），前端拦截只为省一次来回，不是权威。
 */

/** 与服务端 PhoneValidator 同一条正则：1[3-9] 开头、11 位 */
const PHONE_RE = /^1[3-9]\d{9}$/;

/**
 * 表单必填校验。返回第一条错误文案，全部通过返回空串。
 *
 * @param {object} form regionId / contactName / phone / detail
 * @returns {string}
 */
function validate(form) {
  if (!form) {
    return '表单为空';
  }
  if (!form.regionId) {
    return '请选择区域';
  }
  if (!form.contactName || !form.contactName.trim()) {
    return '请填写联系人';
  }
  if (!form.phone || !PHONE_RE.test(form.phone.trim())) {
    return '手机号必填，11 位（1[3-9] 开头）';
  }
  if (!form.detail || !form.detail.trim()) {
    return '请填写详细地址';
  }
  return '';
}

/** 商家录入 / 修改地址：直接落 active（代客维护不受审核流程约束） */
function save(form) {
  return request({ url: '/admin/address/save', method: 'POST', data: form });
}

/**
 * 审核状态流转：active 通过 / rejected 驳回（原因必填）/ pending 收回。
 *
 * 驳回原因由调用方保证非空 —— 服务端同样会拒，但那已经是第二次往返了。
 */
function setStatus(addressId, status, reason) {
  return request({
    url: '/admin/address/status',
    method: 'POST',
    data: { addressId, status, reason: reason || null },
  });
}

/** 启用 / 停用（N-44）：与审核状态正交，不动 status */
function setEnabled(addressId, enabled, reason) {
  return request({
    url: '/admin/address/enabled',
    method: 'POST',
    data: { addressId, enabled, reason: reason || null },
  });
}

/** 删除。历史订单存的是地址快照，删地址不影响已下的单 */
function remove(addressId) {
  return request({ url: '/admin/address/delete', method: 'POST', data: { addressId } });
}

/** 「提交时间」显示成 `YYYY-MM-DD HH:mm`：接口给的是 `2026-12-05T08:12:07` */
function formatTime(value) {
  return (value || '').replace('T', ' ').slice(0, 16);
}

module.exports = {
  PHONE_RE,
  validate,
  save,
  setStatus,
  setEnabled,
  remove,
  formatTime,
};
