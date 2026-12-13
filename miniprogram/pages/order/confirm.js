const app = getApp();
const { request } = require('../../utils/request');
const { yuan, parseList, couponExpireText } = require('../../utils/format');
const cartUtil = require('../../utils/cart');

const SELECTED_ADDRESS_KEY = 'meal_selected_address';

/**
 * 在菜单快照里按 optionId 找规格选项。
 *
 * 找的是「这份菜单」的快照，不是实时规格组 —— 后者可能已经把选项删了/改了差价，
 * 拿它校准会得到和下单（服务端按快照校验）不一致的结果。
 */
function findSpecOption(menuItem, optionId) {
  const groups = menuItem.specGroups || [];
  for (let i = 0; i < groups.length; i += 1) {
    const options = groups[i].options || [];
    for (let j = 0; j < options.length; j += 1) {
      if (String(options[j].optionId) === String(optionId)) {
        return options[j];
      }
    }
  }
  return null;
}

/**
 * 用户侧订阅消息模板：接单、拒单，第三个按取送方式二选一。
 *
 * 微信一次最多请求 3 个模板，而用户侧一共需要 4 个（自取取餐码 / 配送进度各一个），
 * 所以按这一单的取送方式拆分：自取单授权「取餐提醒」，配送单授权「订单配送通知」。
 * 必须写在前端 —— requestSubscribeMessage 只认 tmplIds 实体值，读不到服务端配置；
 * 与后台 config.subscribeTemplates 里同名项的 templateId 是同一组，换模板要两边一起改。
 */
const SUBSCRIBE_TMPL_IDS = {
  pickup: [
    'b5jJRQwng514myFXOsLuSLDxaVzMIDzbwLUpFKqB5ZU',
    'qk-sIMYmoL0PhyLV-CjVIfHxDd-HmZ5tTgRNO_yeFwY',
    '7Fb9GjfQAgGf-ZmIuLzf7In1qjtasqqZaQaZxLsF-UY',
  ],
  delivery: [
    'b5jJRQwng514myFXOsLuSLDxaVzMIDzbwLUpFKqB5ZU',
    'qk-sIMYmoL0PhyLV-CjVIfHxDd-HmZ5tTgRNO_yeFwY',
    'xeXcnfIwF2fDiFOFcQwgYyHV6QMO-f1RvffX-8QKIog',
  ],
};

/**
 * 订阅消息授权，永不 reject。
 *
 * 微信要求这个接口必须由用户点击同步触发，所以只能放在「提交订单」的 tap 回调里。
 * 用 complete 而不是 success：用户拒绝、基础库太旧、模板 ID 失效，都只是少几条通知，
 * 不能因为拿不到授权就拦住这一单。
 *
 * @param {string} deliveryType 'delivery' 或 'pickup'，决定第三个模板用哪个
 */
function requestSubscribe(deliveryType) {
  const tmplIds = SUBSCRIBE_TMPL_IDS[deliveryType === 'delivery' ? 'delivery' : 'pickup'];
  return new Promise((resolve) => {
    if (!wx.requestSubscribeMessage) {
      resolve();
      return;
    }
    wx.requestSubscribeMessage({
      tmplIds,
      complete: () => resolve(),
    });
  });
}

/**
 * 「优惠」行右侧的文案。
 *
 * 0 张可用时也要把这一行显示出来（写「暂无可用券」）：直接藏掉整行，
 * 用户会以为系统没有券这回事，或者以为自己的券被吞了。
 */
function couponRowText(usableCount) {
  return usableCount ? usableCount + ' 张可用' : '暂无可用券';
}

