const app = getApp();
const { request } = require('../../utils/request');
const dict = require('../../utils/dict');
const { unusableText, enabledText } = require('../../utils/address');
const addressForm = require('../../utils/address-form');

/**
 * 地址审核（v3.82 / F-H08 补齐）。
 *
 * 为什么要有这一页：工作台「待确认地址」那个数字是全库口径
 * （`SELECT COUNT(*) FROM address WHERE status='pending'`），可它原先指向
 * 「用户与地址」页 —— 那页是按用户展开的地址维护，不先猜出是谁、再点开，
 * 一条待确认地址都看不到。地址审核天然是队列，就该从队列进来。
 *
 * 与「用户与地址」页的分工：
 * - 这里：跨用户，只看地址，做审核与启停（不做代客新增）
 * - 那里：看人，代维护（改手机号、给某人新增地址）
 *
 * 排序由服务端给：`created_at DESC`（最新在前）。分页用上拉加载，
 * 不做「上一页 / 下一页」——手机上翻页按钮不如往下滑顺手。
 */

/** 地址三态的兜底文案，字典加载出来后以字典为准 */
const STATUS_FALLBACK = {
  active: '可用',
  pending: '待确认',
  rejected: '已驳回',
};

/** 页签固定五项；「待确认」后面挂数量（与工作台角标同口径） */
const STATUS_TABS = [
  { key: 'pending', label: '待确认' },
  { key: 'active', label: '已通过' },
  { key: 'rejected', label: '已驳回' },
  /* 「已停用」不是审核状态：它等价于「全部」+ enabled=0，loadPage 里单独映射 */
  { key: 'disabled', label: '已停用' },
  { key: '', label: '全部' },
];

function tabsWith(count) {
  return STATUS_TABS.map((tab) =>
    tab.key === 'pending' ? { key: 'pending', label: '待确认(' + count + ')' } : tab
  );
}

function statusText(status) {
  return dict.label('address_status', status, STATUS_FALLBACK[status] || status);
}

/** 行数据加工：把服务端字段翻成页面要展示的文案，判断只留一份 */
function toRow(row) {
  return Object.assign({}, row, {
    statusText: statusText(row.status),
    enabledText: enabledText(row),
    unusableText: unusableText(row),
    sourceText: row.source === 'merchant' ? '商家' : '用户',
    createdText: addressForm.formatTime(row.createdAt),
    // 归属用户没过审核时提醒商家：地址可以照常确认，但他要等账号审核通过才能下单
    needAudit: !!row.userAuditStatus && row.userAuditStatus !== 'approved',
  });
}

