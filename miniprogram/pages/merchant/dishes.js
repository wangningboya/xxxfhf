const app = getApp();
const { request } = require('../../utils/request');
const { yuan } = require('../../utils/format');

/**
 * 菜品库（F-H10）：原料菜维护。
 *
 * 菜品没有价格 —— 价格只在盒饭上，散菜不单独售卖。菜品也不配图：
 * 照片只属于盒饭封面。单份成本（需求 4.24「成本谁能看」）与本页列表 / 新增 / 编辑
 * 三处同口径：0 = 真的不要钱，留空 = 未录；成本变更历史与补录只在网页后台。
 * 保存必须始终携带 costPrice —— 服务端是整体覆盖语义，不传等于清空成本。
 */
Page({
  data: {
    keyword: '',
    status: '',
    dishes: [],
    loading: false,
    form: null,
    keyboardHeight: 0,
    saving: false,
  },

  onLoad() {
    this.keyboardHandler = (res) => {
      this.setData({ keyboardHeight: res.height || 0 });
    };
    wx.onKeyboardHeightChange(this.keyboardHandler);
  },

  onUnload() {
    if (this.keyboardHandler && wx.offKeyboardHeightChange) {
      wx.offKeyboardHeightChange(this.keyboardHandler);
    }
  },

  onShow() {
    this.load();
  },

  onPullDownRefresh() {
    this.load(() => wx.stopPullDownRefresh());
  },

  onKeyword(e) {
    this.setData({ keyword: e.detail.value });
    clearTimeout(this.kwTimer);
    this.kwTimer = setTimeout(() => this.load(), 350);
  },

  onStatus(e) {
    this.setData({ status: e.currentTarget.dataset.status });
    this.load();
  },

  load(done) {
    this.setData({ loading: true });
    const kw = encodeURIComponent(this.data.keyword || '');
    const status = this.data.status ? '&status=' + this.data.status : '';
    request({ url: '/admin/dish/list?keyword=' + kw + status })
      .then((list) => {
        // 未录成本不显示 ¥0.00 —— 0 是「真的不要钱」，空是「还不知道」（需求 4.24）
        const dishes = (list || []).map((dish) => ({
          ...dish,
          costText: dish.costPrice === null || dish.costPrice === undefined
            ? '未录' : '¥' + yuan(dish.costPrice),
        }));
        this.setData({ dishes, loading: false });
      })
      .catch((err) => {
        this.setData({ loading: false });
        app.toastError(err);
      })
      .then(() => {
        if (done) {
          done();
        }
      });
  },

  onNew() {
    this.setData({
      form: { id: '', name: '', costYuan: '', sort: this.data.dishes.length + 1 },
      keyboardHeight: 0,
    });
  },

  onEdit(e) {
    const dish = this.data.dishes[e.currentTarget.dataset.index];
    if (!dish) {
      return;
    }
    this.setData({
      form: {
        id: dish.id,
        name: dish.name,
        costYuan: dish.costPrice === null || dish.costPrice === undefined ? '' : yuan(dish.costPrice),
        sort: dish.sort || 0,
      },
      keyboardHeight: 0,
    });
  },

  onCancel() {
    this.setData({ form: null, keyboardHeight: 0 });
  },

  onInput(e) {
    const key = e.currentTarget.dataset.key;
    const form = Object.assign({}, this.data.form);
    form[key] = e.detail.value;
    this.setData({ form });
  },

  /** 遮罩上 catchtouchmove 用，防止背景跟着滚动 */
  noop() {},

  onSave() {
    const form = this.data.form;
    if (!form) {
      return;
    }
    if (!form.name || !form.name.trim()) {
      wx.showToast({ title: '请填写菜品名称', icon: 'none' });
      return;
    }
    // 成本按元输入、按分提交（与服务端 0~99999 分对齐）；
    // 无论留没留都带上：整体覆盖语义，留空 = 主动清空成本
    let costPrice = null;
    if (form.costYuan !== '' && form.costYuan !== null && form.costYuan !== undefined) {
      const n = Number(form.costYuan);
      if (isNaN(n) || n < 0 || n > 999.99) {
        wx.showToast({ title: '单份成本需在 0 ~ 999.99 元之间', icon: 'none' });
        return;
      }
      costPrice = Math.round(n * 100);
    }
    this.setData({ saving: true });
    request({
      url: '/admin/dish/save',
      method: 'POST',
      data: {
        id: form.id || null,
        name: form.name.trim(),
        sort: form.sort === '' ? null : Number(form.sort),
        costPrice,
      },
    })
      .then(() => {
        this.setData({ saving: false, form: null, keyboardHeight: 0 });
        wx.showToast({ title: '已保存', icon: 'success' });
        this.load();
      })
      .catch((err) => {
        this.setData({ saving: false });
        app.toastError(err);
      });
  },

  onToggle(e) {
    const dish = this.data.dishes[e.currentTarget.dataset.index];
    if (!dish) {
      return;
    }
    const next = dish.status === 'enabled' ? 'disabled' : 'enabled';
    request({ url: '/admin/dish/status', method: 'POST', data: { dishId: dish.id, status: next } })
      .then(() => this.load())
      .catch((err) => app.toastError(err));
  },

  onDelete(e) {
    const dish = this.data.dishes[e.currentTarget.dataset.index];
    if (!dish) {
      return;
    }
    wx.showModal({
      title: '删除菜品',
      content: '删除「' + dish.name + '」？被盒饭引用时不允许删除，只能停用。',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        request({ url: '/admin/dish/delete', method: 'POST', data: { dishId: dish.id } })
          .then(() => {
            wx.showToast({ title: '已删除', icon: 'success' });
            this.load();
          })
          .catch((err) => app.toastError(err));
      },
    });
  },
});