Page({
  data: {
    serveDate: '',
    lines: [],
    count: 0,
    goodsAmountText: '0.00',
    deliveryFee: 0,
    deliveryFeeText: '0.00',
    totalAmountText: '0.00',

    /* ---------- 优惠券 ---------- */
    /** 本单可用 / 不可用券（服务端试算，与下单同一个 CouponCalc） */
    coupons: { usableCount: 0, bestDiscount: 0, usable: [], unusable: [] },
    /** 选中的券实例 ID；null = 不用券 */
    couponItemId: null,
    discountAmount: 0,
    discountText: '0.00',
    couponPanel: false,
    /** 「优惠」行右侧文案 */
    couponRowText: '暂无可用券',

    deliveryType: 'pickup',
    pickupSlots: [],
    pickupSlot: '',
    address: null,
    remark: '',
    submitting: false,
    /** 该菜单已截单：不能提交（需求 4.6） */
    cutoff: false,
    /** 单次提交的幂等号：点两次「提交」只建一单 */
    requestId: '',
    canSubmit: false,
  },

  onLoad() {
    // 进入页面就定下幂等号。同一页面重复提交只会产生一单，
    // 用户退回去改了再进来的算新的一单 —— 那是他的真实意图
    this.setData({ requestId: 'r' + Date.now() + Math.floor(Math.random() * 100000) });
  },

  onShow() {
    this.load();
  },

  load() {
    const cart = cartUtil.load();
    if (!cart.items.length) {
      wx.showToast({ title: '购物车是空的', icon: 'none' });
      wx.navigateBack();
      return;
    }
    // 跨 0 点后车里是昨天的餐，服务端一定拒单，不如当场清掉退回购物车
    if (cartUtil.isStale(cart)) {
      cartUtil.clear();
      wx.showToast({ title: '菜单已更新，请重新选餐', icon: 'none' });
      wx.navigateBack();
      return;
    }

    const lines = this.buildLines(cart);

    app.loadConfig().then((config) => {
      const slots = parseList(config.pickupSlots);
      const deliveryFee = Number(config.deliveryFee || 0);
      this.setData({
        serveDate: cart.serveDate,
        lines,
        count: cartUtil.count(cart),
        goodsAmountText: yuan(cartUtil.goodsAmount(cart)),
        deliveryFee,
        deliveryFeeText: yuan(deliveryFee),
        pickupSlots: slots,
        // 只有一个时段就直接选上，省一次点击
        pickupSlot: this.data.pickupSlot || (slots.length === 1 ? slots[0] : ''),
      });
      this.loadAddress();
      this.checkCutoff();
      this.recalc();
      this.loadCoupons(lines);
    });
  },

  /**
   * 拉本单的可用 / 不可用券。
   *
   * 传的是**购物车（盒饭 + 份数 + 规格）而不是金额**：金额由服务端按菜单快照价重算，
   * 让前端传金额等于把定价权交给客户端。试算与下单走同一个 CouponCalc，
   * 所以「页面减 3 元、提交后减 2 元」这种最招投诉的不一致不会出现。
   *
   * @param {Array} lines 已校准过的明细行（与提交时的 items 同源）
   */
  loadCoupons(lines) {
    const items = (lines || []).map((line) => ({
      comboId: line.comboId,
      qty: line.qty,
      optionIds: line.optionIds,
    }));
    if (!items.length || !this.data.serveDate) {
      return Promise.resolve();
    }
    return request({
      url: '/coupon/v1/usable',
      method: 'POST',
      data: { serveDate: this.data.serveDate, items },
    })
      .then((res) => {
        // 金额分转元在页面里预先算好：WXML 里做除法会得到 2.5 这样的浮点数，
        // 尾差（0.1 + 0.2）会直接显示给用户
        const usable = ((res && res.usable) || []).map((row) => ({
          ...row,
          offText: yuan(row.discountAmount),
          // 到期当天写时刻：「有效期至 12-15」会让用户以为一整天都能用，
          // 而相对期券的 expire_at 是秒级的（见优惠券需求 2.4 / 技术文档 4.20.9）
          expireText: couponExpireText(row.expireAt),
        }));
        const unusable = (res && res.unusable) || [];
        // 已选的券若这单已经用不了（改了份数、加了别的菜），静默取消选择：
        // 留着它会一路带到提交，然后被服务端打回，用户还得退回来重选一次
        // itemId 服务端按字符串下发，比较必须先归一到同类型，否则严格相等永远落空
        const picked = this.data.couponItemId
          ? usable.find((row) => String(row.itemId) === String(this.data.couponItemId))
          : null;
        this.setData({
          coupons: {
            usableCount: (res && res.usableCount) || 0,
            bestDiscount: (res && res.bestDiscount) || 0,
            usable,
            unusable,
          },
          couponItemId: picked ? picked.itemId : null,
          discountAmount: picked ? picked.discountAmount : 0,
          discountText: yuan(picked ? picked.discountAmount : 0),
          couponRowText: couponRowText((res && res.usableCount) || 0),
        });
        this.recalc();
      })
      .catch(() => {
        // 券列表拉不到不该挡住下单：按「不用券」继续，提交时带 couponItemId=null
        this.setData({ couponItemId: null, discountAmount: 0, discountText: '0.00' });
        this.recalc();
      });
  },

  /** 弹层内点击不穿透到遮罩（遮罩上绑了关闭） */
  noop() {
  },

  onOpenCoupon() {
    if (this.data.cutoff) {
      return;
    }
    this.setData({ couponPanel: true });
  },

  onCloseCoupon() {
    this.setData({ couponPanel: false });
  },

  /** 选一张：不自动、只按用户点的来。自动替用户选一张快过期的，等于替他做了决定 */
  onPickCoupon(e) {
    // itemId 服务端按字符串契约下发（IdJsonConfig），保持字符串比较；
    // 转成 Number 一方面与字符串 itemId 严格比较永远不等（点了没反应），
    // 另一方面长 id 会超出 JS 安全整数丢精度
    const itemId = String(e.currentTarget.dataset.id);
    const row = this.data.coupons.usable.find((item) => String(item.itemId) === itemId);
    if (!row) {
      return;
    }
    this.setData({
      couponItemId: itemId,
      discountAmount: row.discountAmount,
      discountText: yuan(row.discountAmount),
      couponPanel: false,
    });
    this.recalc();
  },

  onClearCoupon() {
    this.setData({ couponItemId: null, discountAmount: 0, discountText: '0.00', couponPanel: false });
    this.recalc();
  },

  /**
   * 截单检测 + 价格校准：过了截单点不能提交（判定以服务端为准，这里只做前置提示）。
   *
   * 无参请求 /menu —— 服务端按自己的「明天」返回。日期对不上说明跨天了，
   * 车内餐已不可能下单：清车、提示、退回购物车。
   *
   * 同一个响应顺手把价格校准一遍（需求 4.6「价格口径」）：
   * 购物车里的 price 只是加购那一刻抄下的副本，而服务端下单取的是
   * daily_menu.price_snapshot（发布菜单时冻结的价）。商家在加购后改过价，
   * 不校准就会出现「确认页显示 28、订单实收 30」，用户只会觉得被坑。
   * 这里绝不能用商品库实时价（/combo/all），那是两套口径。
   */
  checkCutoff() {
    if (!this.data.serveDate) {
      return;
    }
    request({ url: '/menu/v1' })
      .then((menu) => {
        if (menu.serveDate !== this.data.serveDate) {
          cartUtil.clear();
          wx.showToast({ title: '菜单已更新，请重新选餐', icon: 'none' });
          wx.navigateBack();
          return;
        }
        this.setData({ cutoff: !!menu.cutoff });
        this.syncWithMenu(menu);
      })
      .catch(() => {
        // 拉不到就不提示，提交时服务端仍会拦
      });
  },

  /** 把购物车里的行按当前菜单（价格快照 + 规格内容）重算一遍 */
  syncWithMenu(menu) {
    const byComboId = {};
    (menu.items || []).forEach((item) => {
      byComboId[String(item.comboId)] = item;
    });
    const cart = cartUtil.load();
    const kept = [];
    const dropped = [];

    cart.items.forEach((item) => {
      const menuItem = byComboId[String(item.comboId)];
      if (!menuItem) {
        // 商家把它撤出这份菜单了：留着只会在提交时被服务端打回
        dropped.push(item.name);
        return;
      }
      const specDeltas = [];
      let optionMissing = false;
      (item.optionIds || []).forEach((optionId) => {
        const option = findSpecOption(menuItem, optionId);
        if (!option) {
          optionMissing = true;
          return;
        }
        specDeltas.push(Number(option.priceDelta || 0));
      });
      if (optionMissing) {
        dropped.push(item.name + '（规格已调整）');
        return;
      }
      kept.push(Object.assign({}, item, {
        price: Number(menuItem.price || 0),
        specDeltas,
      }));
    });

    cart.items = kept;
    cartUtil.save(cart);

    if (dropped.length) {
      const text = dropped.length === 1
        ? dropped[0] + ' 已不在今日菜单，已为你移除'
        : dropped.length + ' 件商品已不在今日菜单，已为你移除';
      wx.showToast({ title: text, icon: 'none', duration: 2500 });
    }
    if (!kept.length) {
      wx.navigateBack();
      return;
    }
    this.setData({
      lines: this.buildLines(cart),
      count: cartUtil.count(cart),
      goodsAmountText: yuan(cartUtil.goodsAmount(cart)),
    });
    this.recalc();
  },

  /** 购物车行 → 确认页展示行。单价 = 菜单快照价 + 规格差价 */
  buildLines(cart) {
    return cart.items.map((item) => {
      const specDelta = (item.specDeltas || []).reduce((s, v) => s + Number(v || 0), 0);
      const unit = Number(item.price || 0) + specDelta;
      return {
        key: cartUtil.lineKey(item.comboId, item.optionIds),
        name: item.name,
        specText: item.specText,
        qty: item.qty,
        optionIds: item.optionIds || [],
        comboId: item.comboId,
        lineText: yuan(unit * item.qty),
      };
    });
  },

  /** 默认地址：配送单必须有一个，否则提交时会被服务端打回 */
  loadAddress() {
    const picked = wx.getStorageSync(SELECTED_ADDRESS_KEY);
    if (picked) {
      wx.removeStorageSync(SELECTED_ADDRESS_KEY);
    }
    return request({ url: '/address/v1/mine' })
      .then((list) => {
        const all = list || [];
        // 能不能用由服务端判定（审核状态 × 地址启用 × 区域启用），页面不再自己拼接判断
        const usable = all.filter((a) => a.usable);
        let address = null;
        if (picked) {
          const found = all.find((a) => a.id === picked);
          if (found && found.usable) {
            address = found;
          } else if (found && found.unusableReason) {
            wx.showToast({ title: found.unusableReason, icon: 'none' });
          }
        }
        if (!address && usable.length) {
          address = usable[0];
        }
        this.setData({ address });
        this.recalc();
      })
      .catch(() => {
        // 地址拉不到不影响自取单提交，不弹错
      });
  },

  recalc() {
    const deliveryFee = this.data.deliveryType === 'delivery' ? this.data.deliveryFee : 0;
    const cart = cartUtil.load();
    // 合计 = 商品 + 配送费 − 优惠。优惠额由服务端试算给出，页面不自己按券面再算一遍
    const total = cartUtil.goodsAmount(cart) + deliveryFee - this.data.discountAmount;
    const canSubmit = !this.data.cutoff && (this.data.deliveryType === 'delivery'
      ? !!this.data.address
      : !!this.data.pickupSlot);
    this.setData({
      deliveryFeeText: yuan(deliveryFee),
      totalAmountText: yuan(total < 0 ? 0 : total),
      canSubmit,
    });
  },

  onSwitchType(e) {
    this.setData({ deliveryType: e.currentTarget.dataset.type });
    this.recalc();
  },

  onPickSlot(e) {
    this.setData({ pickupSlot: e.currentTarget.dataset.slot });
    this.recalc();
  },

  onOpenAddress() {
    wx.navigateTo({ url: '/pages/address/list?mode=select' });
  },

  onRemarkInput(e) {
    this.setData({ remark: (e.detail.value || '').slice(0, 100) });
  },

  onSubmit() {
    if (this.data.submitting) {
      return;
    }
    // 兜底：正常路径已在加购 / 结算拦过，这里防的是页面栈里的旧页面
    if (app.blockIfNotApproved('账号审核中，通过后才能下单')) {
      return;
    }
    if (this.data.cutoff) {
      wx.showToast({ title: '已截单，请重新选择', icon: 'none' });
      return;
    }
    if (!this.data.canSubmit) {
      wx.showToast({
        title: this.data.deliveryType === 'delivery' ? '请选择收货地址' : '请选择取餐时段',
        icon: 'none',
      });
      return;
    }
    // 总份数兜底：商家可能在下单途中把上限调小，购物车那几个入口是按旧值拦的
    const limit = Number((app.globalData.config || {}).orderMaxQtyTotal) || 20;
    if (this.data.count > limit) {
      wx.showToast({ title: '一单最多 ' + limit + ' 份，请返回调整', icon: 'none' });
      return;
    }
    // 自取单不强制留手机号：到店报 4 位取餐码即可核销，电话不是必要信息。
    // 账号里填过号会带进订单快照，商家仍能在售后窗口内联系到人
    this.setData({ submitting: true });
    // 先弹授权框、再上遮罩：showLoading 的 mask 会盖住页面，
    // 授权框夹在中间会让用户看到一次突兀的闪烁。拿到结果无论如何都继续下单
    requestSubscribe(this.data.deliveryType).then(() => this.submitOrder());
  },

  submitOrder() {
    // loading 遮罩：挡住页面上的其他点击，配合按钮禁用双保险防重复提交
    wx.showLoading({ title: '提交中', mask: true });
    const data = {
      serveDate: this.data.serveDate,
      deliveryType: this.data.deliveryType,
      addressId: this.data.deliveryType === 'delivery' ? this.data.address.id : null,
      pickupSlot: this.data.deliveryType === 'pickup' ? this.data.pickupSlot : null,
      remark: this.data.remark,
      requestId: this.data.requestId,
      items: this.data.lines.map((line) => ({
        comboId: line.comboId,
        qty: line.qty,
        optionIds: line.optionIds,
      })),
      couponItemId: this.data.couponItemId,
    };

    request({ url: '/order/v1', method: 'POST', data })
      .then((order) => {
        wx.hideLoading();
        cartUtil.clear();
        wx.redirectTo({ url: '/pages/order/result?orderId=' + order.orderId });
      })
      .catch((err) => {
        wx.hideLoading();
        app.toastError(err);
        this.setData({ submitting: false });
        // 券刚被别的订单用掉 / 恰好过期：刷新券列表并取消选择，
        // 让用户看到「这张券不能用了」而不是反复点提交。
        // **不自动换一张** —— 换一张等于替他花钱
        if (this.data.couponItemId) {
          this.loadCoupons(this.data.lines);
        }
      });
  },
});
