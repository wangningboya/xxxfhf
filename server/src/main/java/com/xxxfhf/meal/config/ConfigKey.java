package com.xxxfhf.meal.config;

/**
 * 配置项键名，与 deploy/mysql/init/02-data.sql 的初始数据一一对应。
 *
 * 配置值统一存 TEXT，JSON 类配置（数组 / 对象）在读取时解析。
 * 键名一旦投入使用不要改，改键等于丢配置。
 */
public final class ConfigKey {

    private ConfigKey() {
    }

    /** 截单时间 HH:mm，作用于供餐日的前一天 */
    public static final String CUTOFF_TIME = "cutoffTime";
    /** 供餐时段承诺文案，如「午饭前」 */
    public static final String SERVE_TIME_TEXT = "serveTimeText";
    /** 自取可选时段，JSON 数组 */
    public static final String PICKUP_SLOTS = "pickupSlots";
    /** 配送费（分） */
    public static final String DELIVERY_FEE = "deliveryFee";
    /**
     * 每份盒饭的包装成本（分）：餐盒与打包袋。
     *
     * <p>**不是一个收费项**，只在算毛利时扣掉，用户端看不到、也不收这笔钱。
     * 单算原料会让毛利率系统性虚高几个点，而「要不要涨价」正是看这个数决定的。
     * 0 表示不核算包装；缺失时按 {@link #PACKAGE_COST_DEFAULT} 取默认值。
     */
    public static final String PACKAGE_COST = "packageCost";
    /** 包装成本默认 80 分（一次性餐盒 + 打包袋的常见价位） */
    public static final int PACKAGE_COST_DEFAULT = 80;
    public static final String SHOP_NAME = "shopName";
    public static final String SHOP_NOTICE = "shopNotice";
    /**
     * 店铺地址（自取点）。自取单在下单成功页、订单详情与「可以取餐了」推送里展示。
     * 留空表示商家还没填，前端不渲染该行，不显示「未设置」。
     */
    public static final String SHOP_ADDRESS = "shopAddress";
    /**
     * 商家联系电话。用户端首页与订单详情提供「拨打电话」。
     *
     * 前置需求里反复出现「转账请联系商家获取收款账号」「请联系商家添加地址」，
     * 若小程序内没有拨号入口，这些话全都落不了地。
     */
    public static final String SHOP_PHONE = "shopPhone";
    /** 未付款订单释放份数的等待分钟数 */
    public static final String PREPAY_RELEASE_MINUTES = "prepayReleaseMinutes";
    /**
     * 取消申请超时自动同意的等待小时数。
     *
     * 0 表示关闭自动同意。设这个兜底是因为：申请悬挂时订单卡在待接单，
     * 份数一直被占着，商家忘了批就等于这份盒饭永远卖不出去。
     */
    public static final String CANCEL_REQUEST_TIMEOUT_HOURS = "cancelRequestTimeoutHours";
    /** 停业的供餐日列表，JSON 数组，如 ["2026-12-01"] */
    public static final String CLOSED_DATES = "closedDates";
    /**
     * 允许进入本店的微信群 openGId 白名单，JSON 数组。
     *
     * 准入校验只认这里登记过的群：群卡片被转发到别的群，解出的 openGId 不在此列表即拒绝。
     * 空数组表示「还没有登记任何群」，此时只允许邀请码进入。
     */
    public static final String GROUP_OPEN_IDS = "groupOpenIds";
    /**
     * 订阅消息模板配置，JSON 对象。键为通知类型（see NotifyType.code），值为
     * { templateId, page, fields }。
     *
     * 默认空对象 {} —— 模板 ID 必须去小程序后台申请（F-I01），没申请到之前
     * 系统照常运行，只是不发通知，不会报错。
     */
    public static final String SUBSCRIBE_TEMPLATES = "subscribeTemplates";

    /* ---------------- 业务限制（商家可在后台调整，即时生效） ---------------- */

    /**
     * 一单最多几种盒饭。
     *
     * 这三个份数上限是**互为独立**的三道闸，不是一道闸的三种写法：
     * 「最多几种」管购物车里有多少行，「每种最多几份」管单行数量，
     * 「一单总份数」管所有行加起来 —— 只配其中一两个都会留下敞口。
     */
    public static final String ORDER_MAX_ITEM_KINDS = "orderMaxItemKinds";
    public static final int ORDER_MAX_ITEM_KINDS_DEFAULT = 4;

