const app = getApp();
const { request } = require('../../utils/request');
const { yuan } = require('../../utils/format');

/**
 * 商家端券管理（F-L01 ~ F-L07 / 优惠券需求 7.2）。
 *
 * 一张券 = 一个「模板」，发给人是「实例」。这个页面管模板：改、启停、看明细；
 * 新建只在网页后台做，小程序不提供（empty-state 文案会指到后台）。
 * 发券与撤回在明细页（`coupon-records`）与发放页（`coupon-grant`）做 ——
 * 列表页只回答「我有哪些券、发出去多少」，把编辑与发放塞进来会让它变成第二个后台。
 *
 * 几条容易踩的口径，都写在按钮的可用性上：
 * - **草稿不能发**：新建后落的是草稿，要启用（进行中）才能发；
 * - **停发不影响已发出的券**：想收回已发的走「撤回」，两件事不能混；
 * - **已发过券不能改券面**：门槛、减免、范围锁死，改了就改了用户手上那张券的金额。
 */
const MODES = [
  { key: 'AMOUNT', label: '满减 / 直减' },
  { key: 'RATE', label: '折扣' },
];

const VALID_TYPES = [
  { key: 'RELATIVE', label: '领取后生效' },
  { key: 'FIXED', label: '固定起止日' },
];

const STATUS_FILTERS = [
  { key: '', label: '全部' },
  { key: 'DRAFT', label: '草稿' },
  { key: 'ACTIVE', label: '进行中' },
  { key: 'STOPPED', label: '已停发' },
];

/** 分 → 元字符串，给输入框回填用；空值回空串而不是 "0" */
function yuanOf(cent) {
  if (cent === null || cent === undefined) {
    return '';
  }
  return yuan(cent);
}

/** 枚举值统一转大写再比对：服务端存大写，但两侧写法一旦岔开，chip 选中态会全空且不报错 */
function norm(value) {
  return value == null ? '' : String(value).toUpperCase();
}

/** 元字符串 → 分；空串返回 null（表示「不填」，与填 0 不同） */
function centOf(text) {
  const value = (text || '').toString().trim();
  if (!value) {
    return null;
  }
  const num = Number(value);
  if (isNaN(num) || num < 0) {
    return null;
  }
  return Math.round(num * 100);
}

