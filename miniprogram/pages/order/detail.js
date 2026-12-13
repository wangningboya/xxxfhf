const app = getApp();
const { request } = require('../../utils/request');
const { yuan, timeLabel, payHint } = require('../../utils/format');
const dict = require('../../utils/dict');
const payMethod = require('../../utils/pay-method');

Page({
  data: {
    orderId: '',
    order: null,
    lines: [],
    totalText: '0.00',
    goodsText: '0.00',
    specText: '0.00',
    feeText: '0.00',
    busy: false,
    /** 订单流转节点：只含订单本身的状态变化，不含推送投递记录 */
    timeline: [],
    /** 自取点与商家电话（全局配置，留空不渲染） */
    shopAddress: '',
    shopPhone: '',
    /** 退款信息：待退款/已退款时才有，其它状态为 null（整块不渲染） */
    refundInfo: null,
    /** 顶部付款提示（4.10）：文案与配色都由 format.payHint 一处给出 */
    payText: '',
    payTone: '',
  },

  onLoad(options) {
    this.setData({ orderId: options.orderId || '' });
  },

  onShow() {
    this.load();
  },

  load(done) {
    // 下拉刷新要在请求真正结束后才收起转圈：提前 stop 会让「拉了但没变化」看着像卡住
    const finish = () => {
      if (typeof done === 'function') {
        done();
      }
    };
    if (!this.data.orderId) {
      finish();
      return;
    }
    app.loadConfig().then((config) => {
      if (!config) {
        return;
      }
      this.setData({
        shopAddress: config.shopAddress || '',
        shopPhone: config.shopPhone || '',
      });
    });
    request({ url: '/order/v1/detail?orderId=' + this.data.orderId })
      .then((order) => {
        const lines = (order.items || []).map((item) => ({
          name: item.name,
          qty: item.qty,
          priceText: yuan(item.price),
          dishesText: (item.dishes || []).map((d) => d.name + '×' + d.qty).join('、'),
          specText: (item.specs || []).map((s) => s.groupName + '：' + s.optionName).join('　'),
        }));

        // 退款信息（v3.71）。顶部状态卡片只写「收款：已退款」，用户想知道的三件事
        // ——退了多少钱、什么时候退的、退到哪——它一个都没答，等于还得再问一遍商家。
        //
        // 只用金额 / 方式 / 原因 / 时间四项：服务端同时返回的 refundRemark 与
        // refundOperatorName 是商家的内部记账口径（退到哪个账户、谁经手），
        // 顾客端一律不渲染。
        //
        // refundAmount 为空的是 v3.49 之前的历史单，按订单合计对待 —— 与商家端同一口径，
        // 两边算法不一致会让同一笔退款在顾客和商家那里显示成两个数。
        const isRefunded = order.payStatus === 'refunded';
        const isRefunding = order.payStatus === 'refunding';
        const refundAmount = order.refundAmount == null ? order.totalAmount : order.refundAmount;
        // 顶部付款提示（4.10）：判据也在 payHint 里 —— 份数已释放时它返回空，
        // 让下面那张既有的「付款已超时」告警卡说话，不两句话讲同一个事实
        const hint = payHint(order);

        this.setData({
          order,
          lines,
          payText: hint.text,
          payTone: hint.tone,
          // 券名由服务端反查（订单不存券名快照，券名会改）；
          // 只有真用了券才有值，null 时前端整块不渲染
          couponName: order.couponName || '',
          totalText: yuan(order.totalAmount),
          goodsText: yuan(order.goodsAmount),
          specText: yuan(order.specAmount),
          feeText: yuan(order.deliveryFee),
          // 优惠：未用券时 discountText 为空，那一行整行不渲染（不显示「优惠 ¥0」——
          // 一行恒为 0 的金额只会让人以为有活动）
          discountText: order.discountAmount ? yuan(order.discountAmount) : '',
          originalText: yuan(order.originalAmount),
          // 取送方式的中文名也走字典，商家可以把「自取」改成「到店拿」
          deliveryTypeText: dict.label(
            'delivery_type',
            order.deliveryType,
            order.deliveryType === 'delivery' ? '配送' : '自取'
          ),
          refundInfo:
            isRefunded || isRefunding
              ? {
                  done: isRefunded,
                  amountText: yuan(refundAmount),
                  // 少退才需要摆出订单合计：相等时多一行「订单合计」只是重复
                  partial: isRefunded && refundAmount < order.totalAmount,
                  totalText: yuan(order.totalAmount),
                  // 历史单没记方式/原因，显示「未记录」而不是按取消猜 —— 假数据比空值更坏
                  methodText: order.refundMethodLabel || '未记录',
                  reasonText: order.refundReasonLabel || '未记录',
                  timeText: isRefunded ? timeLabel(order.refundedAt) : '',
                }
              : null,
        });
        this.loadTimeline();
      })
      .catch((err) => {
        app.toastError(err);
      })
      .then(finish);
  },

  /**
   * 下拉刷新（`F-E12`）。
   *
   * 只做下拉、**不做自动轮询** —— 用户明确只要这个。等接单、等出餐时
   * 原来只能退出重进，与「我的订单」列表的行为也不一致（那边一直有下拉）。
   * 口径与列表页相同：`load(done)` → 请求结束 → 收起。
   */
  onPullDownRefresh() {
    this.load(() => wx.stopPullDownRefresh());
  },

  /**
   * 订单进度时间轴。
   *
   * 接口只返回 log_type='order' 的节点，推送投递记录（event.notify / notify_fail）
   * 在服务端就滤掉了 —— 把「通知未送达」摆给用户看，等于系统自认没做到。
   *
   * 失败静默：时间轴是补充信息，订单状态本身已经显示在顶部状态卡片里，
   * 不该因为它拉不到就弹一个错误。
   */
  loadTimeline() {
    request({ url: '/order/v1/' + this.data.orderId + '/timeline' })
      .then((rows) => {
        const timeline = (rows || []).map((row) => ({
          id: row.id,
          // 有前状态就取「变成了什么」（已接单 / 待取餐）；下单这类没有前状态，
          // 用动作名「下单」—— 直接显示 toStatusLabel 会变成「待接单」，看着像还没下单
          label: row.fromStatusLabel ? row.toStatusLabel : row.actionLabel,
          timeText: timeLabel(row.createdAt),
          remark: row.remark || '',
        }));
        this.setData({ timeline });
      })
      .catch(() => {});
  },

  /**
   * 我已完成付款。
   *
   * 先让用户选收款方式（微信 / 支付宝 / 现金），**漏选不许提交** ——
   * 服务端已把方式设为必填，没带值的请求会直接 400。
   * 这里主动拦下来，是为了在弹窗取消时安静返回，而不是让用户看到一个报错。
   */
  onClaimPaid() {
    if (this.data.busy) {
      return;
    }
    payMethod
      .choose()
      .then((method) => {
        this.setData({ busy: true });
        return request({
          url: '/order/v1/claim-paid',
          method: 'POST',
          data: { orderId: this.data.orderId, payMethod: method },
        });
      })
      .then(() => {
        wx.showToast({ title: '已告诉商家', icon: 'success' });
        this.load();
      })
      .catch((err) => {
        // 用户在三选一里点了取消，不是错误
        if (!err || !err.cancelled) {
          app.toastError(err);
        }
      })
      .then(() => {
        this.setData({ busy: false });
      });
  },

  /**
   * 取消 / 申请取消。
   *
   * 三档（需求 4.9）：待接单随时直接取消；已接单在截单前也能直接取消；
   * 已接单且已过截单只能提交申请，等商家批 —— 文案必须区分，
   * 否则用户以为取消了，商家那边其实还在备菜。
   */
  onCancel() {
    const order = this.data.order || {};
    const applyOnly = order.status === 'accepted' && order.cutoff;
    wx.showModal({
      title: applyOnly ? '申请取消' : '取消订单',
      editable: true,
      // 说明不能写进 content —— editable 为 true 时 content 是输入框初始值，
      // 顾客不改直接点确定，整句说明会被当取消原因提交给商家。
      // 顾客端保持一步点击：后果压进 placeholder。
      // 不再提「份数释放」——那是库存口径，顾客看不到也不需要知道；
      // 直接取消这一分支没有后果要交代，就提示这里填什么。
      placeholderText: applyOnly ? '需商家同意' : '取消原因（可不填）',
      success: (res) => {
        if (!res.confirm) {
          return;
        }
        if (this.data.busy) {
          return;
        }
        this.setData({ busy: true });
        request({
          url: '/order/v1/cancel',
          method: 'POST',
          data: { orderId: this.data.orderId, reason: res.content || '' },
        })
          .then((order) => {
            const requested = order.cancelRequested;
            wx.showToast({
              title: requested ? '已提交申请，等商家处理' : '已取消',
              icon: 'none',
            });
            this.load();
          })
          .catch((err) => {
            app.toastError(err);
          })
          .then(() => {
            this.setData({ busy: false });
          });
      },
    });
  },

  onCopyOrderNo() {
    wx.setClipboardData({ data: this.data.order.orderNo });
  },

  /** 拨商家电话：要收款账号、改地址、取消沟通都靠它 */
  onCallShop() {
    const phone = this.data.shopPhone;
    if (!phone) {
      return;
    }
    wx.makePhoneCall({ phoneNumber: phone, fail: () => {} });
  },

  onCopyAddress() {
    if (this.data.shopAddress) {
      wx.setClipboardData({ data: this.data.shopAddress });
    }
  },
});