Page({
  data: {
    status: 'pending',
    tabs: tabsWith(0),
    pendingCount: 0,
    keyword: '',
    /* 区域筛选取用户端接口（只含启用区域），不要求 region.manage 权限 */
    regions: [],
    regionOptions: [{ id: '', name: '全部区域' }],
    regionIndex: 0,
    rows: [],
    page: 1,
    pageSize: 20,
    noMore: false,
    loading: false,
    /* 行内编辑表单：同时只展开一条 */
    form: null,
    formRegionIndex: 0,
    saving: false,
  },

  onLoad() {
    this.loadRegions();
    this.loadPendingCount();
    this.loadPage(true);
    // 冷启动首进时字典可能还没回来，到了再重渲染一次状态文案
    if (!dict.ready()) {
      dict.load().then(() => this.refreshTexts());
    }
  },

  onReachBottom() {
    if (this.data.noMore || this.data.loading) {
      return;
    }
    this.loadPage(false);
  },

  /** 字典回来后就地重算文案，不重新拉列表（否则会把已上拉加载的页数冲掉） */
  refreshTexts() {
    this.setData({ rows: this.data.rows.map(toRow) });
  },

  loadRegions() {
    request({ url: '/region/v1/list' })
      .then((list) => {
        const regions = list || [];
        this.setData({
          regions,
          regionOptions: [{ id: '', name: '全部区域' }].concat(regions),
        });
      })
      .catch(() => this.setData({ regions: [], regionOptions: [{ id: '', name: '全部区域' }] }));
  },

  /**
   * 待确认条数：页签上的数字要用全库口径，不能取当前页行数。
   *
   * 单独发一次 pageSize=1 的请求拿 total —— 为一个数字新开计数接口不值得。
   * 与网页后台 `loadPendingCount()` 同一套做法。
   */
  loadPendingCount() {
    request({ url: '/admin/address/list?status=pending&page=1&pageSize=1' })
      .then((page) => {
        const count = (page && page.total) || 0;
        this.setData({ pendingCount: count, tabs: tabsWith(count) });
      })
      .catch(() => {});
  },

  onStatus(e) {
    const status = e.currentTarget.dataset.status;
    if (status === this.data.status) {
      return;
    }
    this.setData({ status });
    this.loadPage(true);
  },

  onRegion(e) {
    this.setData({ regionIndex: Number(e.detail.value) });
    this.loadPage(true);
  },

  onKeyword(e) {
    this.setData({ keyword: e.detail.value });
    clearTimeout(this.kwTimer);
    this.kwTimer = setTimeout(() => this.loadPage(true), 350);
  },

  onSearch() {
    clearTimeout(this.kwTimer);
    this.loadPage(true);
  },

  /**
   * 拉一页。reset=true 时清空重来（切页签 / 改筛选 / 审核后刷新）。
   *
   * 两个并发细节：
   * - `reset` 不受 `loading` 阻挡，否则快速切页签时第二次点击会被挡回，
   *   页签高亮已经换了、列表还停在旧数据上；
   * - 用 `loadSeq` 丢弃过期响应 —— 慢请求晚回来会覆盖新页签的数据，
   *   这类错乱在弱网下必现，且看起来像「筛选没生效」。
   *
   * `noMore` 用「返回条数 < pageSize」判定：服务端不加额外字段，
   * 少给一条就是到底了。多一次空请求比多一个协议字段划算。
   */
  loadPage(reset) {
    if (!reset && this.data.loading) {
      return;
    }
    const page = reset ? 1 : this.data.page;
    const seq = (this.loadSeq = (this.loadSeq || 0) + 1);
    /**
     * 「已停用」页签是个组合条件：审核状态不限 + enabled=0。
     * 启停与审核状态正交（停用地址的 status 可能是 active、也可能是 pending），
     * 所以不能把 disabled 当 status 传 —— 后端会按 status='disabled' 查成空。
     */
    const disabled = this.data.status === 'disabled';
    const params = [
      'status=' + encodeURIComponent(disabled ? '' : this.data.status),
      'page=' + page,
      'pageSize=' + this.data.pageSize,
    ];
    if (disabled) {
      params.push('enabled=0');
    }
    const region = this.data.regionOptions[this.data.regionIndex];
    if (region && region.id) {
      params.push('regionId=' + region.id);
    }
    const keyword = (this.data.keyword || '').trim();
    if (keyword) {
      params.push('keyword=' + encodeURIComponent(keyword));
    }

    this.setData({ loading: true, rows: reset ? [] : this.data.rows });
    request({ url: '/admin/address/list?' + params.join('&') })
      .then((result) => {
        if (seq !== this.loadSeq) {
          return;
        }
        const list = ((result && result.list) || []).map(toRow);
        const rows = reset ? list : this.data.rows.concat(list);
        this.setData({
          rows,
          page: page + 1,
          noMore: list.length < this.data.pageSize,
          loading: false,
        });
      })
      .catch((err) => {
        if (seq !== this.loadSeq) {
          return;
        }
        this.setData({ loading: false, noMore: true });
        app.toastError(err);
      });
  },

  /** 审核 / 启停 / 删除后：重拉当前页签第一页，并同步页签数量 */
  reload() {
    this.setData({ form: null });
    this.loadPage(true);
    this.loadPendingCount();
  },

  /* ---------------- 编辑表单 ---------------- */

  onEdit(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    // 选择器只列启用中的区域；地址所在区域被停用时它不在列表里，
    // 这里把原区域补进去，否则 findIndex 落到 0 会把区域改错
    const regions = this.data.regions.slice();
    let index = regions.findIndex((r) => r.id === row.regionId);
    if (index < 0) {
      regions.unshift({ id: row.regionId, name: (row.regionName || '原区域') + '（已停用）' });
      index = 0;
      this.setData({ regions });
    }
    this.setData({
      form: {
        id: row.id,
        userId: row.userId,
        regionId: row.regionId,
        contactName: row.contactName,
        phone: row.phone,
        detail: row.detail,
        tag: row.tag || '',
      },
      formRegionIndex: index,
    });
  },

  onCancelForm() {
    this.setData({ form: null });
  },

  onRegionChange(e) {
    const index = Number(e.detail.value);
    const region = this.data.regions[index];
    if (!region) {
      return;
    }
    this.setData({
      form: Object.assign({}, this.data.form, { regionId: region.id }),
      formRegionIndex: index,
    });
  },

  onFormInput(e) {
    const key = e.currentTarget.dataset.key;
    const form = Object.assign({}, this.data.form);
    form[key] = e.detail.value;
    this.setData({ form });
  },

  onSave() {
    const form = this.data.form;
    if (!form) {
      return;
    }
    const error = addressForm.validate(form);
    if (error) {
      wx.showToast({ title: error, icon: 'none' });
      return;
    }
    this.setData({ saving: true });
    addressForm
      .save(form)
      .then(() => {
        wx.showToast({ title: '已保存', icon: 'success' });
        this.setData({ saving: false });
        this.reload();
      })
      .catch((err) => {
        this.setData({ saving: false });
        app.toastError(err);
      });
  },

  /* ---------------- 审核与启停 ---------------- */

  onApprove(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    addressForm
      .setStatus(row.id, 'active')
      .then(() => {
        wx.showToast({ title: '已通过', icon: 'success' });
        this.reload();
      })
      .catch((err) => app.toastError(err));
  },

  /**
   * 驳回必须写原因 —— 用户端会把这句话原样显示。
   *
   * 只说「不行」等于让他猜哪里不对，下一条提交还是错的。
   */
  onReject(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    wx.showModal({
      title: '驳回地址',
      editable: true,
      placeholderText: '必填：哪里不对，用户会看到',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        const reason = (res.content || '').trim();
        if (!reason) {
          wx.showToast({ title: '请填写驳回原因', icon: 'none' });
          return;
        }
        if (reason.length > 200) {
          wx.showToast({ title: '驳回原因最多 200 字', icon: 'none' });
          return;
        }
        addressForm
          .setStatus(row.id, 'rejected', reason)
          .then(() => {
            wx.showToast({ title: '已驳回', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err));
      },
    });
  },

  onRevoke(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    wx.showModal({
      title: '收回地址',
      content: '收回后恢复「待确认」，不能用于新订单。用户可修改后重新提交。确定收回？',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        addressForm
          .setStatus(row.id, 'pending')
          .then(() => {
            wx.showToast({ title: '已收回', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err));
      },
    });
  },

  /**
   * 地址启用 / 停用（N-44）：与审核状态是两件事。
   *
   * 停用不改 status，用户重填地址也不会把它冲掉；
   * 停用也不抵消区域状态 —— 区域停用时这条地址照样不能下单。
   */
  onToggleEnabled(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    if (!row.enabled) {
      wx.showModal({
        title: '启用地址',
        content: '启用后该地址恢复可用。如果它所属的区域仍是停用状态，则依然不能下单。确定启用？',
        success: (res) => {
          if (!res.confirm) {
            return;
          }
          addressForm
            .setEnabled(row.id, true)
            .then(() => {
              wx.showToast({ title: '已启用', icon: 'success' });
              this.reload();
            })
            .catch((err) => app.toastError(err));
        },
      });
      return;
    }
    wx.showModal({
      title: '停用地址',
      content: '停用后该地址不能再用于新配送单（已下的订单按快照不受影响）。停用原因可填，用户端会显示。',
      confirmText: '填原因',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        // 隔一拍再弹下一个：前一个弹窗未关闭就调起，微信会丢弃新弹窗且只走 fail
        setTimeout(() => this.askDisableReason(row), 300);
      },
      fail: () => wx.showToast({ title: '弹窗未能打开，请重试', icon: 'none' }),
    });
  },

  /**
   * 停用第二步：原因（选填）。
   * 说明文字不能写进 content —— editable 为 true 时 content 是输入框初始值，
   * 会顶掉 placeholderText，且不改直接确定时整段说明会被当停用原因存库。
   * 这里取消等于放弃停用，不提交。
   */
  askDisableReason(row) {
    wx.showModal({
      title: '停用原因（选填）',
      editable: true,
      content: '',
      placeholderText: '如：地址已拆迁 / 用户要求暂停配送',
      confirmText: '确定停用',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        const reason = (res.content || '').trim();
        if (reason.length > 200) {
          wx.showToast({ title: '停用原因最多 200 字', icon: 'none' });
          return;
        }
        addressForm
          .setEnabled(row.id, false, reason)
          .then(() => {
            wx.showToast({ title: '已停用', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err));
      },
      fail: () => wx.showToast({ title: '弹窗未能打开，请重试', icon: 'none' }),
    });
  },

  onDelete(e) {
    const row = this.data.rows[e.currentTarget.dataset.index];
    if (!row) {
      return;
    }
    wx.showModal({
      title: '删除地址',
      content: '删除后顾客需要重新填写（历史订单不受影响，它存的是下单时的地址快照），确定吗？',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        addressForm
          .remove(row.id)
          .then(() => {
            wx.showToast({ title: '已删除', icon: 'success' });
            this.reload();
          })
          .catch((err) => app.toastError(err));
      },
    });
  },
});
