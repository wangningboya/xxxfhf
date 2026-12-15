package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.audit.AuditHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.MaskUtil;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.domain.DictCodes;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.domain.DateParam;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.AddressSnapshot;
import com.xxxfhf.meal.order.domain.CancelRequest;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.OrderStatusLog;
import com.xxxfhf.meal.order.domain.OrderTransition;
import com.xxxfhf.meal.order.domain.PayMethod;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RefundReason;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

/**
 * 商家端订单处理：接单、拒单、推进状态、取餐核销、收款与退款、取消审批。
 *
 * **所有状态变更都用条件更新**（`WHERE status = 期望的起始值`），受影响行数为 0 说明
 * 已被别的入口改过，直接返回失败。这比「查出来判断再更新」多一次数据库交互，
 * 但能防住「接单的同时用户提交了取消」这类只在并发下出现的脏数据。
 */
@Service
public class OrderAdminService {

    private static final Logger log = LoggerFactory.getLogger(OrderAdminService.class);

    private final OrderMapper orderMapper;
    private final OrderService orderService;
    private final UserMapper userMapper;
    private final ServeDateClock clock;
    private final NotifyService notifyService;
    private final OrderStatusLogService statusLogService;
    private final OrderStatusLogMapper statusLogMapper;
    private final DictService dictService;
    private final PrintService printService;
    /** 批量接单 / 拒单上限走后台配置，调取号码的限次与窗口走环境变量 */
    private final ConfigService configService;
    private final AppProperties appProperties;

    /**
     * 退款逾期阈值（天）。
     *
     * <p>1 = 挂满 24 小时。周末与停业日会误报，所以做成配置项而不是写死：
     * 天天一片红等于没有红。
     */
    @org.springframework.beans.factory.annotation.Value("${app.finance.refund-overdue-days:1}")
    private int refundOverdueDays;

    /** 结账后差异留痕（P0-1）。未结账的日子 recordAdjust 直接 return，不影响现有链路 */
    private final com.xxxfhf.meal.finance.service.FinanceSnapshotService snapshotService;

    /**
     * 券结算（v3.91）。拒单、同意取消、完成、核销四个终态入口都要调它，
     * 漏一处的表现是「这单结束了但券还是使用中」，只有用户会撞上。
     */
    private final com.xxxfhf.meal.coupon.service.CouponSettleService couponSettleService;

    /** 券名反查（退款台账展示用）：只读查询，不参与券状态流转；只在 discount_amount > 0 时调 */
    private final com.xxxfhf.meal.coupon.service.CouponService couponService;

    public OrderAdminService(OrderMapper orderMapper, OrderService orderService,
                             UserMapper userMapper, ServeDateClock clock,
                             NotifyService notifyService, OrderStatusLogService statusLogService,
                             OrderStatusLogMapper statusLogMapper, DictService dictService,
                             PrintService printService, ConfigService configService,
                             AppProperties appProperties,
                             com.xxxfhf.meal.finance.service.FinanceSnapshotService snapshotService,
                             com.xxxfhf.meal.coupon.service.CouponSettleService couponSettleService,
                             com.xxxfhf.meal.coupon.service.CouponService couponService) {
        this.orderMapper = orderMapper;
        this.orderService = orderService;
        this.userMapper = userMapper;
        this.clock = clock;
        this.notifyService = notifyService;
        this.statusLogService = statusLogService;
        this.statusLogMapper = statusLogMapper;
        this.dictService = dictService;
        this.printService = printService;
        this.configService = configService;
        this.appProperties = appProperties;
        // 结账后的每一次金额变化都要留痕（P0-1）：未结账的日子它直接 return，零成本
        this.snapshotService = snapshotService;
        this.couponSettleService = couponSettleService;
        this.couponService = couponService;
    }

    /* ==================== 查询 ==================== */

    /**
     * 订单列表。
     *
     * 排序刻意做成「份数已释放的置顶 + 待接单优先」：早上打开列表，
     * 最需要先处理的就是那几笔超时未付款、份数已经被别人买走的单；
     * 同一状态内按创建时间倒序，最新下的单排在最上面。
     */
    public IPage<AdminOrderRow> list(String serveDateRaw, String status, String keyword,
                                     Boolean cancelRequested, int page, int pageSize) {
        return list(serveDateRaw, status, keyword, cancelRequested, null, page, pageSize);
    }