Page({
  data: {
    modes: MODES,
    validTypes: VALID_TYPES,
    statusFilters: STATUS_FILTERS,
    status: '',
    keyword: '',
    list: [],
    loading: false,
    /** 编辑弹层：null 表示关闭 */
    form: null,
    saving: false,
    canManage: true,
  },

  onLoad() {
    const cached = wx.getStorageSync('meal_merchant') || {};
    const perms = cached.permissions;
    // 只读账号（coupon.view）能看不能动：按钮隐藏，真正的边界仍在服务端
    this.setData({ canManage: !(perms && perms.indexOf('coupon.manage') < 0) });
  },

  onShow() {
    this.load();
  },

  onPullDownRefresh() {
    this.load().then(() => wx.stopPullDownRefresh());
  },

  load() {
    this.setData({ loading: true });
    // 手工拼 query、空值不传：wx.request 对 GET 的 data 里的 undefined 会拼成字面量
    // 「status=undefined」，服务端归一成 UNDEFINED 当过滤条件用，结果就是 0 行、不报错
    const query = ['page=1', 'pageSize=50'];
    if (this.data.status) {
      query.push('status=' + this.data.status);
    }
    if (this.data.keyword) {
      query.push('keyword=' + encodeURIComponent(this.data.keyword));
    }
    return request({ url: '/admin/coupon?' + query.join('&') })
      .then((page) => {
        const rows = ((page && page.list) || []).map((row) => {
          const state = norm(row.status);
          return {
            ...row,
            thresholdText: row.thresholdAmount ? '满 ¥' + yuan(row.thresholdAmount) : '无门槛',
            qtyText: row.totalQty ? row.issuedQty + ' / ' + row.totalQty : row.issuedQty + ' / 不限',
            /** 列表里的状态徽标与按钮都读它，判断只写一次（WXML 里不方便调函数） */
            isActive: state === 'ACTIVE',
            /** 只有进行中的券能发：草稿与停发都在服务端会被拒，按钮先灰掉省一次往返 */
            canGrant: state === 'ACTIVE',
          };
        });
        this.setData({ list: rows, loading: false });
      })
      .catch((err) => {
        this.setData({ loading: false });
        app.toastError(err);
      });
  },

  onStatus(e) {
    this.setData({ status: e.currentTarget.dataset.key });
    this.load();
  },

  onKeyword(e) {
    this.setData({ keyword: e.detail.value || '' });
  },

  onSearch() {
    this.load();
  },

  /* ---------------- 编辑 ---------------- */
  /* 新建入口已按需求移除：券只能从网页后台建，小程序只做改、启停、发放、撤回 */

  onEdit(e) {
    // id 服务端按字符串契约下发（IdJsonConfig），转 Number 后与字符串 id 严格比较永远不等
    const id = String(e.currentTarget.dataset.id);
    const row = this.data.list.find((item) => String(item.id) === id);
    if (!row) {
      return;
    }
    this.setData({
      form: {
        id: row.id,
        name: row.name,
        deductionMode: norm(row.deductionMode) || 'AMOUNT',
        thresholdYuan: yuanOf(row.thresholdAmount),
        discountYuan: yuanOf(row.discountAmount),
        discountPercent: row.discountPercent ? String(row.discountPercent) : '',
        maxDiscountYuan: yuanOf(row.maxDiscountAmount),
        scopeType: norm(row.scopeType) || 'ALL',
        validType: norm(row.validType) || 'RELATIVE',
        validDays: row.validDays ? String(row.validDays) : '',
        // 延迟天数缺失 = 领取即生效（v1.93 之前建的券全是这种）
        delayDays: row.delayDays ? String(row.delayDays) : '0',
        validStart: row.validStart || '',
        validEnd: row.validEnd || '',
        totalQty: row.totalQty ? String(row.totalQty) : '',
        perUserLimit: row.perUserLimit ? String(row.perUserLimit) : '0',
        remark: row.remark || '',
      },
    });
  },

  /** 弹层内点击不穿透到遮罩 */
  noop() {
  },

  onCloseForm() {
    this.setData({ form: null });
  },

  onFormInput(e) {
    const field = e.currentTarget.dataset.field;
    const form = Object.assign({}, this.data.form);
    form[field] = e.detail.value;
    this.setData({ form });
  },

  onPickMode(e) {
    const form = Object.assign({}, this.data.form);
    form.deductionMode = e.currentTarget.dataset.key;
    this.setData({ form });
  },

  onPickValidType(e) {
    const form = Object.assign({}, this.data.form);
    form.validType = e.currentTarget.dataset.key;
    this.setData({ form });
  },

  onPickDate(e) {
    const field = e.currentTarget.dataset.field;
    const form = Object.assign({}, this.data.form);
    form[field] = e.detail.value;
    this.setData({ form });
  },

  onPickScopeAll() {
    const form = Object.assign({}, this.data.form);
    form.scopeType = 'ALL';
    this.setData({ form });
  },

  onSubmitForm() {
    if (this.data.saving) {
      return;
    }
    const form = this.data.form;
    const payload = {
      name: form.name,
      deductionMode: form.deductionMode,
      thresholdAmount: centOf(form.thresholdYuan) || 0,
      discountAmount: centOf(form.discountYuan),
      discountPercent: form.discountPercent ? Number(form.discountPercent) : null,
      maxDiscountAmount: centOf(form.maxDiscountYuan),
      scopeType: form.scopeType,
      scopeValues: null,
      totalQty: form.totalQty ? Number(form.totalQty) : 0,
      perUserLimit: form.perUserLimit ? Number(form.perUserLimit) : 0,
      validType: form.validType,
      validStart: form.validType === 'FIXED' ? form.validStart : null,
      validEnd: form.validType === 'FIXED' ? form.validEnd : null,
      validDays: form.validType === 'RELATIVE' ? Number(form.validDays) : null,
      delayDays: form.validType === 'RELATIVE' ? Number(form.delayDays || 0) : null,
      // 本期只有手动发；字段留着，将来加自动发只是多几个取值
      grantType: 'MANUAL',
      remark: form.remark,
    };
    this.setData({ saving: true });
    const url = form.id ? '/admin/coupon/' + form.id : '/admin/coupon';
    request({ url, method: form.id ? 'PUT' : 'POST', data: payload })
      .then(() => {
        this.setData({ saving: false, form: null });
        wx.showToast({ title: form.id ? '已保存' : '已新建，记得启用', icon: 'none' });
        this.load();
      })
      .catch((err) => {
        this.setData({ saving: false });
        app.toastError(err);
      });
  },

  /* ---------------- 启停 ---------------- */

  onToggleStatus(e) {
    const id = String(e.currentTarget.dataset.id);
    const current = e.currentTarget.dataset.status;
    const next = norm(current) === 'ACTIVE' ? 'STOPPED' : 'ACTIVE';
    const title = next === 'ACTIVE' ? '启用这张券？' : '停止发放这张券？';
    const content = next === 'ACTIVE'
      ? '启用后可以发放'
      : '停发只影响新的发放，已经发出去的券照常可用';
    wx.showModal({
      title,
      content,
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        request({ url: '/admin/coupon/' + id + '/status', method: 'POST', data: { status: next } })
          .then(() => this.load())
          .catch((err) => app.toastError(err));
      },
    });
  },

  onOpenRecords(e) {
    const id = String(e.currentTarget.dataset.id);
    wx.navigateTo({ url: '/pages/merchant/coupon-records?id=' + id });
  },

  onOpenGrant(e) {
    const id = String(e.currentTarget.dataset.id);
    const name = e.currentTarget.dataset.name;
    wx.navigateTo({
      url: '/pages/merchant/coupon-grant?id=' + id + '&name=' + encodeURIComponent(name || ''),
    });
  },
});
