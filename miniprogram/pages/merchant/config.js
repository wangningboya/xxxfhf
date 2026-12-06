const app = getApp();
const { request } = require('../../utils/request');

/**
 * 业务限制项：字段、中文名、可填范围。
 *
 * 范围与 ConfigController 的 CEIL_* 一一对应，前端只做提前拦，服务端才是权威。
 * 下限统一 1：填 0 不是「关闭限制」而是「谁都下不了单」。
 */
const LIMIT_FIELDS = [
  ['userDailyOrderLimit', '每人每天最多几单', 1, 99],
  ['orderMaxItemKinds', '一单最多几种盒饭', 1, 4],
  ['orderMaxQtyPerItem', '单个盒饭最多份数', 1, 5],
  ['orderMaxQtyTotal', '一单总份数上限', 1, 20],
  ['comboDishMaxQty', '盒饭内单个菜品份数', 1, 99],
  ['orderBatchLimit', '批量接单/拒单上限', 1, 20],
  ['inviteMaxExpireHours', '邀请码有效期上限', 1, 720],
];

Page({
  data: {
    config: {
      shopName: '',
      shopNotice: '',
      shopAddress: '',
      shopPhone: '',
      serveTimeText: '',
      cutoffTime: '',
      pickupSlots: '',
      deliveryFee: '0',
      packageCost: '80',
      prepayReleaseMinutes: '30',
      cancelRequestTimeoutHours: '2',
      // 业务限制：默认值与 ConfigKey 的 *_DEFAULT 一致
      userDailyOrderLimit: '3',
      orderMaxItemKinds: '4',
      orderMaxQtyPerItem: '5',
      orderMaxQtyTotal: '20',
      comboDishMaxQty: '99',
      orderBatchLimit: '20',
      inviteMaxExpireHours: '720',
      // 0 是合法值（只能结今天及更早）
      financeCloseAheadDays: '0',
    },
    /** 自取时段用多行文本编辑，比让商家写 JSON 靠谱 */
    slotsText: '',
    /** 配送费按元编辑，保存时换回分 */
    deliveryFeeYuan: '0.00',
    /** 包装成本同样按元编辑；0 是合法值（不核算包装） */
    packageCostYuan: '0.80',
    /** 群白名单同样一行一个，存的时候拼 JSON 数组 */
    groupIdsText: '',
    saving: false,
  },

  onShow() {
    this.load();
  },

  load() {
    request({ url: '/admin/config' })
      .then((all) => {
        // 0 是有效值（关闭自动同意），不能用 `|| 2` 兜底
        const timeout = all.cancelRequestTimeoutHours;
        // 包装成本的 0 表示不核算，同样必须原样保留
        const packageCost = all.packageCost;
        // 结账天数 0 是正式营业值，不能被兜底吃掉
        const closeAhead = all.financeCloseAheadDays;
        const config = Object.assign({}, this.data.config, {
          shopName: all.shopName || '',
          shopNotice: all.shopNotice || '',
          shopAddress: all.shopAddress || '',
          shopPhone: all.shopPhone || '',
          serveTimeText: all.serveTimeText || '',
          cutoffTime: all.cutoffTime || '',
          pickupSlots: all.pickupSlots || '[]',
          deliveryFee: all.deliveryFee || '0',
          packageCost:
            packageCost === undefined || packageCost === null || packageCost === ''
              ? '80'
              : String(packageCost),
          prepayReleaseMinutes: all.prepayReleaseMinutes || '30',
          cancelRequestTimeoutHours:
            timeout === undefined || timeout === null || timeout === '' ? '2' : String(timeout),
          // 业务限制：0 不是合法值，`|| 默认` 顺带把脏值挡回默认值；真正的范围校验在服务端
          userDailyOrderLimit: String(all.userDailyOrderLimit || 3),
          orderMaxItemKinds: String(all.orderMaxItemKinds || 4),
          orderMaxQtyPerItem: String(all.orderMaxQtyPerItem || 5),
          orderMaxQtyTotal: String(all.orderMaxQtyTotal || 20),
          comboDishMaxQty: String(all.comboDishMaxQty || 99),
          orderBatchLimit: String(all.orderBatchLimit || 20),
          inviteMaxExpireHours: String(all.inviteMaxExpireHours || 720),
          financeCloseAheadDays:
            closeAhead === undefined || closeAhead === null || closeAhead === ''
              ? '0'
              : String(closeAhead),
        });
        this.setData({
          config,
          slotsText: this.parseSlots(config.pickupSlots),
          deliveryFeeYuan: (Number(config.deliveryFee || 0) / 100).toFixed(2),
          packageCostYuan: (Number(config.packageCost || 0) / 100).toFixed(2),
          groupIdsText: this.parseList(all.groupOpenIds).join('\n'),
        });
      })
      .catch((err) => app.toastError(err));
  },

  parseSlots(raw) {
    return this.parseList(raw).join('\n');
  },

  /** JSON 字符串数组 → 数组；解析不了就给空数组，绝不把坏值带上界面 */
  parseList(raw) {
    try {
      const arr = JSON.parse(raw || '[]');
      return Array.isArray(arr) ? arr : [];
    } catch (e) {
      return [];
    }
  },

  onInput(e) {
    const field = e.currentTarget.dataset.field;
    this.setData({ ['config.' + field]: e.detail.value });
  },

  onFeeInput(e) {
    const value = (e.detail.value || '').replace(/[^\d.]/g, '');
    this.setData({ deliveryFeeYuan: value });
  },

  onPackageFeeInput(e) {
    const value = (e.detail.value || '').replace(/[^\d.]/g, '');
    this.setData({ packageCostYuan: value });
  },

  onTimeChange(e) {
    this.setData({ 'config.cutoffTime': e.detail.value });
  },

  /** 自取时段按「一行一个」编辑 */
  onSlotsInput(e) {
    const text = e.detail.value || '';
    const lines = text
      .split('\n')
      .map((s) => s.trim())
      .filter(Boolean);
    this.setData({
      slotsText: text,
      'config.pickupSlots': JSON.stringify(lines),
    });
  },

  /** 群白名单：一行一个，空行丢掉 */
  onGroupsInput(e) {
    this.setData({ groupIdsText: e.detail.value || '' });
  },

  /** 群白名单行 → JSON 数组字符串；空列表也要给 `[]`，不能给空串 */
  groupIdsJson() {
    const lines = (this.data.groupIdsText || '')
      .split('\n')
      .map((s) => s.trim())
      .filter(Boolean);
    return JSON.stringify(lines);
  },

  /** 业务限制项逐项校验：必须是范围内的整数，返回 { 字段: '字符串值' }，不合法返回 null */
  limitValues() {
    const c = this.data.config;
    const values = {};
    for (let i = 0; i < LIMIT_FIELDS.length; i++) {
      const key = LIMIT_FIELDS[i][0];
      const label = LIMIT_FIELDS[i][1];
      const min = LIMIT_FIELDS[i][2];
      const max = LIMIT_FIELDS[i][3];
      const raw = String(c[key] === undefined || c[key] === null ? '' : c[key]).trim();
      const value = Number(raw);
      // 空串单独拦：Number('') 是 0，会被当成合法值混过去
      if (raw === '' || !Number.isInteger(value) || value < min || value > max) {
        wx.showToast({ title: label + '填 ' + min + '~' + max, icon: 'none' });
        return null;
      }
      values[key] = String(value);
    }
    return values;
  },

  onSave() {
    if (this.data.saving) {
      return;
    }
    const c = this.data.config;
    const feeYuan = Number(this.data.deliveryFeeYuan || 0);
    if (isNaN(feeYuan) || feeYuan < 0) {
      wx.showToast({ title: '配送费填错了', icon: 'none' });
      return;
    }
    const packageYuan = Number(this.data.packageCostYuan || 0);
    if (isNaN(packageYuan) || packageYuan < 0 || packageYuan > 20) {
      wx.showToast({ title: '包装成本填 0~20 元', icon: 'none' });
      return;
    }
    if (!/^\d{1,2}:\d{2}$/.test(c.cutoffTime)) {
      wx.showToast({ title: '截单时间格式应为 HH:mm', icon: 'none' });
      return;
    }
    // 与 admin 输入框的 5~1440 对齐：太小会让份数刚占上就被释放，太大等于不释放
    const releaseMinutes = Number(c.prepayReleaseMinutes);
    if (
      !Number.isInteger(releaseMinutes) ||
      releaseMinutes < 5 ||
      releaseMinutes > 1440
    ) {
      wx.showToast({ title: '未付款释放填 5~1440 分钟', icon: 'none' });
      return;
    }
    const timeoutHours = Number(c.cancelRequestTimeoutHours);
    if (isNaN(timeoutHours) || timeoutHours < 0 || timeoutHours > 72) {
      wx.showToast({ title: '取消超时填 0~72 小时', icon: 'none' });
      return;
    }
    const limits = this.limitValues();
    if (limits === null) {
      return;
    }
    // 结账天数下限是 0（0 = 只结今天及更早），与业务限制项的「下限 1」不同
    const closeAheadRaw = String(
      c.financeCloseAheadDays === undefined || c.financeCloseAheadDays === null
        ? ''
        : c.financeCloseAheadDays
    ).trim();
    const closeAheadDays = Number(closeAheadRaw);
    if (
      closeAheadRaw === '' ||
      !Number.isInteger(closeAheadDays) ||
      closeAheadDays < 0 ||
      closeAheadDays > 7
    ) {
      wx.showToast({ title: '结账最晚可到填 0~7 天', icon: 'none' });
      return;
    }
    // 与服务端 PhoneValidator.requireShopPhone 同源：留空表示不展示拨号入口
    const shopPhone = (c.shopPhone || '').trim();
    if (shopPhone && !/^(1[3-9]\d{9}|0\d{2,3}-?\d{7,8})$/.test(shopPhone)) {
      wx.showToast({ title: '电话填手机号或带区号座机', icon: 'none' });
      return;
    }

    this.setData({ saving: true });
    request({
      url: '/admin/config',
      method: 'POST',
      data: {
        shopName: c.shopName,
        shopNotice: c.shopNotice,
        shopAddress: (c.shopAddress || '').trim(),
        shopPhone: shopPhone,
        serveTimeText: c.serveTimeText,
        cutoffTime: c.cutoffTime,
        pickupSlots: c.pickupSlots,
        // 金额存分，避免 0.1 这类小数进数据库
        deliveryFee: String(Math.round(feeYuan * 100)),
        packageCost: String(Math.round(packageYuan * 100)),
        prepayReleaseMinutes: String(releaseMinutes),
        cancelRequestTimeoutHours: String(timeoutHours),
        userDailyOrderLimit: limits.userDailyOrderLimit,
        orderMaxItemKinds: limits.orderMaxItemKinds,
        orderMaxQtyPerItem: limits.orderMaxQtyPerItem,
        orderMaxQtyTotal: limits.orderMaxQtyTotal,
        comboDishMaxQty: limits.comboDishMaxQty,
        orderBatchLimit: limits.orderBatchLimit,
        inviteMaxExpireHours: limits.inviteMaxExpireHours,
        financeCloseAheadDays: String(closeAheadDays),
        groupOpenIds: this.groupIdsJson(),
        // subscribeTemplates 不提交：模板是嵌套 JSON，手机上改错会让通知静默不发。
        // 服务端 setAll 只写传入的键，不带这个键就不会动库里已有的值，改模板请用后台网页端。
      },
    })
      .then(() => {
        app.globalData.configLoaded = false;
        wx.showToast({ title: '已保存', icon: 'success' });
        this.load();
      })
      .catch((err) => app.toastError(err))
      .then(() => this.setData({ saving: false }));
  },
});