    /**
     * @param payStatus 收款状态（v1.53）：工作台「待核对收款」「待退款」两个待办点进来时
     *                  就按这个筛。传空为不限 —— 与 {@code cancelRequested} 一样，
     *                  用工单事实筛比让商家自己在列表里找可靠
     */
    public IPage<AdminOrderRow> list(String serveDateRaw, String status, String keyword,
                                     Boolean cancelRequested, String payStatus,
                                     int page, int pageSize) {
        LocalDate serveDate = DateParam.parse(serveDateRaw, "供餐日期");
        Page<Order> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));

        String kw = keyword == null ? "" : keyword.trim();
        List<Long> matchedUserIds = userIdsOf(kw);
        // 关键词非空但没人命中时必须直接给空页：把空集合交给 `.in()` 会被跳过，
        // 于是「搜一个不存在的名字」会列出所有人的单 —— 与「不限」正好相反
        if (!kw.isEmpty() && matchedUserIds.isEmpty()) {
            return emptyPage(page, pageSize);
        }

        IPage<Order> result = orderMapper.selectPage(pager,
                filterWrapper(status, payStatus, cancelRequested, serveDate, serveDate, null, matchedUserIds)
                        .last("ORDER BY stock_released DESC, "
                                + "FIELD(status, 'pending_accept', 'accepted', 'ready', "
                                + "'completed', 'cancelled', 'rejected'), created_at DESC"));

        Page<AdminOrderRow> mapped = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        mapped.setRecords(toRows(result.getRecords()));
        return mapped;
    }

    /**
     * 「用户订单」查询台（`F-J19` / 需求 4.29）。
     *
     * <p>与 {@link #list} 的分工是**排序**，不是筛选：那个回答「今天这一批先处理哪几单」
     * （份数已释放置顶 + 待接单优先），这个回答「这个人以前都点了什么、付没付」
     * （下单时间倒序）。所以 where 走同一个 {@link #filterWrapper}，
     * **不要给它加 `sort` 参数** —— 那等于让调用方决定显示口径，漏传一次就静默拿到一个
     * 难读但不报错的顺序（与 v3.96 给 `/admin/user/list` 加 `includeMerchant` 同类）。
     *
     * @param userIds **多选**（v3.117），空或 null 为不限。
     *                由「用户选择弹框」产生，本接口**不接关键词** —— 选人只在一个地方发生。
     *                <p>v3.114 的 `userId` / `keyword` 两个参数已删除（不是保留）：核实过
     *                本方法与 `/admin/order/user-list` 都只有「用户订单」这一页在用
     *                （生产调用点仅 `OrderAdminController` 一处），前后端同版本发布，
     *                不存在「旧前端还在传」的情况。留着才是债：两个互斥参数迟早有人同时传
     * @param startRaw 供餐日起，闭区间，可空。**按供餐日不按下单日**：本项目其余统计
     *                （经营分析、对账）都按供餐日，两套口径必然对不上
     */
    public IPage<AdminOrderRow> userList(List<Long> userIds, String startRaw, String endRaw,
                                         String status, String payStatus, int page, int pageSize) {
        LocalDate start = DateParam.parse(startRaw, "供餐日起");
        LocalDate end = DateParam.parse(endRaw, "供餐日止");
        if (start != null && end != null && start.isAfter(end)) {
            // 直接拦住：起止颠倒会返回空列表，操作人只会以为「这段时间没单」
            throw BizException.param("供餐日起不能晚于止");
        }
        // 空集合交给 in() 会被跳过，正好等于「不限」—— 选中的人一定来自候选列表，
        // 不存在「传了却命中 0 人」这种需要单独判空页的情况（那是关键词反查才有的）
        List<Long> ids = userIds == null ? List.of() : userIds.stream().distinct().toList();
        Page<Order> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));
        IPage<Order> result = orderMapper.selectPage(pager,
                filterWrapper(status, payStatus, null, start, end, null, ids)
                        .last("ORDER BY created_at DESC"));

        Page<AdminOrderRow> mapped = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        mapped.setRecords(toRows(result.getRecords()));
        return mapped;
    }

    /**
     * 「用户订单」的选人候选（v3.117 / 需求 4.29 / 决策 `D-54`）。
     *
     * <p>**列全量用户，不只列下过单的**：v3.116 只列下过单的人，被用户否掉了 ——
     * 那一版把候选范围当成性能问题来设计，而操作人要的是「找得到人」。
     * 没下过单的人选出来是一张空表，但那张空表本身就是答案（「这人确实没订过」）。
     *
     * <p>**为什么自己开接口，不复用 `/admin/user/all`**（v3.123 前是
     * `/admin/address/miniprogram/users`）：那个要
     * `user.address` / `user.view`，本页只挂 `order.view`，只有看单权限的账号一点就 403。
     * 本接口挂在 `order.view` 上并不放大权限：订单列表本来就带着用户昵称与掩码手机号
     * （{@link #toRows}），这里只是把同一批字段换个入口列出，**手机号同样掩码**。
     *
     * <p>`keyword` 只过滤候选列表（空 = 不筛），**它不是订单筛选条件** ——
     * 传空返回第一页人，不会退化成「查全单」。
     *
     * @return 每行带订单数与最近下单日：昵称会重名、手机号只记得尾号时，
     *         这两个数才是认人的依据（「一次订 20 份那个」）
     */
    public IPage<UserPickerRow> usersForPicker(String keyword, int page, int pageSize) {
        String kw = keyword == null ? "" : keyword.trim();
        Page<User> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 50));
        IPage<User> users = userMapper.selectPage(pager, Wrappers.<User>lambdaQuery()
                .select(User::getId, User::getNickName, User::getPhone, User::getUserType)
                .and(!kw.isEmpty(), w -> w.like(User::getNickName, kw).or().like(User::getPhone, kw))
                // 按 id 倒序而不是 createdAt：老数据的 createdAt 可能为空，
                // 空值在 DESC 里位置由数据库决定，翻页会出现「同一人出现两次」
                .orderByDesc(User::getId));

        List<Long> ids = users.getRecords().stream().map(User::getId).toList();
        Map<Long, Long> counts = new HashMap<>();
        Map<Long, String> lastAt = new HashMap<>();
        if (!ids.isEmpty()) {
            // 只对当前页这 20 人聚合一次：全表 group by 会随用户数线性变慢，
            // 而候选列表只需要「这一页的人各订过几单」
            List<Map<String, Object>> stats = orderMapper.selectMaps(Wrappers.<Order>query()
                    .select("user_id AS uid", "COUNT(*) AS cnt",
                            "DATE_FORMAT(MAX(created_at), '%Y-%m-%d %H:%i') AS last_at")
                    .in("user_id", ids)
                    .groupBy("user_id"));
            for (Map<String, Object> row : stats) {
                Long uid = longOf(pick(row, "uid"));
                if (uid == null) {
                    continue;
                }
                Long cnt = longOf(pick(row, "cnt"));
                counts.put(uid, cnt == null ? 0L : cnt);
                Object at = pick(row, "last_at");
                if (at != null) {
                    lastAt.put(uid, String.valueOf(at));
                }
            }
        }

        List<UserPickerRow> rows = new ArrayList<>(users.getRecords().size());
        for (User user : users.getRecords()) {
            rows.add(new UserPickerRow(user.getId(), user.getNickName(),
                    MaskUtil.phoneShort(user.getPhone()), user.getUserType(),
                    counts.getOrDefault(user.getId(), 0L), lastAt.get(user.getId())));
        }
        Page<UserPickerRow> mapped = new Page<>(users.getCurrent(), users.getSize(), users.getTotal());
        mapped.setRecords(rows);
        return mapped;
    }

    /** 选人候选项。`orderCount` 为 0 也有意义：这人确实没订过，不是「没查到」 */
    public record UserPickerRow(Long id, String nickName, String phone, String userType,
                                long orderCount, String lastOrderAt) {
    }

    /** 聚合结果取列：MySQL 返回别名原样，但换库 / 换驱动时大小写会变，别写死 */
    private static Object pick(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value != null) {
            return value;
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static Long longOf(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }

    /**
     * 关键词 → 命中的用户 id。订单表没有昵称与手机号，只能先查用户再筛订单。
     *
     * <p>**空串返回空集合，但「不限」和「命中 0 人」是两件事**：调用方必须先用
     * {@code keyword.isEmpty()} 区分，否则「搜一个不存在的名字」会退化成查全表。
     */
    private List<Long> userIdsOf(String keyword) {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) {
            return List.of();
        }
        List<User> users = userMapper.selectList(Wrappers.<User>lambdaQuery()
                .select(User::getId)
                .and(w -> w.like(User::getNickName, kw).or().like(User::getPhone, kw)));
        return users.stream().map(User::getId).toList();
    }

    /** 关键词没命中任何人时的空页（保留分页元数据，前端页码不跳） */
    private <T> Page<T> emptyPage(int page, int pageSize) {
        Page<T> empty = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100), 0);
        empty.setRecords(List.of());
        return empty;
    }

    /**
     * 两个订单查询台**共用**的 where 构造。
     *
     * <p>只含筛选、**不含排序**：筛什么可以共，怎么排不能共。两套 SQL 各写一遍，
     * 早晚有一边加了筛选条件另一边没加 —— 那是「同一批单在两个页面数量不同」的来源。
     *
     * @param matchedUserIds 关键词命中用户后收窄的 id 集合；空表示不按关键词筛
     */
    private com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order> filterWrapper(
            String status, String payStatus, Boolean cancelRequested,
            LocalDate serveDateStart, LocalDate serveDateEnd, Long userId, List<Long> matchedUserIds) {
        return Wrappers.<Order>lambdaQuery()
                .eq(status != null && !status.isBlank(), Order::getStatus, status)
                .eq(payStatus != null && !payStatus.isBlank(), Order::getPayStatus, payStatus)
                .eq(Boolean.TRUE.equals(cancelRequested), Order::getCancelRequested, true)
                .ge(serveDateStart != null, Order::getServeDate, serveDateStart)
                .le(serveDateEnd != null, Order::getServeDate, serveDateEnd)
                .eq(userId != null, Order::getUserId, userId)
                .in(!matchedUserIds.isEmpty(), Order::getUserId, matchedUserIds);
    }

    /**
     * 按订单号取 ID。扫标签上的小程序码落地时用 —— 扫码进来手里只有订单号。
     */
    public Long idByOrderNo(String orderNo) {
        return orderService.byOrderNo(orderNo).getId();
    }

    public AdminOrderRow detail(Long orderId) {
        Order order = orderService.require(orderId);
        AdminOrderRow row = toRows(List.of(order)).get(0);
        // 打印记录只给详情：列表一次 20 单，把日志表扫一遍不值当（需求 6.2）
        return new AdminOrderRow(row.order(), row.userNickName(), row.userPhone(),
                row.contactPhone(), row.print(), printService.recordsOf(orderId));
    }

    /**
     * 催收清单（v3.50 / 需求 4.21 / `F-F07`）：**餐已经给了、钱还没到**的单。
     *
     * <p>口径 {@code status ∈ {ready, completed}} 且 {@code pay_status ∈ {unpaid, claimed}}，
     * **不限供餐日** —— 要捞的正是往期漏收的单，带上默认的「明天」等于先把要找的单排除掉。
     *
     * <p>含「出餐（配送中）」而不等「已完成」：现金单是在门口、在取餐那一刻收的钱，
     * 等他点完「已送达」再催，等于把整天的现金单全堆到晚上。
     *
     * <p>按供餐日升序：欠得最久的排最前。同一天按订单号，方便照着顺序一单一单核。
     */
    public IPage<AdminOrderRow> collect(int page, int pageSize) {
        Page<Order> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));
        IPage<Order> result = orderMapper.selectPage(pager, collectQuery());

        Page<AdminOrderRow> mapped = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        mapped.setRecords(toRows(result.getRecords()));
        return mapped;
    }

    /** 催收清单的筛选与排序，分页查询与导出共用一份，避免两处口径写出差别。 */
    private static com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order> collectQuery() {
        return Wrappers.<Order>lambdaQuery()
                .in(Order::getStatus, List.of(OrderStatus.READY, OrderStatus.COMPLETED))
                .in(Order::getPayStatus, List.of(PayStatus.UNPAID, PayStatus.CLAIMED))
                .orderByAsc(Order::getServeDate)
                .orderByAsc(Order::getOrderNo);
    }

    /**
     * 导出催收清单（v3.50）。
     *
     * <p>不分页：单日几百单的量级，一次写完最省事，也不会出现「导出的比页面少」。
     * 手机号按掩码导出 —— 这张表常在店里传阅，完整号码没什么用处。
     */
    public byte[] exportCollect() {
        List<Order> orders = orderMapper.selectList(collectQuery());
        // toRows 会批量补昵称，且**顺序与入参一致**，按下标配对即可，不必再按 ID 回查
        List<AdminOrderRow> mapped = toRows(orders);
        List<CollectExcelRow> rows = new ArrayList<>(orders.size());
        LocalDate today = clock.today();
        for (int i = 0; i < orders.size(); i++) {
            Order order = orders.get(i);
            rows.add(new CollectExcelRow(
                    order.getOrderNo(),
                    order.getServeDate() == null ? "" : order.getServeDate().toString(),
                    mapped.get(i).userNickName(),
                    mapped.get(i).contactPhone(),
                    yuan(order.getTotalAmount()),
                    "delivery".equals(order.getDeliveryType()) ? "配送" : "自取",
                    PayStatus.label(order.getPayStatus()),
                    overdueDays(order.getServeDate(), today),
                    order.getRemark() == null ? "" : order.getRemark()));
        }

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (com.alibaba.excel.ExcelWriter writer = com.alibaba.excel.EasyExcel.write(out).build()) {
            com.alibaba.excel.write.metadata.WriteSheet sheet = com.alibaba.excel.EasyExcel
                    .writerSheet(0, "待收款").head(CollectExcelRow.class).build();
            writer.write(rows, sheet);
        }
        return out.toByteArray();
    }

    /** 逾期天数：供餐日到今天是第几天。当天出的餐算 0 天，不算逾期。 */
    private static int overdueDays(LocalDate serveDate, LocalDate today) {
        if (serveDate == null) {
            return 0;
        }
        long days = java.time.temporal.ChronoUnit.DAYS.between(serveDate, today);
        return (int) Math.max(0, days);
    }

    private static String yuan(Integer fen) {
        return fen == null ? "0.00" : String.format("%.2f", fen / 100.0);
    }

    /** 催收清单导出的一行。列顺序即表头顺序，采购 / 收银照着念就行 */
    public static class CollectExcelRow {
        @com.alibaba.excel.annotation.ExcelProperty("订单号")
        private String orderNo;
        @com.alibaba.excel.annotation.ExcelProperty("供餐日")
        private String serveDate;
        @com.alibaba.excel.annotation.ExcelProperty("顾客")
        private String nickName;
        @com.alibaba.excel.annotation.ExcelProperty("联系电话")
        private String phone;
        @com.alibaba.excel.annotation.ExcelProperty("金额（元）")
        private String amount;
        @com.alibaba.excel.annotation.ExcelProperty("取送")
        private String deliveryType;
        @com.alibaba.excel.annotation.ExcelProperty("收款状态")
        private String payStatus;
        @com.alibaba.excel.annotation.ExcelProperty("逾期天数")
        private int overdueDays;
        @com.alibaba.excel.annotation.ExcelProperty("整单备注")
        private String remark;

        public CollectExcelRow() {
        }

        public CollectExcelRow(String orderNo, String serveDate, String nickName, String phone,
                               String amount, String deliveryType, String payStatus,
                               int overdueDays, String remark) {
            this.orderNo = orderNo;
            this.serveDate = serveDate;
            this.nickName = nickName;
            this.phone = phone;
            this.amount = amount;
            this.deliveryType = deliveryType;
            this.payStatus = payStatus;
            this.overdueDays = overdueDays;
            this.remark = remark;
        }

        public String getOrderNo() {
            return orderNo;
        }

        public String getServeDate() {
            return serveDate;
        }

        public String getNickName() {
            return nickName;
        }

        public String getPhone() {
            return phone;
        }

        public String getAmount() {
            return amount;
        }

        public String getDeliveryType() {
            return deliveryType;
        }

        public String getPayStatus() {
            return payStatus;
        }

        public int getOverdueDays() {
            return overdueDays;
        }

        public String getRemark() {
            return remark;
        }
    }

    /* ==================== 状态流转 ==================== */

    /**
     * 一次批量接/拒的上限，商家可在后台调（默认 20）。
     *
     * 两个入口共用同一个值：接单和拒单的界面是同一张列表、同一套勾选，
     * 配成两个数只会让商家的「全选」有时成功有时报错。
     */
    private int batchLimit() {
        return configService.getPositiveInt(
                ConfigKey.ORDER_BATCH_LIMIT, ConfigKey.ORDER_BATCH_LIMIT_DEFAULT);
    }

    /**
     * 接单（支持批量）。份数在下单时就占住了，这里通常只确认状态。
     *
     * <p><b>例外是「份数已被超时释放」的单</b>（{@code stock_released = true}，v3.86）：
     * 那份份数早被后来的人买走了，接这单必须重新占回来，否则 {@code sold_qty} 与实际要做的
     * 份数长期不符 —— 而份数正是商家次日凌晨采购备料的依据。
     *
     * <p><b>两阶段</b>：先整批只读校验会不会超卖，有超卖且商家没确认过就<b>一行都不写</b>，
     * 把超卖明细返回给前端弹框；确认后带 {@code confirmOversell=true} 重提交才真正执行。
     * 这样不会出现「接了一半、剩一半等确认」的中间态，也满足「取消 = 这批一单都不接」。
     *
     * <p>逐单处理，单笔失败不影响其它单：早上一批十几单里有一单状态不对，
     * 不该让整批都接不了。校验阶段已能判定的（不存在 / 申请取消 / 状态不对）进 {@code skipped}。
     */
    @Transactional
    public AcceptResult accept(Long operatorId, List<Long> orderIds, boolean confirmOversell) {
        if (orderIds == null || orderIds.isEmpty()) {
            throw BizException.param("请选择要接单的订单");
        }
        int maxBatch = batchLimit();
        if (orderIds.size() > maxBatch) {
            throw BizException.param("一次最多接 " + maxBatch + " 单");
        }

        List<String> skipped = new ArrayList<>();
        List<Order> candidates = new ArrayList<>();
        for (Long orderId : orderIds) {
            Order order = orderId == null ? null : orderMapper.selectById(orderId);
            if (order == null) {
                skipped.add("订单不存在：" + orderId);
                continue;
            }
            if (Boolean.TRUE.equals(order.getCancelRequested())) {
                skipped.add(order.getOrderNo() + "：用户已申请取消，请先批或驳再处理");
                continue;
            }
            if (!OrderTransition.ACCEPT.fromStatuses().contains(order.getStatus())) {
                skipped.add(order.getOrderNo() + "：订单状态已变化");
                continue;
            }
            candidates.add(order);
        }

        OversellCheck check = checkOversell(candidates);
        if (!check.items().isEmpty() && !confirmOversell) {
            // 一行不写：让商家决定「照做」还是「回列表重勾」，而不是先接一半再问他
            return new AcceptResult(List.of(), skipped, List.of(), check.items());
        }

        List<String> accepted = new ArrayList<>();

        for (Order order : candidates) {
            boolean released = Boolean.TRUE.equals(order.getStockReleased());
            // 业务时间戳与流转记录取同一个 now：两处差几毫秒，排查时会以为是两次操作
            LocalDateTime now = LocalDateTime.now();
            LambdaUpdateWrapper<Order> update = Wrappers.<Order>lambdaUpdate()
                    .set(Order::getStatus, OrderTransition.ACCEPT.target())
                    .set(Order::getAcceptedAt, now);
            if (released) {
                // 占份成功即清标记：清不掉的话，之后拒单时 releaseStock 见 true 直接跳过，份数永久少掉
                update.set(Order::getStockReleased, false);
            }
            update.eq(Order::getId, order.getId())
                    .in(Order::getStatus, OrderTransition.ACCEPT.fromStatuses())
                    .eq(Order::getCancelRequested, false)
                    // 释放标记必须与校验时一致：期间被超时任务置过 true，就走不了「不占份」这条
                    .eq(Order::getStockReleased, released);
            int affected = orderMapper.update(null, update);
            if (affected == 0) {
                skipped.add(order.getOrderNo() + "：订单状态已变化");
                continue;
            }
            if (released) {
                // allowOversell 只有商家确认过的那些单为 true：份数如实累加，允许超过限量
                orderService.reoccupyStock(order, check.oversellOrderIds().contains(order.getId()));
            }
            accepted.add(order.getOrderNo());
            statusLogService.record(order.getId(), OrderTransition.ACCEPT.logAction(),
                    order.getStatus(), OrderTransition.ACCEPT.target(), null, now);
            // 通知用户「已接单」。用更新前的对象即可：模板只用到订单号、明细、供餐日这些不变字段
            notifyService.accepted(order);
        }

        log.info("批量接单 操作人={} 成功={} 跳过={} 超卖确认={}",
                operatorId, accepted.size(), skipped.size(), confirmOversell);
        return new AcceptResult(accepted, skipped, List.of(), List.of());
    }

    /**
     * 只读校验：这批单里有哪些「释放单重新占份会超出限量」，各差几份。
     *
     * <p>同一批里可能有多张释放单指向同一盒饭，所以要<b>按批累计</b>已经算进去的份数 ——
     * 每单都拿库里的 {@code sold_qty} 去比，会漏掉「单独看都不超、加起来超了」的情况。
     *
     * <p>不限量的盒饭（{@code limit_qty} 为空）永远不算超卖。
     */
    private OversellCheck checkOversell(List<Order> candidates) {
        List<OversellItem> items = new ArrayList<>();
        Set<Long> oversellOrderIds = new HashSet<>();
        Map<String, Integer> remainCache = new HashMap<>();
        Map<String, Integer> pending = new HashMap<>();

        for (Order order : candidates) {
            if (!Boolean.TRUE.equals(order.getStockReleased())
                    || order.getItems() == null || order.getItems().isEmpty()) {
                continue;
            }
            for (OrderItem item : order.getItems()) {
                int qty = item.qtyOrZero();
                if (qty <= 0) {
                    continue;
                }
                String key = order.getServeDate() + "|" + item.comboId();
                if (!remainCache.containsKey(key)) {
                    remainCache.put(key, orderService.remainQty(order.getServeDate(), item.comboId()));
                }
                Integer remain = remainCache.get(key);
                int already = pending.getOrDefault(key, 0);
                if (remain != null) {
                    int available = remain - already;
                    if (available < qty) {
                        int shortQty = qty - Math.max(available, 0);
                        items.add(new OversellItem(order.getOrderNo(), item.name(), shortQty));
                        oversellOrderIds.add(order.getId());
                    }
                }
                pending.put(key, already + qty);
            }
        }
        return new OversellCheck(items, oversellOrderIds);
    }

    /** @param items 超卖明细，逐行「订单号 + 盒饭 + 差几份」 */
    private record OversellCheck(List<OversellItem> items, Set<Long> oversellOrderIds) {
    }

    /**
     * 拒单：原因必填、释放份数；「用户声称已付款」的单必须回答一次「钱收到没有」（v3.69）。
     *
     * <p><b>为什么要问这一句</b>：claimed = 用户点了「我已付款」但商家还没核对。
     * 以前一律当已收、转「待退款」，于是对账里凭空多出一笔要退的钱 ——
     * 商家从没确认收到过，却要为一笔查无实据的款子负责。现在把判断交回给人：
     * 选具体收款方式 = 钱确实到了（转待退款，并写下从哪个口袋进的）；
     * 选「未付款」= 用户报了但没付（销掉申报、按未收款结案，账上归零）。
     *
     * <p>{@code unpaid} 本来就没钱可退、{@code paid} 的钱一定在手上，这两种不追问。
     *
     * @param receiveMethod 仅对 claimed 单必填：{@link PayStatus#NO_RECEIPT} 或
     *                      字典 {@code pay_method} 的存值
     */
    @Transactional
    public OrderService.OrderView reject(Long operatorId, Long orderId, String reason,
                                         String receiveMethod) {
        String trimmed = requireReason(reason);
        Order order = orderService.require(orderId);
        OrderTransition.REJECT.require(order.getStatus());

        String pay = order.getPayStatus();
        boolean claimed = PayStatus.CLAIMED.equals(pay);
        // 未收 / 已确认收款的单不追问；只有「用户报了、我们不知道」的那一堆要人回答
        String receipt = claimed ? requireReceiveMethod(receiveMethod) : null;

        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStatus, OrderTransition.REJECT.target())
                .set(Order::getRejectReason, trimmed)
                .eq(Order::getId, orderId)
                .in(Order::getStatus, OrderTransition.REJECT.fromStatuses()));
        if (affected == 0) {
            // 上面刚校验过状态，走到这里只可能是并发改动，与「状态本来就不对」要给不同的话
            throw BizException.conflict("订单状态已变化，请刷新后重试");
        }

        // 先记拒单再动份数与收款：时间轴上「已拒单」要排在「转入待退款」之前
        statusLogService.record(orderId, OrderTransition.REJECT.logAction(),
                order.getStatus(), OrderTransition.REJECT.target(), trimmed, LocalDateTime.now());
        // 已结账日拒单让应收变少，必须留痕（P0-1）；拒单原因本来就是必填，直接带过去
        snapshotService.recordOrderStatusChange(order, order.getStatus(),
                OrderTransition.REJECT.target(), trimmed, operatorId);
        orderService.releaseStock(order);
        if (claimed) {
            if (PayStatus.NO_RECEIPT.equals(receipt)) {
                orderService.voidClaim(orderId, "拒单时核实：没收到这笔钱");
            } else {
                orderService.moveToRefunding(orderId, receipt);
            }
        } else {
            orderService.moveToRefundingIfPaid(orderId);
        }
        log.info("商家拒单 orderNo={} 操作人={} 原收款状态={} 收款核实={} 原因={}",
                order.getOrderNo(), operatorId, pay, claimed ? receipt : "无需核实", trimmed);
        Order rejected = orderService.require(orderId);
        // 拒单 = 这单没了，券要退回（相对期顺延被锁时长；固定期已过节则置过期并发消息）
        couponSettleService.settleOnTerminal(rejected);
        // 拒单必须通知到人：用户可能已经转了钱，只靠他自己刷页面发现太晚
        notifyService.rejected(rejected);
        return orderService.toView(rejected);
    }

    /**
     * 拒单时的收款核实：必填，{@link PayStatus#NO_RECEIPT} 原样返回，其余按字典校验。
     *
     * <p>提示语把两条出路都写出来 —— 只说「请选择收款情况」，商家会以为是多此一举
     * 的必填项，随手点一个就过去了；这两条路在账上是完全相反的结论。
     */
    private String requireReceiveMethod(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw BizException.param("这单用户申报了「已付款」，拒单前请先确认钱收到没有："
                    + "选实际收到的收款方式，或选「未付款」。"
                    + "若弹窗里没有这个选项，说明页面还是旧版，刷新后重试（小程序请更新到最新版）");
        }
        if (PayStatus.NO_RECEIPT.equals(value)) {
            return value;
        }
        return dictService.requireValue(DictCodes.PAY_METHOD, "收款方式", value, "拒单");
    }

    /**
     * 批量拒单（v1.53 / 需求 4.11 / F-J11）：整批共用一条原因。
     *
     * 为什么共用一条：批量拒的典型场景是「明天停业」「主菜缺料」，整批本来就是同一个理由；
     * 逐单填一遍等于把最痛的那一步留着。个别单要不同理由，单独拒即可。
     *
     * 逐单走 {@link #reject} 同一条路径（释放份数 → 转待退款 → 通知 → 记流转），
     * 不另写一套 —— 两条路径迟早会分叉，而分叉的那一次就是份数没释放的那一次。
     * 状态已变 / 不存在的单收进 {@code skipped}，不影响其余单。
     */
    @Transactional
    public RejectResult rejectBatch(Long operatorId, List<Long> orderIds, String reason,
                                    String receiveMethod) {
        if (orderIds == null || orderIds.isEmpty()) {
            throw BizException.param("请选择要拒单的订单");
        }
        int maxBatch = batchLimit();
        if (orderIds.size() > maxBatch) {
            throw BizException.param("一次最多拒 " + maxBatch + " 单");
        }
        // 原因先校验：整批共用，没有「这一单不缺原因、那一单缺」的说法
        String trimmed = requireReason(reason);

        // 批里只要有「用户称已付款」的单就必须追问收款情况：整批共用同一个答案，
        // 但答案不能由系统替商家默认 —— 「没收到」是账上的结论，不该被一次批量操作顺手给出
        boolean anyClaimed = false;
        for (Long orderId : orderIds) {
            if (orderId == null) {
                continue;
            }
            Order one = orderMapper.selectById(orderId);
            if (one != null && PayStatus.CLAIMED.equals(one.getPayStatus())) {
                anyClaimed = true;
                break;
            }
        }
        String receipt = anyClaimed ? requireReceiveMethod(receiveMethod) : null;

        List<String> rejected = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Long orderId : orderIds) {
            Order order = orderId == null ? null : orderMapper.selectById(orderId);
            String orderNo = order == null ? String.valueOf(orderId) : order.getOrderNo();
            try {
                reject(operatorId, orderId, trimmed, receipt);
                rejected.add(orderNo);
            } catch (BizException e) {
                // 单笔失败不牵连整批：早上一批十几单里有一单状态不对，不该让整批都拒不了
                skipped.add(orderNo + "：" + e.getMessage());
            }
        }

        log.info("批量拒单 操作人={} 成功={} 跳过={} 原因={}",
                operatorId, rejected.size(), skipped.size(), trimmed);
        return new RejectResult(rejected, skipped);
    }

    /**
     * 推进状态。没有「制作中」：已接单 → 出餐（ready）→ 已完成。
     *
     * 取送方式不改变路径，只改变 ready 那一格的叫法与通知：自取叫「待取餐」要发取餐码，
     * 配送叫「配送中」，不发取餐通知。
     */
    @Transactional
    public OrderService.OrderView advance(Long operatorId, Long orderId, String target) {
        if (target == null || target.isBlank()) {
            throw BizException.param("缺少目标状态");
        }
        Order order = orderService.require(orderId);
        // 命中的转移同时给出目标状态与动作码，不用再按 target 反推该记 ORDER_READY 还是 ORDER_COMPLETE
        OrderTransition transition = OrderTransition.advance(order.getStatus(), target).orElse(null);
        if (transition == null) {
            String next = OrderTransition.nextOf(order.getStatus());
            throw BizException.conflict("订单当前状态（"
                    + OrderStatus.label(order.getStatus(), order.getDeliveryType())
                    + "）不能推进到「" + OrderStatus.label(target, order.getDeliveryType()) + "」"
                    + (next == null ? "" : "，下一步只能是「"
                    + OrderStatus.label(next, order.getDeliveryType()) + "」"));
        }
        // 申请中禁用【出餐】：申请只产生于「已接单 + 已过截单」，此时若一边审批取消
        // 一边把餐做出去，商家就白做一份（需求 4.9 取消申请中）
        if (transition == OrderTransition.READY && Boolean.TRUE.equals(order.getCancelRequested())) {
            throw BizException.conflict("用户已申请取消，请先同意或驳回，再推进出餐");
        }
        // 未到供餐日也放行：商家常要提前把「出餐 → 完成」点一遍串流程。
        // 不拦，只留一条警告 —— 事后翻日志能看出这单是提前操作的。
        if (order.getServeDate() != null && order.getServeDate().isAfter(clock.today())) {
            log.warn("提前推进订单 orderNo={} 供餐日={} 今天={} {} -> {} 操作人={}",
                    order.getOrderNo(), order.getServeDate(), clock.today(),
                    order.getStatus(), target, operatorId);
        }
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStatus, transition.target())
                .eq(Order::getId, orderId)
                .in(Order::getStatus, transition.fromStatuses()));
        if (affected == 0) {
            throw BizException.conflict("订单状态已变化，请刷新后重试");
        }
        log.info("订单推进 orderNo={} {} -> {} 操作人={}",
                order.getOrderNo(), order.getStatus(), transition.target(), operatorId);
        Order advanced = orderService.require(orderId);
        // 出餐与完成分成两个动作码：目标状态不同，商家在时间轴上一眼能看出这单走到哪一步
        statusLogService.record(orderId, transition.logAction(),
                order.getStatus(), transition.target(), null, LocalDateTime.now());
        if (transition == OrderTransition.COMPLETE) {
            // 完成 = 券核销。放在消息之前，核销失败只记 WARN、不影响通知
            couponSettleService.settleOnTerminal(advanced);
        }
        if (transition == OrderTransition.READY) {
            // 自取单发「可以取餐了」+ 取餐码，配送单发「订单配送中」，模板由
            // NotifyService.ready 按取送方式分流 —— 两种单要说的不是同一句话
            notifyService.ready(advanced);
        } else if (transition == OrderTransition.COMPLETE) {
            // 配送单在此刻才算「已送达」、自取单算「已取餐」。只落站内消息：
            // 用户侧 3 个订阅模板额度已被接单 / 拒单 / 出餐占满，见 NotifyType.COMPLETED
            notifyService.completed(advanced);
        }
        return orderService.toView(advanced);
    }

    /**
     * 取餐核销：输 4 位码把订单推到已完成。
     *
     * 只认「出餐（ready）」：待接单还没做、已接单还没出餐，都要先推进到 ready 再核销，
     * 否则等于绕开状态机直接出餐/送达；已完成的不再重复核销。
     * 自取单与配送单同一口径 —— 码是餐盒上的核对凭据，用户看不到不代表商家不能用。
     */
    @Transactional
    public OrderService.OrderView pickupByCode(Long operatorId, String serveDateRaw, String code) {
        LocalDate serveDate = DateParam.parse(serveDateRaw, "供餐日期");
        if (serveDate == null) {
            serveDate = clock.today();
        }
        String trimmed = code == null ? "" : code.trim();
        if (!trimmed.matches("\\d{4}")) {
            throw BizException.param("请输入 4 位取餐码");
        }

        List<Order> hits = orderMapper.selectList(Wrappers.<Order>lambdaQuery()
                .eq(Order::getServeDate, serveDate)
                .eq(Order::getPickupCode, trimmed)
                .last("LIMIT 1"));
        if (hits.isEmpty()) {
            throw BizException.notFound("没有找到取餐码 " + trimmed + " 对应的订单，请核对供餐日");
        }
        Order order = hits.get(0);
        if (!OrderTransition.PICKUP.allows(order.getStatus())) {
            String label = OrderStatus.label(order.getStatus(), order.getDeliveryType());
            if (OrderStatus.ACCEPTED.equals(order.getStatus())) {
                // 已接单还没出餐：连「下一步该点什么」一起给出来，只说不能核销商家会卡在这
                throw BizException.conflict("订单还没出餐（当前「" + label + "」），请先推进到「"
                        + OrderStatus.label(OrderStatus.READY, order.getDeliveryType()) + "」再核销");
            }
            throw BizException.conflict("订单当前状态是「" + label + "」，不能核销");
        }
        // 与 advance 一致：未到供餐日不拦，只留痕（提前核销常出现在串流程时）
        if (serveDate.isAfter(clock.today())) {
            log.warn("提前核销 orderNo={} 供餐日={} 今天={} 操作人={}",
                    order.getOrderNo(), serveDate, clock.today(), operatorId);
        }

        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getStatus, OrderTransition.PICKUP.target())
                .eq(Order::getId, order.getId())
                .in(Order::getStatus, OrderTransition.PICKUP.fromStatuses()));
        if (affected == 0) {
            throw BizException.conflict("订单状态已变化，请刷新后重试");
        }
        log.info("取餐核销 orderNo={} code={} 操作人={}", order.getOrderNo(), trimmed, operatorId);
        // 核销的目标态也是「已完成」，但和商家手动点「完成订单」分成两个动作码：
        // 事后要分得清这单是输码核对的，还是直接点了按钮
        statusLogService.record(order.getId(), OrderTransition.PICKUP.logAction(),
                order.getStatus(), OrderTransition.PICKUP.target(), "取餐码 " + trimmed,
                LocalDateTime.now());
        Order finished = orderService.require(order.getId());
        // 核销是自取单的「完成」入口：与手动点「完成订单」同样要把券结掉
        couponSettleService.settleOnTerminal(finished);
        // 核销是自取单的「完成」入口，与手动点「完成订单」走同一条站内消息（只站内、不推送）
        notifyService.completed(finished);
        return orderService.toView(finished);
    }

    /* ==================== 联系顾客 ==================== */

    /**
     * 调取号码的三道限制**全部走环境变量**（APP_CONTACT_PHONE_*），默认 7 天窗口 / 同单 24h 内 5 次 /
     * 每人每天 100 次。不给后台可调：这是隐私合规里的「按需、限次、留痕」，商家自己放宽等于自证违规。
     *
     * <p>列表里的号码一律是掩码，只有真要打电话时才取一次全号；这次调取会写进订单时间轴，
     * 「谁在什么时候看了哪一单的号码」事后可查。限次防的不是用户，是页面上无意识地
     * 点来点去把号码摊开。
     *
     * <p>返回的明文只在这一次响应的内存里存在，前端不落缓存、不进 data —— 拨完即忘。
     */
    @Transactional
    public String contactPhone(Long operatorId, Long orderId) {
        Order order = orderService.require(orderId);
        LocalDateTime now = LocalDateTime.now();
        int windowDays = appProperties.getContactPhone().getWindowDays();
        int maxPerOrder = appProperties.getContactPhone().getMaxPerOrder24h();
        int maxPerOperatorDay = appProperties.getContactPhone().getMaxPerOperatorDay();

        LocalDateTime terminalAt = terminalAt(order);
        if (terminalAt != null && terminalAt.isBefore(now.minusDays(windowDays))) {
            throw BizException.conflict("订单结束已超过 " + windowDays + " 天，不能再调取顾客号码");
        }

        long inOrder = statusLogMapper.selectCount(Wrappers.<OrderStatusLog>lambdaQuery()
                .eq(OrderStatusLog::getAction, OrderLogActions.EVENT_CONTACT_PHONE)
                .eq(OrderStatusLog::getOrderId, orderId)
                .ge(OrderStatusLog::getCreatedAt, now.minusHours(24)));
        if (inOrder >= maxPerOrder) {
            throw BizException.conflict("这单 24 小时内已调取 " + maxPerOrder
                    + " 次号码，先看订单备注或稍后再试");
        }

        long today = statusLogMapper.selectCount(Wrappers.<OrderStatusLog>lambdaQuery()
                .eq(OrderStatusLog::getAction, OrderLogActions.EVENT_CONTACT_PHONE)
                .eq(OrderStatusLog::getOperatorId, operatorId)
                .ge(OrderStatusLog::getCreatedAt, LocalDate.now().atStartOfDay()));
        if (today >= maxPerOperatorDay) {
            throw BizException.conflict("今天调取号码已达上限 " + maxPerOperatorDay + " 次");
        }

        String phone = contactNumberOf(order);
        if (phone == null) {
            throw BizException.notFound("这笔订单没有留联系电话，无法拨号");
        }
        statusLogService.record(orderId, OrderLogActions.EVENT_CONTACT_PHONE, null, null, "调取号码拨号", now);
        log.info("调取顾客号码 orderNo={} 操作人={}", order.getOrderNo(), operatorId);
        return phone;
    }

    /** 终态时间：订单主表没存完成时间，只能从时间轴里取最后一个终态 */
    private LocalDateTime terminalAt(Order order) {
        if (!OrderStatus.isFinal(order.getStatus())) {
            return null;
        }
        OrderStatusLog last = statusLogMapper.selectOne(Wrappers.<OrderStatusLog>lambdaQuery()
                .eq(OrderStatusLog::getOrderId, order.getId())
                .in(OrderStatusLog::getToStatus,
                        List.of(OrderStatus.COMPLETED, OrderStatus.CANCELLED, OrderStatus.REJECTED))
                .orderByDesc(OrderStatusLog::getCreatedAt)
                .last("LIMIT 1"));
        return last == null ? null : last.getCreatedAt();
    }

    /**
     * 只认下单时确认的收货电话（订单快照）。
     *
     * <p>详情页展示的号码和「联系顾客」拨出去的号码必须同源，否则商家看到 A 拨到 B，
     * 只会以为系统串单。所以这里刻意<b>不回退</b>账号手机号：自取单没留号就是没留号，
     * 让商家看到「未留电话」，而不是悄悄拨一个用户没在这单里确认过的号码。
     */
    private String contactNumberOf(Order order) {
        AddressSnapshot snapshot = order.getAddressSnapshot();
        if (snapshot == null || snapshot.phone() == null || snapshot.phone().isBlank()) {
            return null;
        }
        return snapshot.phone().trim();
    }

    /* ==================== 收款与退款 ==================== */

    /**
     * 确认收款：未收款 / 用户声称已付款 → 已确认收款。
     *
     * <p><b>收款方式必填</b>（需求 4.10 / N-33）：现金单用户根本不点【我已完成付款】，
     * 若确认时不再选一次，这类单永远没有方式值。前端默认带出用户申报值、可改，
     * 两条记录值不同就是「用户说微信、实际收现金」的差异依据。
     *
     * <p><b>两端都调这个接口</b>：网页后台 {@code OrderList.vue} 与小程序
     * {@code pages/merchant/order-detail} 都走 {@code POST /admin/order/payment}，
     * 所以必填校验落地时两端弹窗必须同步上线，否则小程序端确认收款会直接 400。
     *
     * <p>合法值以字典 {@code pay_method} 为准：商家在字典里新增的方式也能直接收，
     * 代码里不再写死三个常量。
     */
    @Transactional
    public OrderService.OrderView confirmPayment(Long operatorId, Long orderId,
                                                 String payMethodRaw) {
        return confirmPayment(operatorId, orderId, payMethodRaw, null);
    }

    /**
     * 确认收款（v3.91 起带实收金额）。
     *
     * <p>{@code receivedAmount} 为空时按 {@code totalAmount} 落库（等价于「收的正好是应收」），
     * 前端弹窗默认带出应收、可改。它与应收不一致时**只提示、不阻断**：
     * 钱确实收了（用户付了原价、或少付几块），不让商家记账比记错更糟。
     *
     * <p><b>实收不进六桶与勾稽</b>：一笔应收 12 的单用户转了 15，若「已收」记 15，
     * 则 12 − 15 = −3，勾稽天天报差额，而这不是错账、是多收了钱。
     * 多收的部分走对账页的「收付差额」那一格，账平、钱也看得见。
     */
    @Transactional
    public OrderService.OrderView confirmPayment(Long operatorId, Long orderId,
                                                 String payMethodRaw, Integer receivedAmount) {
        Order order = orderService.require(orderId);
        String payMethod = dictService.requireValue(DictCodes.PAY_METHOD, "收款方式",
                payMethodRaw, "确认收款");
        if (receivedAmount != null && receivedAmount < 0) {
            throw BizException.param("实收金额不能为负数");
        }
        // 实收默认等于应收：大多数单收的正好是应收，让商家每单都手填一遍只会逼他随便点
        int received = receivedAmount == null ? order.receivedOrTotal() : receivedAmount;
        LocalDateTime now = LocalDateTime.now();
        // 单子已经死了（取消 / 拒单）才收到钱 → 只能退（v3.69）。
        // 若仍记成 paid，「已确认收款」桶只统计有效单，这笔钱在账上会直接消失：
        // 商家明明点过确认，对账却查不到它，比多一笔待退款更难解释
        boolean dead = OrderStatus.CANCELLED.equals(order.getStatus())
                || OrderStatus.REJECTED.equals(order.getStatus());
        String target = dead ? PayStatus.REFUNDING : PayStatus.PAID;
        LambdaUpdateWrapper<Order> update = Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, target)
                .set(Order::getPaidAt, now)
                .set(Order::getPayMethod, payMethod)
                .set(Order::getReceivedAmount, received)
                .eq(Order::getId, orderId)
                .in(Order::getPayStatus, List.of(PayStatus.UNPAID, PayStatus.CLAIMED));
        if (dead) {
            // 待退款台账按它算挂了多久，和拒单那条路径同一个口径
            update.set(Order::getRefundingAt, now);
        }
        int affected = orderMapper.update(null, update);
        if (affected == 0) {
            throw BizException.conflict("当前收款状态是「" + PayStatus.label(order.getPayStatus())
                    + "」，不能确认收款");
        }
        int diff = received - (order.getTotalAmount() == null ? 0 : order.getTotalAmount());
        log.info("确认收款 orderNo={} 操作人={} 方式={} 目标状态={} 应收={} 实收={}",
                order.getOrderNo(), operatorId, payMethod, target, order.getTotalAmount(), received);
        // 与应收不一致时**不阻断但必须留痕**：事后从「收付差额」能还原是哪一单、差多少。
        // 只靠对账页一个汇总数，商家只会看到「今天多了 3 块」却找不到是哪笔
        String note = diff == 0 ? null
                : "应收 " + yuan(order.getTotalAmount()) + " 元，实收 " + yuan(received)
                        + " 元，" + (diff > 0 ? "多收 " : "少收 ") + yuan(Math.abs(diff)) + " 元";
        // from 取更新前的收款状态：未收款直接确认、用户声称后确认，时间轴上能分清这两种来路。
        // 死单直接转待退款记 pay.refunding —— 这时候商家做的其实是「确认这笔钱要退」
        statusLogService.record(orderId, dead ? OrderLogActions.PAY_REFUNDING : OrderLogActions.PAY_CONFIRM,
                order.getPayStatus(), target,
                dead ? "订单已关闭后确认收款，直接转待退款" : note, payMethod, now);
        // 结账后补收不弹框，但必须留痕：否则用户看到「变动额」变了，却在差异清单里找不到原因
        snapshotService.recordPayStatusChange(order, order.getPayStatus(), target,
                dead ? "订单已关闭后确认收款，直接转待退款" : note, operatorId);
        return orderService.toView(orderService.require(orderId));
    }

    /**
     * 回退为未收款。
     *
     * 用在「用户说付了但商家查不到」的场景：状态与事实不符时必须能改回去，
     * 否则商家只能一直挂着一笔不存在的钱。
     *
     * <p><b>v3.69 起也接受 {@code claimed}</b>：这条注释从 v3.50 起就写着「用户说付了
     * 但商家查不到」，可那个场景的状态恰恰是 claimed —— 此前只放开 paid，等于把最需要
     * 这个动作的一堆单挡在门外（用户点了「我已付款」，商家查不到，却只能干看着）。
     * claimed → unpaid 记 {@code pay.void}，paid → unpaid 记 {@code pay.revert}：
     * 前者是「从来没收到，把申报销掉」，后者是「收过又改回来」，账上的含义不同。
     *
     * <p><b>v3.50 起必须填原因</b>（≤200 字），原因写进时间轴并原样进用户站内消息：
     * 用户端只会看到「未收款」，不告诉他为什么，等于让他再来问一遍。
     *
     * @param reason 回退原因，必填
     */
    @Transactional
    public OrderService.OrderView revertPayment(Long operatorId, Long orderId, String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw BizException.param("回退收款必须填写原因，用户端会直接看到");
        }
        if (trimmed.length() > 200) {
            throw BizException.param("回退原因最多 200 字");
        }
        Order order = orderService.require(orderId);
        String from = order.getPayStatus();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.UNPAID)
                .set(Order::getPaidAt, null)
                .eq(Order::getId, orderId)
                .in(Order::getPayStatus, List.of(PayStatus.PAID, PayStatus.CLAIMED)));
        if (affected == 0) {
            throw BizException.conflict("只有「已确认收款」或「用户声称已付款」可以回退，当前状态是「"
                    + PayStatus.label(from) + "」");
        }
        log.info("收款回退 orderNo={} 操作人={} {} -> 未收款 原因={}",
                order.getOrderNo(), operatorId, from, trimmed);
        boolean claimedOnly = PayStatus.CLAIMED.equals(from);
        statusLogService.record(orderId,
                claimedOnly ? OrderLogActions.PAY_VOID : OrderLogActions.PAY_REVERT,
                from, PayStatus.UNPAID, trimmed, LocalDateTime.now());
        // 收款状态往回改就是改账：claimed 在账上是「待核对的钱」，销掉它同样让这个数变少，
        // 所以两种来路都要记 —— 只记 paid 那种，已结账日的差异清单会缺一行解释
        snapshotService.recordPayStatusChange(order, from, PayStatus.UNPAID,
                trimmed, operatorId);
        // 只改状态不说话，是这类纠纷里最糟的一步：用户以为付了、系统显示未收，却没人解释
        Order reverted = orderService.require(orderId);
        notifyService.payReverted(reverted, trimmed);
        return orderService.toView(reverted);
    }

    /**
     * 撤销待退款：核实后其实没收到这笔钱，待退款 → 未收款。
     *
     * <p>为什么需要它：待退款是个「已经按已收处理」的桶（净已收 = 已收 + 待退 + 退单留下的钱），
     * 一旦误判进来，这单就只能往前走 —— 要么标记已退款（钱没退过，账上造假），
     * 要么让这笔虚账永久挂在差异清单里。拒单时选错收款情况（真实场景里手滑一次就够）
     * 就会走到这里，所以必须有一条往回走的路。
     *
     * <p>三个字段一起清（{@code paid_at} / {@code refunding_at} / {@code pay_method}）：
     * 撤销的结论是「从来没收到」，留着其中任何一个，账上都还承认「从某个渠道收过」，
     * 渠道净额会多算一笔；{@code refunding_at} 还决定退款台账里「挂了多少天」，
     * 不清掉会让一笔已撤销的账继续占着最久那一行。
     *
     * @param reason 撤销原因，必填 ≤200 字，原样进用户站内消息
     */
    @Transactional
    public OrderService.OrderView cancelRefunding(Long operatorId, Long orderId, String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw BizException.param("撤销待退款必须填写原因，用户端会直接看到");
        }
        if (trimmed.length() > 200) {
            throw BizException.param("撤销原因最多 200 字");
        }
        Order order = orderService.require(orderId);
        String from = order.getPayStatus();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.UNPAID)
                .set(Order::getPaidAt, null)
                .set(Order::getRefundingAt, null)
                .set(Order::getPayMethod, null)
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.REFUNDING));
        if (affected == 0) {
            // 带 refunding 条件更新就是防重：同一单点两次，第二次在这里失败而不是重复记账
            throw BizException.conflict("只有「待退款」的单可以撤销，当前状态是「"
                    + PayStatus.label(from) + "」");
        }
        log.info("撤销待退款 orderNo={} 操作人={} 原因={}",
                order.getOrderNo(), operatorId, trimmed);
        statusLogService.record(orderId, OrderLogActions.PAY_REFUNDING_VOID,
                from, PayStatus.UNPAID, trimmed, LocalDateTime.now());
        // 待退款在六桶里算「已收」：撤掉它，净已收跟着少一笔，已结账日必须留痕
        snapshotService.recordPayStatusChange(order, from, PayStatus.UNPAID, trimmed, operatorId);
        Order reverted = orderService.require(orderId);
        // 用户那边一直看着「待退款」，突然变回未收款必须说明白 —— 和回退收款同一个道理
        notifyService.payReverted(reverted, trimmed);
        return orderService.toView(reverted);
    }

    /**
     * 标记退款完成：待退款 → 已退款。
     *
     * 条件更新带 `pay_status='refunding'`，重复点第二次会失败 ——
     * 这就是「防重复退」的落地方式，同时留下操作人与时间。
     *
     * <p><b>为什么必须记金额（v1.53 / 需求 4.10 / `F-F06`）</b>：线下退款天然会有部分退
     * （少送一份、扣掉已经发生的配送费）。只标「已退款」而不记金额，账面上「这单退了」
     * 和「退了 12 块」是两回事，月底对不上账时没有任何依据。
     *
     * <p><b>为什么必须记「退到哪个口袋」（P0-3）</b>：渠道净额靠它。没有这一列，
     * 月底只能看到「一共退了 180」，算不出微信退了 60、现金退了 120，
     * 也就没法跟任何一个钱包核对。
     *
     * @param refundAmount   实际退款金额（分）。为 null 时按订单合计（兼容没带金额的旧版小程序）；
     *                       须 &gt;0 且 ≤ 订单合计 —— 退得比收得多不是「大方」，是错账
     * @param refundMethod   退款方式，字典 {@code pay_method} 的 item_value；必填
     * @param refundReason   退款原因，见 {@link RefundReason}；必填
     * @param remark         退款备注（选填，≤200）：退到哪个账户、为什么少退
     */
    @Transactional
    public OrderService.OrderView refund(Long operatorId, Long orderId,
                                         Integer refundAmount, String refundMethod,
                                         String refundReason, String remark) {
        Order order = orderService.require(orderId);
        int total = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
        int amount = refundAmount == null ? total : refundAmount;
        if (amount <= 0) {
            throw BizException.param("退款金额必须大于 0");
        }
        if (total > 0 && amount > total) {
            throw BizException.param("退款金额不能超过订单合计（" + total + " 分）");
        }
        // 方式与原因都是结构化字段，不是备注的替代品：漏填不会报错，只会让月底的渠道账
        // 和原因统计凭空少一块，而那时才发现就补不回来了
        String method = trimToNull(refundMethod);
        if (method == null) {
            throw BizException.param("请选择退款方式（微信 / 支付宝 / 现金）");
        }
        if (method.length() > 64) {
            throw BizException.param("退款方式不合法");
        }
        String reasonCode = trimToNull(refundReason);
        if (reasonCode == null) {
            throw BizException.param("请选择退款原因");
        }
        if (!RefundReason.isValid(reasonCode)) {
            throw BizException.param("退款原因不合法");
        }
        String trimmedRemark = remark == null || remark.isBlank() ? null : remark.trim();
        if (trimmedRemark != null && trimmedRemark.length() > 200) {
            throw BizException.param("退款备注最多 200 字");
        }

        LocalDateTime now = LocalDateTime.now();
        int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getPayStatus, PayStatus.REFUNDED)
                .set(Order::getRefundedAt, now)
                .set(Order::getRefundOperator, operatorId)
                .set(Order::getRefundAmount, amount)
                .set(Order::getRefundMethod, method)
                .set(Order::getRefundReason, reasonCode)
                .set(Order::getRefundRemark, trimmedRemark)
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.REFUNDING));
        if (affected == 0) {
            throw BizException.conflict("只有「待退款」可以标记退款，当前状态是「"
                    + PayStatus.label(order.getPayStatus()) + "」");
        }
        log.info("标记退款完成 orderNo={} 操作人={} 金额={}分 方式={} 原因={} 备注={}",
                order.getOrderNo(), operatorId, amount, method, reasonCode, trimmedRemark);
        statusLogService.record(orderId, OrderLogActions.PAY_REFUND,
                PayStatus.REFUNDING, PayStatus.REFUNDED,
                "退款 " + yuanText(amount) + "｜" + PayMethod.label(method)
                        + "｜" + RefundReason.label(reasonCode)
                        + (trimmedRemark == null ? "" : "｜" + trimmedRemark),
                now);
        // 待退款 → 已退款属「退款」档：不打扰商家填原因，但金额必须进差异清单 ——
        // 净已收正好减少这个数，不写下来，「变动额」那一格就变成没头没尾的数字
        snapshotService.recordPayStatusChange(order, PayStatus.REFUNDING, PayStatus.REFUNDED,
                "退款 " + yuanText(amount) + "｜" + PayMethod.label(method)
                        + "｜" + RefundReason.label(reasonCode), operatorId);
        // 钱退回去了必须让用户知道（只落站内消息，不占订阅消息额度，见 NotifyService.MESSAGE_ONLY）
        notifyService.refunded(orderService.require(orderId));
        return orderService.toView(orderService.require(orderId));
    }

    /**
     * 更正已退款记录（P0-3）：金额 / 方式 / 原因填错了。
     *
     * <p><b>为什么不许删了重退</b>：状态机只允许 refunding → refunded，一旦回到 refunding
     * 就多出一条「可退款」的口子，等于给重复退款开了后门。所以只改字段，不碰状态。
     *
     * <p><b>为什么必须填更正原因</b>：这是唯一能无声改掉历史金额的入口。
     * 留原因 + 旧值进审计，才守得住「账上的数字有人负责」这件事。
     *
     * @param correctReason 更正原因，必填
     */
    @Transactional
    public OrderService.OrderView correctRefund(Long operatorId, Long orderId,
                                                Integer refundAmount, String refundMethod,
                                                String refundReason, String remark,
                                                String correctReason) {
        Order order = orderService.require(orderId);
        if (!PayStatus.REFUNDED.equals(order.getPayStatus())) {
            throw BizException.conflict("只有「已退款」的记录可以更正");
        }
        String why = trimToNull(correctReason);
        if (why == null) {
            throw BizException.param("请填写更正原因");
        }
        int total = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
        int before = order.getRefundAmount() == null ? total : order.getRefundAmount();
        int after = refundAmount == null ? before : refundAmount;
        if (after <= 0) {
            throw BizException.param("退款金额必须大于 0");
        }
        if (total > 0 && after > total) {
            throw BizException.param("退款金额不能超过订单合计（" + total + " 分）");
        }
        String method = trimToNull(refundMethod);
        if (method == null) {
            throw BizException.param("请选择退款方式");
        }
        String reasonCode = trimToNull(refundReason);
        if (reasonCode == null || !RefundReason.isValid(reasonCode)) {
            throw BizException.param("退款原因不合法");
        }
        String trimmedRemark = remark == null || remark.isBlank() ? null : remark.trim();
        if (trimmedRemark != null && trimmedRemark.length() > 200) {
            throw BizException.param("退款备注最多 200 字");
        }

        String beforeMethod = order.getRefundMethod();
        String beforeReason = order.getRefundReason();
        orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                .set(Order::getRefundAmount, after)
                .set(Order::getRefundMethod, method)
                .set(Order::getRefundReason, reasonCode)
                .set(Order::getRefundRemark, trimmedRemark)
                .eq(Order::getId, orderId)
                .eq(Order::getPayStatus, PayStatus.REFUNDED));

        StringBuilder change = new StringBuilder();
        if (before != after) {
            change.append("金额 ").append(yuanText(before)).append(" → ").append(yuanText(after)).append("；");
        }
        if (!java.util.Objects.equals(beforeMethod, method)) {
            change.append("方式 ").append(PayMethod.label(beforeMethod)).append(" → ")
                    .append(PayMethod.label(method)).append("；");
        }
        if (!java.util.Objects.equals(beforeReason, reasonCode)) {
            change.append("原因 ").append(RefundReason.label(beforeReason)).append(" → ")
                    .append(RefundReason.label(reasonCode)).append("；");
        }
        String summary = change.length() == 0 ? "无字段变化" : change.substring(0, change.length() - 1);
        statusLogService.record(orderId, OrderLogActions.PAY_REFUND_CORRECT,
                PayStatus.REFUNDED, PayStatus.REFUNDED,
                "更正退款记录：" + summary + "｜原因：" + why, LocalDateTime.now());
        // 更正金额会直接改掉净已收，而这是唯一能无声改历史的入口 —— 差额必须落进差异清单。
        // 方式/原因的更正不动钱，只进时间轴，不往对账页塞噪音
        if (before != after) {
            snapshotService.recordAdjust(order, com.xxxfhf.meal.finance.domain.FinanceSnapshotAdjust
                            .FIELD_REFUND_AMOUNT,
                    String.valueOf(before), String.valueOf(after),
                    com.xxxfhf.meal.finance.domain.FinanceSnapshotAdjust.TAG_CORRECT, why, operatorId);
        }
        log.info("更正退款记录 orderNo={} 操作人={} {} 更正原因={}",
                order.getOrderNo(), operatorId, summary, why);
        return orderService.toView(orderService.require(orderId));
    }

    /**
     * 退款台账列表（P0-3）。
     *
     * @param tab refunding 待退（挂得最久的在前） / refunded 已退（最近退的在前）
     */
    public IPage<RefundRow> refundPage(int page, int pageSize, String tab, String keyword) {
        Page<Order> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));
        IPage<Order> result = orderMapper.selectPage(pager, refundQuery(tab, keyword));
        Page<RefundRow> mapped = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        mapped.setRecords(toRefundRows(result.getRecords()));
        return mapped;
    }

    /**
     * 退款台账的筛选与排序。
     *
     * <p>待退按 {@code refunding_at} 升序：挂得最久的排最前，那是唯一需要立刻处理的。
     * 已退按 {@code refunded_at} 倒序：刚退的排最前，方便顾客来问时一眼找到。
     */
    private static com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Order> refundQuery(
            String tab, String keyword) {
        boolean refunded = "refunded".equals(tab);
        var wrapper = Wrappers.<Order>lambdaQuery()
                .eq(Order::getPayStatus, refunded ? PayStatus.REFUNDED : PayStatus.REFUNDING);
        if (keyword != null && !keyword.isBlank()) {
            String like = keyword.trim();
            wrapper.like(Order::getOrderNo, like);
        }
        if (refunded) {
            wrapper.orderByDesc(Order::getRefundedAt);
        } else {
            wrapper.orderByAsc(Order::getRefundingAt).orderByAsc(Order::getOrderNo);
        }
        return wrapper;
    }

    private List<RefundRow> toRefundRows(List<Order> orders) {
        List<RefundRow> rows = new ArrayList<>(orders.size());
        LocalDate today = clock.today();
        for (Order order : orders) {
            int total = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
            int actual = order.getRefundAmount() == null ? total : order.getRefundAmount();
            boolean refunded = PayStatus.REFUNDED.equals(order.getPayStatus());
            long pendingDays = 0;
            if (!refunded && order.getRefundingAt() != null) {
                pendingDays = Math.max(0, today.toEpochDay() - order.getRefundingAt().toLocalDate().toEpochDay());
            }
            // 少退了钱却没说为什么：这是月底最容易被追问的一行，页面上标黄
            int diff = refunded ? total - actual : 0;
            boolean diffUnexplained = diff != 0
                    && (order.getRefundRemark() == null || order.getRefundRemark().isBlank());
            rows.add(new RefundRow(
                    order.getId(),
                    order.getOrderNo(),
                    order.getAddressSnapshot() == null ? null : order.getAddressSnapshot().contactName(),
                    order.getServeDate() == null ? null : order.getServeDate().toString(),
                    total,
                    order.discountOrZero(),
                    order.originalAmount(),
                    // 券名只在真用了券时才查：绝大多数退款单不用券，列表不因此多一次查询
                    order.discountOrZero() > 0 ? couponService.nameOfOrder(order.getId()) : null,
                    refunded ? actual : null,
                    diff,
                    order.getRefundMethod(),
                    refunded ? PayMethod.label(order.getRefundMethod()) : null,
                    order.getRefundReason(),
                    refunded ? RefundReason.label(order.getRefundReason()) : null,
                    order.getRefundRemark(),
                    order.getPayStatus(),
                    PayStatus.label(order.getPayStatus()),
                    order.getRefundingAt(),
                    pendingDays,
                    order.getRefundedAt(),
                    order.getRefundOperator(),
                    order.getRefundOperator() == null || order.getRefundOperator() == 0L
                            ? "系统" : operatorNameOf(order.getRefundOperator()),
                    diffUnexplained,
                    // 逾期判定放后端：阈值是配置项，前端硬编码一份迟早跟配置对不上
                    !refunded && pendingDays >= refundOverdueDays));
        }
        return rows;
    }

    /** 操作人名称：查不到（账号已删）就退回「未知用户」，不显示空白 */
    private String operatorNameOf(Long operatorId) {
        if (operatorId == null) {
            return null;
        }
        var user = userMapper.selectById(operatorId);
        return user == null ? "未知用户" : user.getNickName();
    }

    /**
     * 导出台账（P0-3）。不分页：单店几百笔的量级，一次写完最省事。
     */
    public byte[] exportRefunds(String tab) {
        List<Order> orders = orderMapper.selectList(refundQuery(tab, null));
        List<RefundRow> rows = toRefundRows(orders);
        List<RefundExcelRow> excel = new ArrayList<>(rows.size());
        for (RefundRow row : rows) {
            excel.add(new RefundExcelRow(row.orderNo(),
                    row.serveDate() == null ? "" : row.serveDate(),
                    row.contactName() == null ? "自取顾客" : row.contactName(),
                    yuan(row.totalAmount()),
                    // 券名与原价只在用了券时有值：一张表只说「订单金额」会把券后价当录错
                    row.couponName() == null
                            ? "" : row.couponName() + "（−" + yuan(row.discountAmount()) + "）",
                    row.discountAmount() > 0 ? yuan(row.originalAmount()) : "",
                    row.refundAmount() == null ? "" : yuan(row.refundAmount()),
                    row.diff() == 0 ? "" : yuan(row.diff()),
                    row.refundReasonLabel() == null ? "未记录" : row.refundReasonLabel(),
                    row.refundMethodLabel() == null ? "未记录" : row.refundMethodLabel(),
                    row.refundRemark() == null ? "" : row.refundRemark(),
                    row.payStatusLabel(),
                    "refunding".equals(row.payStatus()) ? row.pendingDays() + " 天" : "",
                    row.refundedAt() == null ? "" : row.refundedAt().toLocalDate().toString(),
                    row.operatorName() == null ? "" : row.operatorName()));
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (com.alibaba.excel.ExcelWriter writer = com.alibaba.excel.EasyExcel.write(out).build()) {
            writer.write(excel, com.alibaba.excel.EasyExcel
                    .writerSheet(0, "refunded".equals(tab) ? "已退款" : "待退款")
                    .head(RefundExcelRow.class).build());
        }
        return out.toByteArray();
    }

    /** 分转「12.50 元」，只用于给用户看的文案；对账一律用分 */
    private static String yuanText(int cent) {
        return String.format("%.2f 元", cent / 100.0);
    }

    /** 去空白并归一：空串一律变 null，避免「填了空格就等于填了」这种假通过 */
    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /* ==================== 取消申请审批 ==================== */

    /**
     * 审批用户的取消申请。
     *
     * 同意：订单转已取消 + 释放份数 + 已收钱转待退款；
     * 驳回：只清掉申请标记，订单回到正常流转（接单按钮随之恢复），备注原因回给用户。
     */
    @Transactional
    public OrderService.OrderView handleCancelRequest(Long operatorId, Long orderId,
                                                      boolean approve, String remark) {
        return doHandleCancelRequest(operatorId, orderId, approve, remark,
                approve ? CancelRequest.APPROVED : CancelRequest.REJECTED);
    }

    /**
     * 超时自动同意（N-14）。
     *
     * 与商家手动同意走同一条逻辑，只有两处不同：结果记 `auto_approved`、
     * 操作人留空表示系统。**不另写一套状态流转**，否则两条路径迟早会分叉。
     */
    @Transactional
    public OrderService.OrderView autoApproveCancelRequest(Long orderId, int timeoutHours) {
        return doHandleCancelRequest(null, orderId, true,
                "超过 " + timeoutHours + " 小时未处理，系统自动同意", CancelRequest.AUTO_APPROVED);
    }

    private OrderService.OrderView doHandleCancelRequest(Long operatorId, Long orderId,
                                                         boolean approve, String remark,
                                                         String result) {
        Order order = orderService.require(orderId);
        if (!Boolean.TRUE.equals(order.getCancelRequested())) {
            throw BizException.conflict("该订单没有待处理的取消申请");
        }
        String trimmedRemark = remark == null || remark.isBlank() ? null : remark.trim();
        LocalDateTime now = LocalDateTime.now();
        CancelRequest origin = order.getCancelRequest();
        CancelRequest handled = new CancelRequest(
                origin == null ? null : origin.reason(),
                origin == null ? null : origin.appliedAt(),
                now,
                result,
                operatorId,
                trimmedRemark);

        // 定时任务没有登录态，操作人与来源必须显式给 —— 事后看到「系统同意的」，
        // 才知道当时商家根本没处理，这跟「商家点了同意」是两回事
        Long actorId = operatorId == null ? AuditHelper.SYSTEM : operatorId;
        String source = operatorId == null ? AuditHelper.SOURCE_TASK : AuditHelper.source();

        if (approve) {
            // 终态单不该再有可同意的申请（申请与拒单并发时会留下这种脏数据）：
            // 驳回分支不能加这条校验，否则那种单的申请永远清不掉，卡在待处理列表里
            OrderTransition.CANCEL_APPROVED.require(order.getStatus(), order.getDeliveryType());
            int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                    .set(Order::getStatus, OrderTransition.CANCEL_APPROVED.target())
                    .set(Order::getCancelRequested, false)
                    // 少了 JSON_TYPE_HANDLER，CancelRequest 会被 MySQL 驱动当 Serializable 序列化而报错
                    .set(Order::getCancelRequest, handled, Order.JSON_TYPE_HANDLER)
                    .set(Order::getCancelRequestedAt, null)
                    .eq(Order::getId, orderId)
                    .in(Order::getStatus, OrderTransition.CANCEL_APPROVED.fromStatuses())
                    .eq(Order::getCancelRequested, true));
            if (affected == 0) {
                throw BizException.conflict("申请状态已变化，请刷新后重试");
            }
            // 同意取消与超时自动同意共用一个动作码，靠来源（admin / task）区分：
            // 同一件事的两种触发方式，拆两个码只会让前端文案维护两份
            statusLogService.record(orderId, OrderTransition.CANCEL_APPROVED.logAction(),
                    order.getStatus(), OrderTransition.CANCEL_APPROVED.target(),
                    trimmedRemark, actorId, source, now);
            // 同意取消 = 这单的应收没了，与拒单同一条规则（P0-1）。
            // 备注是可选的，没填就写清「谁同意的」，而不是留一行空白原因
            snapshotService.recordOrderStatusChange(order, order.getStatus(),
                    OrderTransition.CANCEL_APPROVED.target(),
                    trimmedRemark == null
                            ? (CancelRequest.AUTO_APPROVED.equals(result)
                            ? "超时未处理，系统自动同意取消" : "商家同意取消（未填备注）")
                            : trimmedRemark,
                    actorId);
            orderService.releaseStock(order);
            orderService.moveToRefundingIfPaid(orderId);
            // 同意取消（含超时自动同意）= 这单没了，券退回。与用户自撤、拒单同一个结算入口
            couponSettleService.settleOnTerminal(orderService.require(orderId));
        } else {
            int affected = orderMapper.update(null, Wrappers.<Order>lambdaUpdate()
                    .set(Order::getCancelRequested, false)
                    // 同上：写 JSON 列的 wrapper set 必须显式带 typeHandler
                    .set(Order::getCancelRequest, handled, Order.JSON_TYPE_HANDLER)
                    .set(Order::getCancelRequestedAt, null)
                    .eq(Order::getId, orderId)
                    .eq(Order::getCancelRequested, true));
            if (affected == 0) {
                throw BizException.conflict("申请状态已变化，请刷新后重试");
            }
            // 驳回不改订单状态，属事件类；不记的话时间轴上会出现「申请取消」却查不到结果
            statusLogService.record(orderId, OrderLogActions.EVENT_CANCEL_DENY,
                    null, null, trimmedRemark, actorId, source, now);
        }

        log.info("取消申请审批 orderNo={} 结果={} 操作人={} 备注={}",
                order.getOrderNo(), result, operatorId == null ? "系统" : operatorId,
                trimmedRemark == null ? "" : trimmedRemark);
        Order handledOrder = orderService.require(orderId);
        if (approve) {
            // 同意了就等于这单没了，商家要及时知道，别再排进备菜
            notifyService.cancelled(handledOrder);
            // 用户提交申请后一直在等结果：只改状态等于让他自己刷页面（v3.50）
            notifyService.cancelApproved(handledOrder);
        } else {
            // 驳回必须告诉用户：他申请完一直在等结果，不通知等于让他反复刷页面。
            // 只落站内消息，不占订阅消息额度（见 NotifyService.MESSAGE_ONLY）
            notifyService.cancelRequestRejected(handledOrder);
        }
        return orderService.toView(handledOrder);
    }

    /* ==================== 内部 ==================== */

    /** 批量补用户昵称与手机号，避免逐行查用户（N+1）。 */
    private List<AdminOrderRow> toRows(List<Order> orders) {
        if (orders.isEmpty()) {
            return List.of();
        }
        List<Long> userIds = orders.stream().map(Order::getUserId).distinct().toList();
        Map<Long, User> users = new HashMap<>();
        for (User user : userMapper.selectBatchIds(userIds)) {
            users.put(user.getId(), user);
        }
        // 打印进度同样批量取一次：逐单 count 就是 20 次查询
        Map<Long, PrintService.PrintStat> printStats =
                printService.statsOf(orders.stream().map(Order::getId).toList());
        List<AdminOrderRow> rows = new ArrayList<>(orders.size());
        for (Order order : orders) {
            User user = users.get(order.getUserId());
            AddressSnapshot snapshot = order.getAddressSnapshot();
            PrintService.PrintStat stat = printStats.get(order.getId());
            // 应打张数取订单明细的份数之和（页 = 张），不取「打过的行数」
            int totalCopies = PrintService.totalCopies(order);
            int printed = stat == null ? 0 : stat.printed();
            rows.add(new AdminOrderRow(orderService.toView(order),
                    user == null ? null : user.getNickName(),
                    // 账号手机号只是「这单是谁订的」的辅助信息，订单列表按对外口径给前 3 后 2
                    user == null ? null : MaskUtil.phoneShort(user.getPhone()),
                    // 本单联系电话：取原始快照再掩码，不能用 toView 里已掩过的 address（会二次打码）
                    snapshot == null ? null : MaskUtil.phoneShort(snapshot.phone()),
                    new PrintInfo(printed, totalCopies, PrintService.stateOf(printed, totalCopies),
                            stat == null ? "" : stat.lastAt()),
                    // 列表不带打印记录（体积与查询成本都不划算），详情才填
                    List.of()));
        }
        return rows;
    }

    private static String requireReason(String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw BizException.param("拒单必须填写原因，用户端会直接展示");
        }
        if (trimmed.length() > 200) {
            throw BizException.param("拒单原因最多 200 字");
        }
        return trimmed;
    }

    /**
     * 商家端订单行：订单本体 + 下单人信息 + 本单联系电话 + 打印进度。
     *
     * 昵称在这张表里没有冗余，列表必须能看出「这是谁订的」，
     * 否则中午接单只能靠订单号猜人。
     *
     * <p>`contactPhone` 是这单下单时确认的收货电话（掩码），与「联系顾客」拨出的号码同源；
     * `userPhone` 是账号手机号，只用来认人，不用于拨号。
     *
     * <p>`print` 是标签打印进度，`printRecords` 只在详情接口里有值（列表为 `List.of()`）：
     * 列表要回答「这单打没打」，详情才需要回答「谁在什么时候用哪台机器打的」。
     */
    public record AdminOrderRow(OrderService.OrderView order, String userNickName, String userPhone,
                                String contactPhone, PrintInfo print,
                                List<PrintService.PrintRecordRow> printRecords) {
    }

    /**
     * 退款台账的一行（P0-3）。
     *
     * @param totalAmount    订单合计（券后应付）：应退的口径
     * @param discountAmount 优惠金额（分），未用券为 0；与原价并列，解释「为什么合计比菜单价少」
     * @param originalAmount 原价（分）= 商品 + 规格 + 配送，只供展示，不参与任何账务计算
     * @param couponName     本单用的券名；未用券或券模板已删时为 null，前端整块不渲染
     * @param refundAmount      实退金额；待退的单为 null（还没退）
     * @param diff              应退 − 实退，已退的单才有值
     * @param pendingDays       挂了几天，从进入待退款算起；已退的单为 0
     * @param diffUnexplained   少退了钱且没写备注：这是月底最容易被追问的一行，页面标黄
     */
    public record RefundRow(Long orderId, String orderNo, String contactName, String serveDate,
                            int totalAmount, int discountAmount, int originalAmount, String couponName,
                            Integer refundAmount, int diff,
                            String refundMethod, String refundMethodLabel,
                            String refundReason, String refundReasonLabel,
                            String refundRemark, String payStatus, String payStatusLabel,
                            LocalDateTime refundingAt, long pendingDays,
                            LocalDateTime refundedAt, Long refundOperator, String operatorName,
                            boolean diffUnexplained,
                            /** 超过阈值还没退：由后端按配置判定，前端只认这个标志，不重复算 */
                            boolean overdue) {
    }

    /** 退款台账导出行 */
    @com.alibaba.excel.annotation.write.style.ColumnWidth(18)
    public static class RefundExcelRow {

        @com.alibaba.excel.annotation.ExcelProperty("订单号")
        private String orderNo;
        @com.alibaba.excel.annotation.ExcelProperty("供餐日")
        private String serveDate;
        @com.alibaba.excel.annotation.ExcelProperty("顾客")
        private String contactName;
        @com.alibaba.excel.annotation.ExcelProperty("订单金额")
        private String totalAmount;
        @com.alibaba.excel.annotation.ExcelProperty("优惠券")
        private String coupon;
        @com.alibaba.excel.annotation.ExcelProperty("原价")
        private String originalAmount;
        @com.alibaba.excel.annotation.ExcelProperty("实退金额")
        private String refundAmount;
        @com.alibaba.excel.annotation.ExcelProperty("差额")
        private String diff;
        @com.alibaba.excel.annotation.ExcelProperty("退款原因")
        private String refundReason;
        @com.alibaba.excel.annotation.ExcelProperty("退款方式")
        private String refundMethod;
        @com.alibaba.excel.annotation.ExcelProperty("备注")
        @com.alibaba.excel.annotation.write.style.ColumnWidth(32)
        private String refundRemark;
        @com.alibaba.excel.annotation.ExcelProperty("状态")
        private String payStatus;
        @com.alibaba.excel.annotation.ExcelProperty("挂了多久")
        private String pending;
        @com.alibaba.excel.annotation.ExcelProperty("退款日期")
        private String refundedDate;
        @com.alibaba.excel.annotation.ExcelProperty("操作人")
        private String operatorName;

        public RefundExcelRow() {
        }

        public RefundExcelRow(String orderNo, String serveDate, String contactName,
                              String totalAmount, String coupon, String originalAmount,
                              String refundAmount, String diff,
                              String refundReason, String refundMethod, String refundRemark,
                              String payStatus, String pending, String refundedDate,
                              String operatorName) {
            this.orderNo = orderNo;
            this.serveDate = serveDate;
            this.contactName = contactName;
            this.totalAmount = totalAmount;
            this.coupon = coupon;
            this.originalAmount = originalAmount;
            this.refundAmount = refundAmount;
            this.diff = diff;
            this.refundReason = refundReason;
            this.refundMethod = refundMethod;
            this.refundRemark = refundRemark;
            this.payStatus = payStatus;
            this.pending = pending;
            this.refundedDate = refundedDate;
            this.operatorName = operatorName;
        }

        public String getOrderNo() {
            return orderNo;
        }

        public String getServeDate() {
            return serveDate;
        }

        public String getContactName() {
            return contactName;
        }

        public String getTotalAmount() {
            return totalAmount;
        }

        public String getRefundAmount() {
            return refundAmount;
        }

        public String getCoupon() {
            return coupon;
        }

        public String getOriginalAmount() {
            return originalAmount;
        }

        public String getDiff() {
            return diff;
        }

        public String getRefundReason() {
            return refundReason;
        }

        public String getRefundMethod() {
            return refundMethod;
        }

        public String getRefundRemark() {
            return refundRemark;
        }

        public String getPayStatus() {
            return payStatus;
        }

        public String getPending() {
            return pending;
        }

        public String getRefundedDate() {
            return refundedDate;
        }

        public String getOperatorName() {
            return operatorName;
        }
    }

    /**
     * 打印进度。
     *
     * <p>口径都是**张**（一张纸 = 一张标签），不是「次」也不是「页」：
     * A×2 只出了一张时 `printedPages=1 / totalPages=2`，角标显示「部分 1/2」。
     * 按页去重会把它错标成「已打」，商家以为齐了 —— 少一张就是少一份饭。
     *
     * @param printState none 未打 / partial 部分 / done 打完
     * @param lastPrintedAt 最近一次成功打印时间，形如 `11-24 18:30`；没打过为空串
     */
    public record PrintInfo(int printedPages, int totalPages, String printState, String lastPrintedAt) {
    }

    /** @param skipped 形如「单号：原因」，直接展示给商家，不必再翻译一遍 */
    public record RejectResult(List<String> rejected, List<String> skipped) {
    }

    /**
     * @param orderNo  订单号
     * @param name     盒饭名称（下单时的快照名）
     * @param shortQty 超出限量的份数，至少 1
     */
    public record OversellItem(String orderNo, String name, int shortQty) {
    }

    /**
     * 批量接单结果。
     *
     * @param accepted 成功的订单号
     * @param skipped  跳过的原因（某一单状态不对不该拖垮整批）
     * @param warnings 已不再产出（v3.86 起释放单改为重新占份 + 超卖确认），保留字段兼容旧前端
     * @param oversell 非空 = 提交前校验发现超卖、**一单都没接**；前端据此弹二次确认，
     *                 确认后带 {@code confirmOversell=true} 重提交。逐行「订单号 + 盒饭 + 差几份」
     */
    public record AcceptResult(List<String> accepted, List<String> skipped, List<String> warnings,
                               List<OversellItem> oversell) {
    }
}