    /** 单个盒饭一次最多几份 */
    public static final String ORDER_MAX_QTY_PER_ITEM = "orderMaxQtyPerItem";
    public static final int ORDER_MAX_QTY_PER_ITEM_DEFAULT = 5;

    /**
     * 一单总份数上限（所有明细份数之和）。
     *
     * 代客下单不受此项与 {@link #ORDER_MAX_QTY_PER_ITEM}、{@link #ORDER_MAX_ITEM_KINDS} 约束：
     * 团餐场景一次几十份是正常需求，数量由商家对着电话自己把关，系统只兜住当日剩余份数。
     */
    public static final String ORDER_MAX_QTY_TOTAL = "orderMaxQtyTotal";
    public static final int ORDER_MAX_QTY_TOTAL_DEFAULT = 20;

    /**
     * 每人每天（按**供餐日**）最多创建几个订单。
     *
     * <p>上面三道闸都只压得住一单之内的量：4 种 × 5 份 = 20 份一单，连开 10 单就是 200 份，
     * 每一单都合规却能把当日库存占光。这一项补的是「人」这一维度。
     *
     * <p><b>计数口径</b>：同一 {@code user_id} + 同一 {@code serve_date}，状态属于
     * {@code OrderQuery.DAILY_COUNT_STATUSES}（待接单 / 已接单 / 待取餐 / 已完成）。
     * 取消与拒单不计，名额立刻释放 —— 下错单取消后还能重下。
     *
     * <p>代客下单不受本项约束，与三道份数闸同一处理。
     *
     * <p><b>与上面三项的区别</b>：本项上限 {@link #USER_DAILY_ORDER_LIMIT_MAX}（99）
     * **不等于默认值**（3），商家可自由上下调，不需要改代码。
     */
    public static final String USER_DAILY_ORDER_LIMIT = "userDailyOrderLimit";
    public static final int USER_DAILY_ORDER_LIMIT_DEFAULT = 3;
    /** 可填上限：与默认值解耦，不沿用「上限 = 默认值」的旧惯例 */
    public static final int USER_DAILY_ORDER_LIMIT_MAX = 99;

    /** 盒饭里单个菜品的份数上限（例汤 2 份是常态，这里防的是误填 200 份） */
    public static final String COMBO_DISH_MAX_QTY = "comboDishMaxQty";
    public static final int COMBO_DISH_MAX_QTY_DEFAULT = 99;

    /** 一次批量接单 / 批量拒单的订单数上限，两个入口共用 */
    public static final String ORDER_BATCH_LIMIT = "orderBatchLimit";
    public static final int ORDER_BATCH_LIMIT_DEFAULT = 20;

    /** 邀请码有效期上限（小时）。720 = 30 天，防「永不过期」的码在群里长期流传 */
    public static final String INVITE_MAX_EXPIRE_HOURS = "inviteMaxExpireHours";
    public static final int INVITE_MAX_EXPIRE_HOURS_DEFAULT = 24 * 30;

    /* ---------------- 对账与结账 ---------------- */

    /**
     * 结账最晚可到几天后：0 = 只能结「今天及更早」。
     *
     * <p><b>方向</b>：这个数是把边界**往后放** N 天，不是往前补 N 天 ——
     * 往前（昨天、前天）本来就不受限制，没有「提前多少天」可配。
     *
     * <p>正常营业应保持 0：明天那一批还没送出去，冻结下来的不是成交，是计划。
     * 设成大于 0 的唯一合理用途是**测试**——次日预订制下，手上真正有单的是明天那批，
     * 不放宽就只能等到第二天才能验结账流程。
     *
     * <p>读取侧把值卡在 0~7：配错成 365 就等于把一整年的账都允许提前冻结，
     * 而这是个一旦点下就留版本、只能靠重结纠正的动作。
     */
    public static final String FINANCE_CLOSE_AHEAD_DAYS = "financeCloseAheadDays";
    public static final int FINANCE_CLOSE_AHEAD_DAYS_DEFAULT = 0;
    /** 上限：够测就行，再多就是给误操作留空间 */
    public static final int FINANCE_CLOSE_AHEAD_DAYS_MAX = 7;
}
