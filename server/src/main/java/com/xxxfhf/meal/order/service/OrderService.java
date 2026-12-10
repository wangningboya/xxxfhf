package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.address.domain.Address;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.AuditHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.common.MaskUtil;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.service.CouponCalc;
import com.xxxfhf.meal.coupon.service.CouponService;
import com.xxxfhf.meal.coupon.service.CouponSettleService;
import com.xxxfhf.meal.dict.domain.DictCodes;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.goods.domain.Combo;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.SpecOption;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.domain.ComboSnapshot;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import com.xxxfhf.meal.menu.domain.DateParam;
import com.xxxfhf.meal.menu.domain.MenuStatus;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.AddressSnapshot;
import com.xxxfhf.meal.order.domain.CancelRequest;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderQuery;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.OrderTransition;
import com.xxxfhf.meal.order.domain.PayMethod;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RefundReason;
import com.xxxfhf.meal.order.domain.RegionSnapshot;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.print.service.QrCodeService;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 下单与用户端订单操作。
 *
 * 这个类里最要紧的三件事，顺序不能乱：
 * 1. **先占份再建单**，两者同一事务 —— 占了份没订单、或有订单没占份，都会让份数永久错位
 * 2. **占份用条件更新**，不做「先查剩余再减」
 * 3. **金额一律在分上算**，不出现浮点
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    /** 订单号 / 取餐码撞唯一索引时的重试次数 */
    private static final int INSERT_RETRY = 5;

    private final OrderMapper orderMapper;
    private final DailyMenuMapper menuMapper;
    private final AddressService addressService;
    private final UserMapper userMapper;
    private final ServeDateClock clock;
    private final ConfigService configService;
    private final OrderNumberService numberService;
    private final AccessGuard accessGuard;
    private final NotifyService notifyService;
    private final DictService dictService;
    private final OrderStatusLogService statusLogService;
    private final ContentSecurityService contentSecurity;
    /** 标签上的小程序码，建单后台生成（见 QrCodeService） */
    private final QrCodeService qrCodeService;
    /**
     * 日结快照的差异留痕（P0-1）。
     *
     * <p>挂在状态真正被改的地方，而不是各个调用方 —— 用户取消、系统过期关单都不经过
     * admin 服务，只在上层挂钩必然漏。漏的那一条正好是「已结账日账变形却查不出来」。
     */
    private final FinanceSnapshotService snapshotService;
    /**
     * 操作人姓名解析（v3.71）。
     *
     * <p>只为一件事：订单详情要显示「谁退的这笔钱」。姓名口径（昵称优先、其次账号、
     * 再退 id）已经在 {@link AuditService} 里定死一份，这里不另写一套 ——
     * 两套口径迟早会分叉，同一笔退款在审计页和订单详情里显示成两个人。
     */
    private final AuditService auditService;

    /**
     * 优惠券。下单要用它**验券**（可用性 + 金额试算），
     * 而 {@link CouponSettleService} 负责锁券与终态结算 —— 两者分开是因为
     * 模板能独立建、独立发，不该因为订单模块改动而受影响。
     */
    private final CouponService couponService;
    private final CouponSettleService couponSettleService;
    /**
     * 盒饭库。只用来取**商品分类**（{@code category_code}）落进 {@code items[].category} 快照：
     * 分类券按它判定范围，商家改了分类也不能让历史订单的券归属漂移。
     */
    private final ComboMapper comboMapper;

    public OrderService(OrderMapper orderMapper, DailyMenuMapper menuMapper,
                        AddressService addressService, UserMapper userMapper, ServeDateClock clock,
                        ConfigService configService, OrderNumberService numberService,
                        AccessGuard accessGuard, NotifyService notifyService,
                        DictService dictService, OrderStatusLogService statusLogService,
                        ContentSecurityService contentSecurity, QrCodeService qrCodeService,
                        FinanceSnapshotService snapshotService, AuditService auditService,
                        CouponService couponService, CouponSettleService couponSettleService,
                        ComboMapper comboMapper) {
        this.orderMapper = orderMapper;
        this.menuMapper = menuMapper;
        this.addressService = addressService;
        this.userMapper = userMapper;
        this.clock = clock;
        this.configService = configService;
        this.numberService = numberService;
        this.accessGuard = accessGuard;
        this.notifyService = notifyService;
        this.dictService = dictService;
        this.statusLogService = statusLogService;
        this.contentSecurity = contentSecurity;
        this.qrCodeService = qrCodeService;
        this.snapshotService = snapshotService;
        this.auditService = auditService;
        this.couponService = couponService;
        this.couponSettleService = couponSettleService;
        this.comboMapper = comboMapper;
    }

    /* ==================== 下单 ==================== */

    /**
     * 创建订单。
     *
     * 顺序：幂等检查 → 日期与截单 → 每日单数 → 明细与规格 → 地址或自取时段 → 金额 → 占份 → 建单。
     * 占份放在最后一步之前，是因为前面的校验失败不该先占住别人的份数。
     */
    @Transactional
    public OrderView create(Long userId, CreateCommand cmd) {
        accessGuard.requireApproved(userId);
        return doCreate(userId, cmd, false, false, false);
    }

    /**
     * 代客下单（F-H06）：商家替用户下单。
     *
     * 与自助下单的区别只有三处：
     * 1. **不看截单时间** —— 顾客微信上临时说「给我来一份」，往往已经过了截单点，
     *    这恰恰是代客下单最常见的场景；截单是给顾客自助下单设的闸，不该把商家也挡在外面。
     * 2. 发起人换成操作人，但目标用户必须已通过审核，否则等于商家从后门绕过自己的审核。
     * 3. **可以强制下单**（{@code force}，N-44）—— 地址已停用或所在区域已停用时仍然放行。
     *    商家在电话里已经和顾客确认过送哪，拦死等于用系统规则否定线下判断；
     *    放行会在时间轴留一条「商家强制下单：<原因>」，事后能复盘。
     * 4. **不卡份数**（{@code proxy=true}）—— 三种份数上限（几种 / 每种几份 / 一单总份数）
     *    与「每人每天最多几单」全部不校验。团餐一单几十份、一天替同一个人下好几单
     *    都是正常需求，数量由商家对着电话自己把关；
     *    系统只兜住当日剩余份数这一条物理约束。
     *
     * 停业、限量、菜单发布状态一概照旧校验 —— 这几条是「有没有得卖」，与谁来下单无关。
     */
    @Transactional
    public OrderView createForUser(Long targetUserId, CreateCommand cmd, boolean force) {
        accessGuard.requireApproved(targetUserId);
        OrderView view = doCreate(targetUserId, cmd, true, force, true);
        // 代客下单的对象多半是不会用小程序的人：不主动说一声，他既不知道单已下上，
        // 也不知道几点取、多少钱。只落站内消息，不推订阅（多半没授权）—— v3.50
        if (view != null && view.orderId() != null) {
            notifyService.proxyCreated(orderMapper.selectById(view.orderId()));
        }
        return view;
    }

    private OrderView doCreate(Long userId, CreateCommand cmd, boolean skipCutoff, boolean force,
                               boolean proxy) {
        String requestId = trimToNull(cmd.requestId());
        if (requestId != null && requestId.length() > 64) {
            throw BizException.param("提交有点问题，请返回重试");
        }
        // 幂等：同一个请求号已经建过单，直接返回那一单，不再占份
        if (requestId != null) {
            Order existing = findByRequestId(requestId);
            if (existing != null) {
                if (!userId.equals(existing.getUserId())) {
                    throw BizException.conflict("这单已用其他账号提交，请返回重试");
                }
                return toView(existing);
            }
        }

        LocalDate serveDate = DateParam.parse(cmd.serveDate(), "供餐日期");
        if (serveDate == null) {
            serveDate = clock.tomorrow();
        }
        // 只有明天可下单：后天只能预览，今天 / 过去则是已经结束（需求 4.5、4.6）
        LocalDate tomorrow = clock.tomorrow();
        if (serveDate.isBefore(tomorrow)) {
            throw BizException.conflict("该供餐日的下单已结束，请重新选择");
        }
        if (serveDate.isAfter(tomorrow)) {
            throw BizException.param("当前只能预订明天的餐，后天的菜单明天才开放下单");
        }
        if (!skipCutoff && clock.isCutoff(serveDate)) {
            throw BizException.conflict("今天的下单已截止，请明日再来");
        }
        if (clock.isClosed(serveDate)) {
            throw BizException.conflict("该供餐日门店暂停供应");
        }

        // 每人每天（按供餐日）最多几单：代客下单不受限，与三道份数闸同一处理。
        // 放在份数校验之前 —— 单数超限是更外层的原因，同时超限时不该先报「一单最多 5 份」；
        // 也必须在幂等检查之后：重复提交（双击）要返回原单，不能被自己刚下的那一单挤掉。
        if (!proxy) {
            int dailyLimit = configService.getPositiveInt(
                    ConfigKey.USER_DAILY_ORDER_LIMIT, ConfigKey.USER_DAILY_ORDER_LIMIT_DEFAULT);
            Long used = orderMapper.selectCount(Wrappers.<Order>lambdaQuery()
                    .eq(Order::getUserId, userId)
                    .eq(Order::getServeDate, serveDate)
                    .in(Order::getStatus, OrderQuery.DAILY_COUNT_STATUSES));
            // selectCount 生产上不会返回 null；单测里 Mockito 默认返回 null，兜一层免得拆箱 NPE
            long counted = used == null ? 0L : used;
            if (counted >= dailyLimit) {
                throw BizException.param("每人每天最多 " + dailyLimit + " 单，当前已下 " + counted + " 单");
            }
        }

        List<OrderItem> items = buildItems(serveDate, cmd.items(), proxy);

        String deliveryType = normalizeDeliveryType(cmd.deliveryType());
        AddressSnapshot addressSnapshot = null;
        RegionSnapshot regionSnapshot = null;
        Long regionId = null;
        String pickupSlot = null;
        /** 强制下单时的原因，用于时间轴留痕；正常下单为 null */
        String forcedReason = null;

        if ("delivery".equals(deliveryType)) {
            if (cmd.addressId() == null) {
                throw BizException.param("配送单必须选择收货地址");
            }
            // 地址能不能用只看这一处（可用性口径见技术文档 4.17）：
            // 审核状态 × 地址启用 × 区域启用，三者在 AddressService 里相乘
            AddressService.AddressCheck check =
                    addressService.requireUsableForOrder(cmd.addressId(), userId, force);
            Address address = check.address();
            if (!check.usability().usable()) {
                // 能走到这里只可能是 force = 真（否则上面已经抛了），记下来是为了留痕
                forcedReason = check.usability().label();
            }
            regionId = address.getRegionId();
            regionSnapshot = new RegionSnapshot(address.getRegionId(), address.getRegionName());
            addressSnapshot = new AddressSnapshot(address.getContactName(), address.getPhone(),
                    address.getDetail(), address.getRegionName(), address.getTag());
        } else {
            pickupSlot = requirePickupSlot(cmd.pickupSlot());
            // 自取单没有地址，电话不强制填：取餐靠 4 位取餐码核销，商家不需要电话也能履约
            // （隐私整改 P0-08；微信《收集用户手机号规范》里「到店点餐/取餐」手机号非必要）
            addressSnapshot = pickupSnapshot(userMapper.selectById(userId));
        }

        int goodsAmount = 0;
        int specAmount = 0;
        for (OrderItem item : items) {
            goodsAmount += item.lineGoodsAmount();
            specAmount += item.lineSpecAmount();
        }
        int deliveryFee = "delivery".equals(deliveryType)
                ? Math.max(0, configService.getInt(ConfigKey.DELIVERY_FEE, 0)) : 0;

        // 券校验放在份数**之后**（口径见优惠券需求 5.4）：份数不够是「这单根本下不了」，
        // 券不适用是「这单可以下但券用不了」。先报前者，用户改份数后重试；若先报券，
        // 用户改完券又被告知没份了，白折腾一轮。
        LocalDateTime now = LocalDateTime.now();
        UserCoupon usedCoupon = null;
        int discountAmount = 0;
        if (cmd.couponItemId() != null) {
            UserCoupon item = couponService.requireUsableItem(userId, cmd.couponItemId(), now);
            Coupon coupon = couponService.require(item.getCouponId());
            // 与确认页试算调**同一个方法**：两边各算一次，就是「页面减 3 元、提交后减 2 元」
            // 这类投诉的唯一来源，而两边各自看都「算对了」
            CouponCalc.Result calc = CouponCalc.evaluate(items, coupon,
                    item.getStartAt(), item.getExpireAt(), now);
            if (!calc.usable()) {
                throw BizException.param("这张券不能用于本单：" + calc.reasonText()
                        + (calc.applyAmount() > 0 ? "（本单可用金额 ¥" + yuan(calc.applyAmount()) + "）" : ""));
            }
            // 兜底再校验一次：券额 ≥ 可用金额时静默封顶为「可用金额 − 1 分」，不报错。
            // 0 元单会击穿六桶，这条在 CouponCalc 里已实现，这里只断言它没被绕过
            if (calc.discountAmount() <= 0 || calc.discountAmount() >= calc.applyAmount()) {
                throw BizException.param("这张券算不出有效优惠，请刷新后重新选择");
            }
            usedCoupon = item;
            discountAmount = calc.discountAmount();
        }

        // 占份：条件更新，任何一项占到 0 行就整单失败并回滚
        occupyStock(serveDate, items);

        Order order = new Order();
        order.setRequestId(requestId);
        order.setUserId(userId);
        order.setServeDate(serveDate);
        order.setDeliveryType(deliveryType);
        order.setRegionId(regionId);
        order.setRegionSnapshot(regionSnapshot);
        order.setAddressSnapshot(addressSnapshot);
        order.setItems(items);
        order.setGoodsAmount(goodsAmount);
        order.setSpecAmount(specAmount);
        order.setDeliveryFee(deliveryFee);
        order.setDiscountAmount(discountAmount);
        // 券后应付：全系统（六桶、勾稽、退款上限、日结快照、经营分析、渠道汇总）都读这一列，
        // 让它继续表示「原价」就要在每一处再减一次优惠 —— 六处各减一次，迟早漏一处
        order.setTotalAmount(goodsAmount + specAmount + deliveryFee - discountAmount);
        order.setStatus(OrderStatus.PENDING_ACCEPT);
        order.setCancelRequested(false);
        order.setPayStatus(PayStatus.UNPAID);
        // 收款方式不在这里预置：下单时还没付钱，方式由用户点「我已完成付款」时选（需求 4.10）
        order.setPickupSlot(pickupSlot);
        order.setStockReleased(false);
        String remark = trimToNull(cmd.remark());
        requireContentOk(userId, remark, "备注包含违规内容，请修改后再提交");
        order.setRemark(truncate(remark, 255));
        order.setCreatedAt(now);

        insertWithRetry(order, serveDate);
        // 锁券与占份、落单在同一个事务里：事务回滚时券一起回滚，不会出现「券锁了、单没了」。
        // 顺序放在落单之后，是因为锁券要写 lock_order_id —— 订单主键这时才有值
        if (usedCoupon != null) {
            couponSettleService.lockForOrder(userId, usedCoupon.getId(), order.getId());
        }
        // 时间轴第一条。代客下单（商家替用户下）时操作人自动记成商家、来源记 admin ——
        // 留痕要记「谁点的」，不是「订单归谁」。
        // 强制下单（地址不可用仍然放行）额外记一条备注，事后能看出这单没走常规校验
        String createRemark = forcedReason == null ? null
                : truncate("商家强制下单：" + forcedReason, OrderStatusLogService.MAX_REMARK);
        statusLogService.record(order.getId(), OrderLogActions.ORDER_CREATE, null,
                OrderStatus.PENDING_ACCEPT, createRemark, now);

        log.info("创建订单 orderNo={} userId={} serveDate={} 金额={}分",
                order.getOrderNo(), userId, serveDate, order.getTotalAmount());
        // 通知商家有新单。事务提交后才真正发出，发不出去也不影响这单已经建成
        notifyService.newOrder(order);
        // 标签上的小程序码在这里预生成：打印时再去调微信接口要等 3~5 秒，
        // 而这单根本还没到要打的时候，挪到现在没人等
        qrCodeService.generateAsync(order.getOrderNo());
        return toView(order);
    }

    /**
     * 建单，撞唯一索引时重试。
     *
     * order_no 是「取当日最大流水 + 1」，并发下必然可能撞；pickup_code 同理。
     * 两者都不能靠应用层加锁解决，所以生成 → 插入 → 撞了就换一个再来。
     */
    private void insertWithRetry(Order order, LocalDate serveDate) {
        for (int attempt = 1; attempt <= INSERT_RETRY; attempt++) {
            order.setOrderNo(numberService.nextOrderNo());
            order.setPickupCode(numberService.nextPickupCode(serveDate));
            try {
                orderMapper.insert(order);
                return;
            } catch (DuplicateKeyException ex) {
                // 重试前必须清掉已回填的主键，否则第二次插入还是同一条记录
                order.setId(null);
                log.warn("订单号或取餐码冲突，第 {} 次重试（orderNo={} code={}）",
                        attempt, order.getOrderNo(), order.getPickupCode());
            }
        }
        // 交给上层事务回滚：此时占份也会一起撤销，不会出现「占了份没订单」
        throw BizException.conflict("下单人数较多，请稍后重试");
    }

    /**
     * 确认页试算用：按与下单**同一套**规则组装明细快照，但不占份、不校验份数上限。
     *
     * <p>为什么复用 {@link #buildItems} 而不是另写一份：试算与实际下单的明细快照
     * 必须逐字段相同（价格、规格差价、分类），否则「页面算出的优惠」与「落库的优惠」
     * 会在用户看不见的地方差一点。唯一的差别是 {@code proxy=true} 跳过三种份数上限 ——
     * 用户在确认页调份数时，不该因为「超了上限」就连券的可用性都看不到。
     */
    public List<OrderItem> previewItems(String serveDateRaw, List<ItemInput> inputs) {
        LocalDate serveDate = DateParam.parse(serveDateRaw, "供餐日期");
        if (serveDate == null) {
            serveDate = clock.tomorrow();
        }
        return buildItems(serveDate, inputs, true);
    }

    /**
     * 明细校验与快照组装。只认**已发布**菜单里的盒饭。
     *
     * @param proxy 代客下单时为 true，跳过三种份数上限（见 {@link #createForUser}）。
     *              当日剩余份数不在此列，由占份语句的条件更新把关，代客下单照样受它约束。
     */
    private List<OrderItem> buildItems(LocalDate serveDate, List<ItemInput> inputs, boolean proxy) {
        if (inputs == null || inputs.isEmpty()) {
            throw BizException.param("请先选择盒饭");
        }
        // 上限每次现读：ConfigService 不缓存，商家在后台改完，下一单就按新值走
        int maxKinds = proxy ? Integer.MAX_VALUE : configService.getPositiveInt(
                ConfigKey.ORDER_MAX_ITEM_KINDS, ConfigKey.ORDER_MAX_ITEM_KINDS_DEFAULT);
        int maxQtyPerItem = proxy ? Integer.MAX_VALUE : configService.getPositiveInt(
                ConfigKey.ORDER_MAX_QTY_PER_ITEM, ConfigKey.ORDER_MAX_QTY_PER_ITEM_DEFAULT);
        int maxQtyTotal = proxy ? Integer.MAX_VALUE : configService.getPositiveInt(
                ConfigKey.ORDER_MAX_QTY_TOTAL, ConfigKey.ORDER_MAX_QTY_TOTAL_DEFAULT);

        // 「种」按盒饭去重，不是明细行数：同一盒饭选白米饭 / 杂粮饭是两行明细，
        // 但只是同一种盒饭。拿行数当种类数，会把「2 种盒饭各配 2 种主食」误判成 4 种。
        Set<Long> kinds = new HashSet<>();
        for (ItemInput input : inputs) {
            if (input != null && input.comboId() != null) {
                kinds.add(input.comboId());
            }
        }
        if (kinds.size() > maxKinds) {
            throw BizException.param("一单最多 " + maxKinds + " 种盒饭");
        }
        // 商品分类快照的来源：盒饭库的当前分类。分类允许商家随时改（需求 4.22），
        // 所以必须在下单这一刻取一次存进明细 —— 否则商家把盒饭从「盒饭」改成「自制菜」，
        // 历史订单「这单抵的是哪种券」会跟着漂移
        Map<Long, String> categoryOf = new HashMap<>();
        if (!kinds.isEmpty()) {
            for (Combo combo : comboMapper.selectBatchIds(kinds)) {
                categoryOf.put(combo.getId(), combo.getCategoryCode());
            }
        }

        Map<Long, DailyMenu> byCombo = new HashMap<>();
        for (DailyMenu menu : menuMapper.selectList(Wrappers.<DailyMenu>lambdaQuery()
                .eq(DailyMenu::getServeDate, serveDate)
                .eq(DailyMenu::getStatus, MenuStatus.PUBLISHED))) {
            byCombo.put(menu.getComboId(), menu);
        }

        List<OrderItem> result = new ArrayList<>(inputs.size());
        Set<String> seen = new HashSet<>();
        int totalQty = 0;
        Map<Long, Integer> qtyByCombo = new HashMap<>();
        for (ItemInput input : inputs) {
            Long comboId = input == null ? null : input.comboId();
            if (comboId == null) {
                throw BizException.param("购物车数据异常，请清空后重试");
            }
            // 去重按「盒饭 + 规格」算：同盒饭选不同规格（白米饭 / 杂粮饭）是两行，允许同单；
            // 只有盒饭和规格都相同才算重复提交。口径必须与小程序购物车 lineKey 一致
            if (!seen.add(itemKey(comboId, input.optionIds()))) {
                throw BizException.param("同一盒饭请合并份数，不要重复提交");
            }
            DailyMenu menu = byCombo.get(comboId);
            if (menu == null) {
                throw BizException.conflict("所选盒饭已不在该供餐日的供应菜单里，请刷新后重选");
            }
            int qty = input.qty() == null ? 1 : input.qty();
            if (qty < 1) {
                throw BizException.param("份数至少为 1");
            }
            totalQty += qty;
            // 「单个盒饭最多 N 份」是**按盒饭合计**，不是按行：同一盒饭选白米饭 + 杂粮饭是两行，
            // 逐行各校验 N 份，加起来就是 2N，拆规格就能绕过。先按盒饭汇总，循环外统一判。
            qtyByCombo.merge(comboId, qty, Integer::sum);

            ComboSnapshot snapshot = menu.getComboSnapshot();
            if (snapshot == null) {
                throw BizException.conflict("这道菜暂时不能点，请刷新后重选");
            }
            List<OrderItem.Spec> specs = resolveSpecs(snapshot, input.optionIds());
            result.add(new OrderItem(comboId, snapshot.name(), menu.getPriceSnapshot(), qty,
                    snapshot.dishes() == null ? List.of() : snapshot.dishes(), specs,
                    categoryOf.get(comboId)));
        }
        // 单个盒饭合计：同一盒饭跨规格相加后不能超过 N 份
        for (Map.Entry<Long, Integer> entry : qtyByCombo.entrySet()) {
            if (entry.getValue() > maxQtyPerItem) {
                throw BizException.param("单个盒饭最多 " + maxQtyPerItem + " 份");
            }
        }
        // 总份数放在逐项校验之后：先报「这种盒饭太多」比先报「总共太多」更贴近用户的操作，
        // 两种都超时用户先看到的是自己刚加的那一项。
        if (totalQty > maxQtyTotal) {
            throw BizException.param("一单最多 " + maxQtyTotal + " 份");
        }
        return result;
    }

    /**
     * 明细行的去重标识：盒饭 ID + 排序后的规格选项（顺序无关、去空格与重复项）。
     *
     * 前端购物车按「盒饭 + 规格」分两行（cart.js 的 lineKey 同口径），
     * 服务端去重若只按 comboId，会把用户同盒饭买两种主食误判为重复提交。
     */
    private static String itemKey(Long comboId, List<String> optionIds) {
        Set<String> unique = new TreeSet<>();
        if (optionIds != null) {
            for (String id : optionIds) {
                String trimmed = trim(id);
                if (!trimmed.isEmpty()) {
                    unique.add(trimmed);
                }
            }
        }
        return comboId + "|" + String.join(",", unique);
    }

    /**
     * 规格校验与快照。
     *
     * 按**组**逐个校验：必选组必须选一项，同组只能选一项，选了的必须真在组里。
     * 快照存名称与差价，不存选项 ID —— 商家删掉选项后，历史订单仍能还原当时选的是什么。
     */
    private List<OrderItem.Spec> resolveSpecs(ComboSnapshot snapshot, List<String> optionIds) {
        List<String> chosen = new ArrayList<>();
        if (optionIds != null) {
            for (String id : optionIds) {
                String trimmed = trim(id);
                if (!trimmed.isEmpty() && !chosen.contains(trimmed)) {
                    chosen.add(trimmed);
                }
            }
        }

        List<ComboSnapshot.SpecGroupSnapshot> groups =
                snapshot.specGroups() == null ? List.of() : snapshot.specGroups();
        List<OrderItem.Spec> specs = new ArrayList<>();
        Set<String> matched = new HashSet<>();

        for (ComboSnapshot.SpecGroupSnapshot group : groups) {
            List<SpecOption> hit = new ArrayList<>();
            if (group.options() != null) {
                for (SpecOption option : group.options()) {
                    if (chosen.contains(option.optionId())) {
                        hit.add(option);
                    }
                }
            }
            if (hit.isEmpty()) {
                if (Boolean.TRUE.equals(group.required())) {
                    throw BizException.param("请选择「" + group.name() + "」");
                }
                continue;
            }
            if (hit.size() > 1) {
                throw BizException.param("「" + group.name() + "」只能选一项");
            }
            SpecOption option = hit.get(0);
            matched.add(option.optionId());
            // countInPrep 随快照一起落到订单：备菜统计要按下单那一刻的口径算
            specs.add(new OrderItem.Spec(group.name(), option.name(), option.deltaOrZero(),
                    Boolean.TRUE.equals(group.countInPrep())));
        }

        for (String id : chosen) {
            if (!matched.contains(id)) {
                throw BizException.conflict("所选规格已失效，请刷新后重新选择");
            }
        }
        return specs;
    }

    private void occupyStock(LocalDate serveDate, List<OrderItem> items) {
        for (OrderItem item : items) {
            int affected = menuMapper.occupy(serveDate, item.comboId(), item.qtyOrZero());
            if (affected == 0) {
                throw BizException.conflict("「" + item.name() + "」已售罄，请调整份数后重试");
            }
        }
    }

    /**
     * 某盒饭在某供餐日的**可售剩余**（v3.86）。
     *
     * <p>只服务于「接释放单前算会不会超卖」这一件事：{@code null} 表示该盒饭不限量，
     * 永远不算超卖；{@code 0} 表示已售罄（含菜单行不存在，此时也占不了份）。
     *
     * <p>这是**只读判断**，真正的占份仍然走 {@code occupy} 的条件更新 ——
     * 两个商家同时接同一单的释放份数时，靠先查后改一定会有一个看起来「没超卖」。
     */
    public Integer remainQty(LocalDate serveDate, Long comboId) {
        DailyMenu menu = menuMapper.selectOne(Wrappers.<DailyMenu>lambdaQuery()
                .eq(DailyMenu::getServeDate, serveDate)
                .eq(DailyMenu::getComboId, comboId)
                .last("LIMIT 1"));
        if (menu == null) {
            return 0;
        }
        if (menu.getLimitQty() == null) {
            return null;
        }
        int sold = menu.getSoldQty() == null ? 0 : menu.getSoldQty();
        return Math.max(menu.getLimitQty() - sold, 0);
    }

    /**
     * 接单时对「份数已被超时释放」的单**重新占份**（v3.86）。
     *
     * <p>份数不只是下单闸门，它还是商家次日凌晨采购备料的依据。释放出去的那份已经被别人
     * 买走了，这单再接回来就必须把份数加回去，否则 {@code sold_qty} 与实际要做的份数长期不符。
     *
     * <p>{@code allowOversell=false} 时按限量校验，占不到直接 409 —— 那种情况只可能是
     * 「校验之后、执行之前」又被别的订单抢走，让商家重提交一次（重提交会看到超卖弹框）。
     * {@code allowOversell=true} 表示商家已经在弹框里确认过，份数如实累加、允许超过限量。
     *
     * <p>与状态变更同事务：调用方必须在同一个 {@code @Transactional} 里，
     * 否则会出现「接了单、份数没加上」。
     */
    public void reoccupyStock(Order order, boolean allowOversell) {
        if (order.getItems() == null || order.getItems().isEmpty()) {
            return;
        }
        for (OrderItem item : order.getItems()) {
            int qty = item.qtyOrZero();
            if (qty <= 0) {
                continue;
            }
            int affected = allowOversell
                    ? menuMapper.occupyForced(order.getServeDate(), item.comboId(), qty)
                    : menuMapper.occupy(order.getServeDate(), item.comboId(), qty);
            if (affected == 0) {
                if (allowOversell) {
                    // 菜单行已不存在（换菜 / 删档），份数加不上去。接单不因此失败，但要留痕
                    log.warn("重新占份失败：菜单行不存在 serveDate={} comboId={} orderNo={}",
                            order.getServeDate(), item.comboId(), order.getOrderNo());
                } else {
                    throw BizException.conflict(
                            "「" + item.name() + "」刚被其他订单买走，请重新选择");
                }
            }
        }
    }

    /**
     * 释放份数（幂等）。
     *
     * <p>先抢占 {@code stock_released}，只有抢到的那一次才真正减库存：同一单可能被两条路径
     * 先后要求释放（拒单后用户又申请取消、定时任务与商家操作交叉），减两次等于白送份数，
     * 而 {@code GREATEST(..., 0)} 只防负数、不防重复扣减。
     *
     * <p>与状态变更同事务，调用方必须在同一个 @Transactional 里。
     */
    void releaseStock(Order order) {
        if (Boolean.TRUE.equals(order.getStockReleased())) {
            // 调用方已经知道释放过了，连抢占都不用做
            return;
        }
        int claimed = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStockReleased, true)
                .set(Order::getStockReleasedAt, LocalDateTime.now())
                .eq(Order::getId, order.getId())
                .eq(Order::getStockReleased, false));
        if (claimed == 0) {
            log.info("份数已释放过，跳过 orderNo={}", order.getOrderNo());
            return;
        }
        doReleaseStock(order);
    }

    /** 真正把份数加回去。只有 {@link #releaseStock} 抢占成功、或超时任务已经自己抢过的那条路径能调。 */
    private void doReleaseStock(Order order) {
        if (order.getItems() == null || order.getItems().isEmpty()) {
            return;
        }
        for (OrderItem item : order.getItems()) {
            menuMapper.release(order.getServeDate(), item.comboId(), item.qtyOrZero());
        }
    }

    /* ==================== 查询 ==================== */

    public IPage<OrderView> mine(Long userId, String status, int page, int pageSize) {
        Page<Order> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));
        IPage<Order> result = orderMapper.selectPage(pager, Wrappers.<Order>lambdaQuery()
                .eq(Order::getUserId, userId)
                .eq(status != null && !status.isBlank(), Order::getStatus, status)
                .orderByDesc(Order::getCreatedAt)
                .orderByDesc(Order::getId));

        Page<OrderView> mapped = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        mapped.setRecords(result.getRecords().stream().map(this::toView).toList());
        return mapped;
    }

    public OrderView detail(Long userId, Long orderId) {
        return toView(requireOwned(orderId, userId));
    }

    /**
     * 我的订单时间轴：只返回订单本身的流转节点。
     *
     * <p>归属校验与 {@link #detail} 同一口径 —— 时间轴里有操作人、备注，能看时间轴
     * 就等于能看到这一单的全部处理过程，不能只看「有权限读日志」。
     *
     * <p>过滤规则见 {@link OrderStatusLogService#listOrderLine}：不含 {@code event.*}。
     */
    public List<OrderStatusLogService.Row> timeline(Long userId, Long orderId) {
        requireOwned(orderId, userId);
        return statusLogService.listOrderLine(orderId);
    }

    /* ==================== 用户操作 ==================== */

    /**
     * 用户点「我已完成付款」→ 声称已付款。**不是已收款**，钱还没核对。
     *
     * <p>收款方式必填（需求 4.10）：只有付款人知道用的什么方式，缺值直接 400，
     * 不落「已声称但没记方式」的半截状态 —— 那种单子事后对账时无法断定是漏填还是没填。
     *
     * <p>合法值以字典 {@code pay_method} 为准（商家可自己加项），不再写死三个常量。
     */
    @Transactional
    public OrderView claimPaid(Long userId, Long orderId, String payMethodRaw) {
        Order order = requireOwned(orderId, userId);
        String payMethod = dictService.requireValue(DictCodes.PAY_METHOD, "收款方式",
                payMethodRaw, "标记付款");
        if (OrderStatus.isFinal(order.getStatus())) {
            throw BizException.conflict("订单已结束（" + OrderStatus.label(order.getStatus()) + "），无法标记付款");
        }
        if (!PayStatus.UNPAID.equals(order.getPayStatus())) {
            throw BizException.conflict("当前收款状态是「" + PayStatus.label(order.getPayStatus())
                    + "」，无需重复操作");
        }

        LocalDateTime now = LocalDateTime.now();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.CLAIMED)
                .set(Order::getClaimedAt, now)
                .set(Order::getPayMethod, payMethod)
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.UNPAID));
        if (affected == 0) {
            throw BizException.conflict("收款状态已变化，请刷新后重试");
        }
        // 用户侧最关键的一条记录：「我八点就点了已付款」「我用微信付的」现在都有据可查
        statusLogService.record(orderId, OrderLogActions.PAY_CLAIM,
                PayStatus.UNPAID, PayStatus.CLAIMED, null, payMethod, now);
        log.info("用户声称已付款 orderNo={} userId={} 方式={}",
                order.getOrderNo(), userId, payMethod);
        // 只有工作台角标的话，商家不主动刷新就不知道有人在等核对（v3.50）
        notifyService.payClaimed(require(orderId));
        return toView(require(orderId));
    }

    /**
     * 取消 / 申请取消。
     *
     * 三档，按需求 4.9「取消规则」实现：
     * - 待接单（不论截单前后）→ 直接取消，释放份数：商家还没接，餐没开始做
     * - 已接单 + 未过截单 → 直接取消，释放份数（商家提前在截单前接单的情况）
     * - 已接单 + 已过截单 → 只能提交申请，等商家批
     * - 出餐及之后 → 拒绝，引导联系商家
     */
    @Transactional
    public OrderView cancel(Long userId, Long orderId, String reason) {
        Order order = requireOwned(orderId, userId);
        // 能不能自己取消由转移表说了算；终态、出餐后与「已过截单的已接单」是三种不同的答复，
        // 所以允许判定统一、文案仍然分开
        if (!OrderTransition.CANCEL_BY_USER.allows(order.getStatus())) {
            if (OrderStatus.isFinal(order.getStatus())) {
                throw BizException.conflict("订单已" + OrderStatus.label(order.getStatus()) + "，不能再取消");
            }
            throw BizException.conflict("餐已出餐，无法取消，请联系商家处理");
        }

        String trimmedReason = truncate(reason, 200);
        requireContentOk(userId, trimmedReason, "取消原因包含违规内容，请修改后再提交");
        boolean cutoff = clock.isCutoff(order.getServeDate());
        // 待接单随时可取消；已接单要看截单点：没过截单直接取消，过了只能申请
        boolean directCancel = OrderStatus.PENDING_ACCEPT.equals(order.getStatus()) || !cutoff;

        if (directCancel) {
            // 截单前：直接取消。条件更新防并发（另一个入口可能同时拒单）
            LocalDateTime now = LocalDateTime.now();
            int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                    .set(Order::getStatus, OrderTransition.CANCEL_BY_USER.target())
                    .set(Order::getCancelRequested, false)
                    .eq(Order::getId, orderId)
                    .in(Order::getStatus, OrderTransition.CANCEL_BY_USER.fromStatuses()));
            if (affected == 0) {
                throw BizException.conflict("订单状态已变化，请刷新后重试");
            }
            // 先记流转再动份数与收款：时间轴上「已取消」要排在「转入待退款」之前，
            // 两条都带同一个 now，靠毫秒级先后保持顺序
            statusLogService.record(orderId, OrderTransition.CANCEL_BY_USER.logAction(),
                    order.getStatus(), OrderTransition.CANCEL_BY_USER.target(),
                    trimmedReason, now);
            // 已结账的供餐日取消一单，应收当场变少 —— 这一条不挂钩，账会无声变形（P0-1）
            snapshotService.recordOrderStatusChange(order, order.getStatus(),
                    OrderTransition.CANCEL_BY_USER.target(),
                    trimmedReason == null ? "用户自行取消（未填原因）" : trimmedReason, userId);
            releaseStock(order);
            moveToRefundingIfPaid(orderId);
            log.info("用户取消订单 orderNo={}（原状态 {}，截单{}）", order.getOrderNo(),
                    order.getStatus(), cutoff ? "后" : "前");
            Order cancelled = require(orderId);
            // 券结算挂在状态已落库之后：退回相对期券（顺延被锁时长）或把固定期券置过期。
            // 漏了这一处的表现是「这单取消了但券还是使用中」，用户下次用不了只能来问
            couponSettleService.settleOnTerminal(cancelled);
            // 通知商家，免得白做一份
            notifyService.cancelled(cancelled);
            return toView(cancelled);
        }

        // 已接单且已过截单：只能申请。待接单与截单前的已接单都在上面直接取消掉了
        if (Boolean.TRUE.equals(order.getCancelRequested())) {
            throw BizException.conflict("已提交取消申请，等待商家处理");
        }
        LocalDateTime appliedAt = LocalDateTime.now();
        CancelRequest request = new CancelRequest(trimmedReason, appliedAt, null, null, null, null);
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getCancelRequested, true)
                // 必须带 JSON_TYPE_HANDLER：wrapper 的 set 不走实体字段上的 typeHandler，
                // 少了它 CancelRequest（record）会被 MySQL 驱动当 Serializable 序列化而报错
                .set(Order::getCancelRequest, request, Order.JSON_TYPE_HANDLER)
                .set(Order::getCancelRequestedAt, appliedAt)
                .eq(Order::getId, orderId)
                .eq(Order::getCancelRequested, false));
        if (affected == 0) {
            throw BizException.conflict("已提交取消申请，等待商家处理");
        }
        // 事件类：订单状态没变，但这条必须留 —— 否则「申请取消却没有结果」查不到源头
        statusLogService.record(orderId, OrderLogActions.EVENT_CANCEL_APPLY,
                null, null, trimmedReason, appliedAt);
        log.info("用户提交取消申请 orderNo={} 原因={}", order.getOrderNo(), trimmedReason);
        Order requested = require(orderId);
        // 通知商家：不推的话这条申请只会躺在订单列表里等人翻（工作台角标是第二道保险）
        notifyService.cancelRequested(requested);
        return toView(requested);
    }

    /**
     * 供餐日已过、仍是待接单 → 系统关单（v3.50 / 需求 4.9 / `F-E11`）。
     *
     * <p>待接单不是终态，但供餐日过去以后它已经不可能被履约。不关的话它会永远挂在
     * 「待接单」、永远计入应收，工作台待办也永远不归零（这是真正的错账来源）。
     *
     * <p>复用 {@code cancelled} 而不是新增「已过期」状态：差异用动作码
     * {@link OrderLogActions#ORDER_EXPIRE} 与消息文案表达，状态机、字典、对账、
     * 备菜、两端页签都不必再为第七个状态改一遍。
     *
     * <p>钱的处置与取消完全同一条规则：`claimed` / `paid` 一律转「待退款」——
     * 否则单子关了、钱还记在已收上，对账会凭空多出一笔。
     *
     * @return 是否真的关闭（已被接单 / 还没到供餐日次日 / 并发下已被别人改过，都返回 false）
     */
    @Transactional
    public boolean expirePending(Long orderId) {
        Order order = require(orderId);
        if (!OrderStatus.PENDING_ACCEPT.equals(order.getStatus())) {
            return false;
        }
        // 只关「供餐日 < 今天」的单：供餐日当天全天都允许商家补接单，
        // 0 点刚过就关会把当天要送的餐全废掉
        if (order.getServeDate() == null || !order.getServeDate().isBefore(clock.today())) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStatus, OrderStatus.CANCELLED)
                .set(Order::getCancelRequested, false)
                .eq(Order::getId, orderId)
                .eq(Order::getStatus, OrderStatus.PENDING_ACCEPT));
        if (affected == 0) {
            return false;
        }
        statusLogService.record(orderId, OrderLogActions.ORDER_EXPIRE,
                OrderStatus.PENDING_ACCEPT, OrderStatus.CANCELLED, "供餐日已过且未接单", now);
        // 系统关单同样是「应收变少」：不挂这一条，商家只会看到数变了却找不到是哪一单
        snapshotService.recordOrderStatusChange(order, OrderStatus.PENDING_ACCEPT,
                OrderStatus.CANCELLED, "供餐日已过且未接单（系统关单）", 0L);
        releaseStock(order);
        moveToRefundingIfPaid(orderId);
        log.info("过期未接单关闭 orderNo={} serveDate={}", order.getOrderNo(), order.getServeDate());
        Order expiredOrder = require(orderId);
        // 系统关单同样是「这单没了」，券必须退回 —— 与用户取消走同一个结算入口
        couponSettleService.settleOnTerminal(expiredOrder);
        // 事务提交后才真正写入，写失败也不影响关单本身
        notifyService.orderExpired(expiredOrder);
        return true;
    }

    /**
     * 已确认收款的单被取消 / 拒单 → 转「待退款」。
     *
     * <p><b>只认 paid（v3.69）</b>：{@code claimed} 是「用户说付了、商家还没核对」，
     * 它不是「已收的钱」。以前把它一起挂进待退款，等于凭空多出一笔要退的账 ——
     * 对账页「已收」和「待退款」同时虚增，差额再挂一条 −X，商家月底只能对着一笔
     * 从没到手的钱解释。核实「到底收没收到」是人的判断，系统不替他假定：
     * 拒单时有 {@link #moveToRefunding}（选付款方式）与 {@link #voidClaim}（选未付款）
     * 两条显式路径；用户取消 / 系统关单这些没人可问的路径，claimed 保持原样，
     * 等商家在订单详情上「确认收款」或「回退为未收款」。
     */
    void moveToRefundingIfPaid(Long orderId) {
        Order order = require(orderId);
        String pay = order.getPayStatus();
        if (!PayStatus.PAID.equals(pay)) {
            return;
        }
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.REFUNDING)
                // 记下「什么时候开始欠这笔钱」：退款台账按它算挂了多少天。
                // 用 updated_at 不行 —— 任何无关改动都会刷新它，等于把「拖了 5 天」显示成「今天刚欠」
                .set(Order::getRefundingAt, LocalDateTime.now())
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.PAID));
        if (affected == 0) {
            // 并发下另一条路径已经改过收款状态，这里没真正发生流转就不该留记录
            return;
        }
        // 操作人跟随触发方：用户自己取消记小程序、商家拒单记后台、超时自动记系统，
        // 与「谁让这笔钱变成待退」的事实一致
        statusLogService.record(orderId, OrderLogActions.PAY_REFUNDING,
                pay, PayStatus.REFUNDING, null, LocalDateTime.now());
        log.info("订单转入待退款 orderNo={} 原收款状态={}", order.getOrderNo(), pay);
    }

    /**
     * 商家确认「这笔钱收到了」：写收款方式 + 转「待退款」。
     *
     * <p>拒单时用：{@code claimed} 的单必须回答一次钱收到没有，选了具体方式就走这里。
     * 写 {@code pay_method} 是为了渠道对账 —— 退款时能看出这笔钱原本从哪个口袋进的。
     *
     * <p>不写 {@code paid_at}：{@code claimed} 单的到账时间本来就不知道，填 {@code now}
     * 等于把「拒单这一刻」伪装成「顾客付款那一刻」，账单导出会骗人。
     *
     * @param payMethod 字典 {@code pay_method} 的存值，调用方已校验
     */
    void moveToRefunding(Long orderId, String payMethod) {
        Order order = require(orderId);
        String pay = order.getPayStatus();
        LocalDateTime now = LocalDateTime.now();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.REFUNDING)
                .set(Order::getRefundingAt, now)
                .set(Order::getPayMethod, payMethod)
                .eq(Order::getId, orderId)
                .in(Order::getPayStatus, List.of(PayStatus.CLAIMED, PayStatus.PAID)));
        if (affected == 0) {
            return;
        }
        statusLogService.record(orderId, OrderLogActions.PAY_REFUNDING,
                pay, PayStatus.REFUNDING, null, payMethod, now);
        log.info("订单转入待退款 orderNo={} 原收款状态={} 收款方式={}",
                order.getOrderNo(), pay, payMethod);
    }

    /**
     * 核实「这笔钱没收到」：把用户申报的已付款销掉，回到未收款。
     *
     * <p>与 {@link #moveToRefunding} 是一对：拒单时必须二选一，选了「未付款」走这里。
     *
     * <p>记 {@code pay.void} 而不是 {@code pay.revert}：revert 是「之前确认收过、
     * 现在改回来」（账上动过），这条是「从来没收到，把用户的申报销掉」（账上没动过）。
     * 合成一个码之后，想知道「有多少单是用户报了付款但其实没付」，就只能靠猜。
     *
     * @param reason 核实依据（如「拒单时核对微信账单，无此笔」），可空
     */
    void voidClaim(Long orderId, String reason) {
        Order order = require(orderId);
        if (!PayStatus.CLAIMED.equals(order.getPayStatus())) {
            return;
        }
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.UNPAID)
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.CLAIMED));
        if (affected == 0) {
            return;
        }
        statusLogService.record(orderId, OrderLogActions.PAY_VOID,
                PayStatus.CLAIMED, PayStatus.UNPAID, reason, LocalDateTime.now());
        log.info("核实未收到钱，销掉用户申报 orderNo={} 原因={}", order.getOrderNo(), reason);
    }

    /**
     * 超时未付款：释放份数，订单**状态不变**（仍在待接单）。
     *
     * 为什么不是直接取消订单：截单在供餐日前一天，商家多半次日上午统一接单，
     * 直接取消会把截单前下的单几乎全废掉（技术文档 4.4）。
     *
     * 由定时任务逐单调，每单一个事务：一单失败不影响其它单。
     *
     * @return 是否真的释放了（已经不是待接单 / 用户声称已付款 / 已释放过，都返回 false）
     */
    @Transactional
    public boolean releaseForTimeout(Long orderId) {
        Order order = require(orderId);
        // 口径来自 OrderQuery：定时任务的扫描 SQL 与这里引同一组常量，改一处就是改两处
        if (!OrderQuery.prepayReleasable(order.getStatus(), order.getPayStatus())
                || Boolean.TRUE.equals(order.getStockReleased())) {
            return false;
        }
        // 条件更新：pay_status 也写进 WHERE，避免「查的时候没付款、更新的时候已声称」
        LocalDateTime now = LocalDateTime.now();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStockReleased, true)
                .set(Order::getStockReleasedAt, now)
                .eq(Order::getId, orderId)
                .in(Order::getStatus, OrderQuery.PREPAY_RELEASABLE_STATUSES)
                .in(Order::getPayStatus, OrderQuery.PREPAY_RELEASABLE_PAY_STATUSES)
                .eq(Order::getStockReleased, false));
        if (affected == 0) {
            return false;
        }
        // 上面那条 UPDATE 已经把 stock_released 置 true 了，这里不能再走 releaseStock
        // （抢占会失败，库存永远减不回去），直接减库存
        doReleaseStock(order);
        // 订单状态没变（仍在待接单），但份数被系统收走了 —— 不记的话商家会以为份数凭空少了一份
        statusLogService.record(orderId, OrderLogActions.EVENT_STOCK_RELEASE, null, null,
                "超时未付款，份数已释放", AuditHelper.SYSTEM, AuditHelper.SOURCE_TASK, now);
        log.info("超时未付款释放份数 orderNo={} serveDate={}", order.getOrderNo(), order.getServeDate());
        // 份数被收走了必须让用户知道：订单还挂着待接单，他却不知道那份可能已经被别人买走。
        // 只落站内消息、不发订阅消息（见 NotifyService.MESSAGE_ONLY）
        notifyService.stockReleased(order);
        return true;
    }

    /* ==================== 内部 ==================== */

    /**
     * 按订单号取详情并校验归属。给小程序码落地页用。
     *
     * <p>扫码进来的人只有 orderNo（`scene` 里塞的就是它），没有 orderId。
     * 非本人订单返回 403 而不是 404：订单号是顺序流水，能被猜到，
     * 回 404 会让人以为「这个号不存在」，回 403 才说得清是「不归你」。
     */
    public OrderView viewByOrderNo(Long userId, String orderNo) {
        Order order = byOrderNo(orderNo);
        if (!order.getUserId().equals(userId)) {
            throw BizException.forbidden("只能查看自己的订单");
        }
        return toView(order);
    }

    /** 按订单号取订单，不存在直接 404。 */
    public Order byOrderNo(String orderNo) {
        String value = orderNo == null ? "" : orderNo.trim();
        if (value.isEmpty()) {
            throw BizException.param("缺少订单号");
        }
        Order order = orderMapper.selectOne(Wrappers.<Order>lambdaQuery()
                .eq(Order::getOrderNo, value)
                .last("LIMIT 1"));
        if (order == null) {
            throw BizException.notFound("这单已不存在，请返回列表刷新");
        }
        return order;
    }

    Order require(Long orderId) {
        Order order = orderId == null ? null : orderMapper.selectById(orderId);
        if (order == null) {
            throw BizException.notFound("这单已不存在，请返回列表刷新");
        }
        return order;
    }

    private Order requireOwned(Long orderId, Long userId) {
        Order order = require(orderId);
        if (!order.getUserId().equals(userId)) {
            throw BizException.forbidden("只能查看自己的订单");
        }
        return order;
    }

    private Order findByRequestId(String requestId) {
        List<Order> list = orderMapper.selectList(Wrappers.<Order>lambdaQuery()
                .eq(Order::getRequestId, requestId)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private String normalizeDeliveryType(String raw) {
        String type = raw == null ? "" : raw.trim();
        if (type.isEmpty()) {
            return "pickup";
        }
        if (!"pickup".equals(type) && !"delivery".equals(type)) {
            throw BizException.param("取餐方式只能是 pickup（自取）或 delivery（配送）");
        }
        return type;
    }

    /** 自取时段必须来自全局配置，不接受前端自由填 —— 商家要按它安排出餐节奏。 */
    private String requirePickupSlot(String raw) {
        String slot = trim(raw);
        if (slot.isEmpty()) {
            throw BizException.param("自取单请选择取餐时段");
        }
        List<String> slots = configService.getStringList(ConfigKey.PICKUP_SLOTS);
        if (!slots.contains(slot)) {
            throw BizException.param("取餐时段已调整，请重新选择");
        }
        return slot;
    }

    /**
     * 自取单快照：联系人固定为昵称，电话选填（可能是 null），详细地址与区域留空。
     * 快照一经写入不再随账号手机号变化，与配送单同一原则。
     */
    static AddressSnapshot pickupSnapshot(User user) {
        if (user == null) {
            return null;
        }
        return new AddressSnapshot(user.getNickName(), trimToNull(user.getPhone()), null, null, null);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 出参里的联系人电话一律前 3 后 2。
     *
     * <p>库里的快照保持明文（履约要真拨），但接口响应不返回 11 位连续号：
     * 抓一次包就能拿到整批用户号码，这才是监管与黑产真正盯的入口。
     * 商家要真拨号，走 P1-20 的「联系顾客」接口（有权限、有频控、有记录），别把明文塞回列表。
     */
    private static AddressSnapshot maskedAddress(AddressSnapshot address) {
        if (address == null) {
            return null;
        }
        return new AddressSnapshot(address.contactName(), MaskUtil.phoneShort(address.phone()),
                address.detail(), address.regionName(), address.tag());
    }

    private static String trimToNull(String value) {
        String trimmed = trim(value);
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 用户填的自由文本先过内容安全。
     *
     * <p>只有命中违规才拒（87014），检测接口不可用时放行——熟人小店的场景里，
     * 把正常用户挡在门外比漏掉一句话更糟。备注会进配送单与备菜表，传播面比昵称大。
     */
    private void requireContentOk(Long userId, String content, String message) {
        if (content == null) {
            return;
        }
        User user = userMapper.selectById(userId);
        String openid = user == null ? null : user.getOpenid();
        if (!contentSecurity.pass(userId, openid, content)) {
            throw BizException.param(message);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    /** 分 → 元，只用于拼提示文案（如「本单可用金额 ¥12」）。整数元不带小数 */
    private static String yuan(int cent) {
        int abs = Math.abs(cent);
        int yuanPart = abs / 100;
        int fenPart = abs % 100;
        String sign = cent < 0 ? "-" : "";
        return fenPart == 0 ? sign + yuanPart
                : sign + yuanPart + "." + (fenPart < 10 ? "0" + fenPart : String.valueOf(fenPart));
    }

    OrderView toView(Order order) {
        String status = order.getStatus();
        String payStatus = order.getPayStatus();
        // 付款时限（4.21）：判据与释放任务的 SQL 一一对应，只在这里「算出来给人看」。
        // 已释放份数的单不再给值 —— 它仍是 pending_accept + unpaid，但份数已经没了，
        // 再说「请在 X 前付款」是骗人；那种单前端显示既有的「付款已超时」。
        LocalDateTime payDeadline = null;
        if (!Boolean.TRUE.equals(order.getStockReleased())
                && order.getCreatedAt() != null
                && OrderQuery.prepayReleasable(status, payStatus)) {
            int minutes = Math.max(1, configService.getInt(ConfigKey.PREPAY_RELEASE_MINUTES, 30));
            payDeadline = order.getCreatedAt().plusMinutes(minutes);
        }
        // 中文名与配色优先取字典：商家改个说法不用发版。
        // 字典缺项时回退到代码里的静态标签，绝不出现空标签。
        // ready 例外：一个状态两种叫法（自取「待取餐」、配送「配送中」），
        // 字典一项只能存一个名，这一项由代码按取送方式算，不吃字典
        String statusLabel = OrderStatus.READY.equals(status)
                ? OrderStatus.label(status, order.getDeliveryType())
                : dictService.label(DictCodes.ORDER_STATUS, status,
                        OrderStatus.label(status, order.getDeliveryType()));
        return new OrderView(order.getId(), order.getOrderNo(), order.getServeDate(),
                order.getDeliveryType(), status,
                statusLabel,
                dictService.tagType(DictCodes.ORDER_STATUS, status),
                payStatus,
                dictService.label(DictCodes.PAY_STATUS, payStatus, PayStatus.label(payStatus)),
                dictService.tagType(DictCodes.PAY_STATUS, payStatus),
                order.getPayMethod(),
                // 字典优先（商家改了显示名要跟着变）；字典项被删则落到兜底：
                // 内置三项给中文，商家自建项原样显示存值（需求：字典没了显示原 code）
                dictService.label(DictCodes.PAY_METHOD, order.getPayMethod(),
                        PayMethod.label(order.getPayMethod())),
                order.getItems(), order.getGoodsAmount(), order.getSpecAmount(),
                order.getDeliveryFee(), order.getTotalAmount(),
                order.getPickupCode(), order.getPickupSlot(),
                order.getRegionSnapshot(), maskedAddress(order.getAddressSnapshot()), order.getRemark(),
                Boolean.TRUE.equals(order.getCancelRequested()), order.getCancelRequest(),
                order.getRejectReason(), Boolean.TRUE.equals(order.getStockReleased()),
                order.getCreatedAt(), order.getCancelRequestedAt(),
                // 是否已过截单：两端据此决定按钮叫「取消订单」还是「申请取消」。
                // 由服务端算，前端不拿 serveDate + 配置自己拼——两处算法一旦不一致，
                // 就会出现「按钮说能直接取消、提交却变成申请」。
                order.getServeDate() != null && clock.isCutoff(order.getServeDate()),
                // 实际退款额与备注（v1.53 / F-F06）：为空表示还没退或 v3.49 之前的历史单，
                // 前端在「已退款」行上展示，其它状态不渲染
                order.getRefundAmount(), order.getRefundRemark(),
                // v3.71：退款留痕四件套。之前订单详情只有金额和备注，商家事后核对渠道净额
                // 还得跳去退款台账翻 —— 同一笔退款，两条路径两种信息量，等于详情页在撒谎
                order.getRefundMethod(), refundMethodLabelOf(order.getRefundMethod()),
                order.getRefundReason(), refundReasonLabelOf(order.getRefundReason()),
                order.getRefundedAt(), order.getRefundOperator(),
                refundOperatorNameOf(order.getRefundOperator()),
                order.getDiscountAmount(), order.originalAmount(),
                // 券名只在真用了券时才查（discountAmount > 0）：绝大多数订单不用券，
                // 列表页 20 行本该一次查询都不多花
                order.discountOrZero() > 0 ? couponService.nameOfOrder(order.getId()) : null,
                order.getReceivedAmount(),
                payDeadline);
    }

    /** 退款方式中文名；未退款（null）返回 null，让前端根本不渲染这一项而不是显示空值 */
    private String refundMethodLabelOf(String method) {
        if (method == null || method.isBlank()) {
            return null;
        }
        // 同上：字典优先（商家改了显示名要跟着变），字典项被删落回内置标签
        return dictService.label(DictCodes.PAY_METHOD, method, PayMethod.label(method));
    }

    /** 退款原因中文名；历史单为空返回 null，页面显示「未记录」而不按取消猜 */
    private String refundReasonLabelOf(String reason) {
        return reason == null || reason.isBlank() ? null : RefundReason.label(reason);
    }

    /**
     * 退款操作人姓名。
     *
     * <p>系统兜底退的单 {@code refund_operator = 0}，走同一口径会得到「系统」，
     * 这正是想要的结果；未退款时返回 null，前端不渲染。
     */
    private String refundOperatorNameOf(Long operatorId) {
        return operatorId == null ? null : auditService.operatorName(operatorId);
    }

    /* ==================== 入参 / 出参 ==================== */

    /**
     * 下单入参。
     *
     * @param serveDate    供餐日，留空按明天；传后天会被拒（后天只能看）
     * @param deliveryType pickup / delivery，留空按自取
     * @param addressId    配送单必填；自取单忽略
     * @param pickupSlot   自取单必填，必须是配置里的时段之一
     * @param requestId    幂等号，前端每次进入确认页生成一个
     * @param couponItemId 使用的券（{@code user_coupon.id}），不用券为 null。
     *                     服务端按 {@code user_id} 校验归属，不信任前端传的值
     */
    public record CreateCommand(String serveDate, String deliveryType, Long addressId,
                                String pickupSlot, String remark,
                                List<ItemInput> items, String requestId, Long couponItemId) {
    }

    /**
     * @param optionIds 所选规格选项 ID。**不传组 ID**：一个选项必属一组，
     *                  由服务端按快照反向定位所属组，前端少一层映射就少一处出错
     */
    public record ItemInput(Long comboId, Integer qty, List<String> optionIds) {
    }

    /**
     * 订单视图。用户端与商家端共用，不暴露 requestId 这类内部字段。
     *
     * 拒单原因、取消申请、取消申请中标记都在这里 —— 需求明确要求用户能看到这些。
     *
     * @param statusTag    状态配色（字典配置），前端按它上色，查不到为 null
     * @param payStatusTag 收款状态配色，同上
     * @param cancelRequestedAt 申请提交时间，前端用来显示「已等待多久」
     */
    public record OrderView(Long orderId, String orderNo, LocalDate serveDate, String deliveryType,
                            String status, String statusLabel, String statusTag,
                            String payStatus, String payStatusLabel, String payStatusTag,
                            String payMethod, String payMethodLabel,
                            List<OrderItem> items, Integer goodsAmount, Integer specAmount,
                            Integer deliveryFee, Integer totalAmount,
                            String pickupCode, String pickupSlot,
                            RegionSnapshot region, AddressSnapshot address, String remark,
                            boolean cancelRequested, CancelRequest cancelRequest,
                            String rejectReason, boolean stockReleased,
                            LocalDateTime createdAt, LocalDateTime cancelRequestedAt,
                            /** 该供餐日是否已过截单：决定用户端按钮是「取消」还是「申请取消」 */
                            boolean cutoff,
                            /** 实际退款额（分）与退款备注：只在「已退款」时有值 */
                            Integer refundAmount, String refundRemark,
                            /**
                             * v3.71 退款留痕：方式 / 原因 / 时间 / 操作人（含姓名）。
                             *
                             * <p>未退款时七个字段全为 null，前端据此整块不渲染 ——
                             * 不要在页面里拿「已退款」状态去补默认值，那会把「没退过」
                             * 显示成「退了但没记方式」。
                             */
                            String refundMethod, String refundMethodLabel,
                            String refundReason, String refundReasonLabel,
                            LocalDateTime refundedAt, Long refundOperator,
                            String refundOperatorName,
                            /**
                             * 优惠券（v3.91）。
                             *
                             * @param discountAmount 优惠金额（分），未用券为 0
                             * @param originalAmount 原价（分）= 商品 + 规格 + 配送，仅供展示「优惠前多少」，
                             *                       不参与任何账务计算
                             * @param couponName     本单用的券名；未用券或券模板已删时为 null。
                             *                       前端据此显示「已使用：满 20 减 3」，未用券时整行不渲染
                             * @param receivedAmount 实收金额（分）；未确认收款时为 null，
                             *                       前端显示「应收」用 totalAmount
                             */
                            Integer discountAmount, Integer originalAmount, String couponName,
                            Integer receivedAmount,
                            /**
                             * 付款时限（4.21 / `F-D14`）：`created_at + 释放分钟数`，**不落库**。
                             *
                             * <p>只在「仍会因超时释放份数」时给值 —— `pending_accept` + `unpaid` +
                             * `stock_released = false`，其余一律 null，前端整行不渲染。
                             * 判据复用 {@link OrderQuery#prepayReleasable}，与释放任务的 SQL 同一口径：
                             * 两处各写一遍，早晚一边加了状态另一边没加。
                             *
                             * <p>现算而不是读列，是因为它只是投影 —— 商家把 30 分钟改成 10 分钟，
                             * 页面必须跟着变，否则页面说「19:00 前」而任务在 18:40 就释放了。
                             */
                            LocalDateTime payDeadline) {
    }

    /** 供备菜统计等场景复用的明细行（避免各处再解一次 JSON）。 */
    public static List<OrderItem> itemsOf(Order order) {
        return order.getItems() == null ? List.of() : order.getItems();
    }

    /** 明细里的菜品份数合计辅助（备菜按 dishId 聚合时用）。 */
    public static List<ComboDish> dishesOf(OrderItem item) {
        return item.dishes() == null ? List.of() : item.dishes();
    }
}
