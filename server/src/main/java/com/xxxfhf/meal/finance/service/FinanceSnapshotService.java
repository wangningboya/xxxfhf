package com.xxxfhf.meal.finance.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.finance.domain.FinanceSnapshotAdjust;
import com.xxxfhf.meal.finance.domain.FinanceSnapshotOrder;
import com.xxxfhf.meal.finance.mapper.FinanceDailySnapshotMapper;
import com.xxxfhf.meal.finance.mapper.FinanceSnapshotAdjustMapper;
import com.xxxfhf.meal.finance.mapper.FinanceSnapshotOrderMapper;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RefundReason;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 日结快照与差异留痕（P0-1）。
 *
 * <p><b>一条铁律</b>：快照的数字**只能**从 {@link FinanceService#summary} 取，禁止另写聚合 SQL。
 * 两套算法迟早会分叉，届时就变成「结账那天的数」和「现在看到的数」打架，
 * 而这种架是查不清的 —— 两边都"算对了"。
 *
 * <p><b>版本语义</b>：{@code (serve_date, version)} 唯一，重结递增，旧版不覆盖。
 * 「以前我认为这天收了多少」本身就是需要留证的事实：月底跟会计解释
 * 「11-30 我改成 1,120 是因为漏记 2 单现金」时，1,060 那一版必须在。
 *
 * <p><b>差异两档</b>：见 {@link FinanceSnapshotAdjust}。补收不打扰，改账必填原因。
 * 判断标准是「这个动作会不会让已经说过的结论失效」，不是「金额变没变」。
 */
@Service
public class FinanceSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(FinanceSnapshotService.class);

    /** 手动结账最多能结到哪天：今天还在收钱，不给结 */
    public static final String TRIGGER_MANUAL = "manual";
    /** 兜底任务自动结 */
    public static final String TRIGGER_AUTO = "auto";
    /** 重新结账（已有版本再结一次） */
    public static final String TRIGGER_REOPEN = "reopen";

    private final FinanceService financeService;
    private final FinanceDailySnapshotMapper snapshotMapper;
    private final FinanceSnapshotOrderMapper snapshotOrderMapper;
    private final FinanceSnapshotAdjustMapper adjustMapper;
    private final ServeDateClock clock;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;

    public FinanceSnapshotService(FinanceService financeService,
                                  FinanceDailySnapshotMapper snapshotMapper,
                                  FinanceSnapshotOrderMapper snapshotOrderMapper,
                                  FinanceSnapshotAdjustMapper adjustMapper,
                                  ServeDateClock clock,
                                  ObjectMapper objectMapper,
                                  JdbcTemplate jdbcTemplate) {
        this.financeService = financeService;
        this.snapshotMapper = snapshotMapper;
        this.snapshotOrderMapper = snapshotOrderMapper;
        this.adjustMapper = adjustMapper;
        this.clock = clock;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
    }

    /* ==================== 结账 ==================== */

    /**
     * 生成一个新版本快照。
     *
     * <p>不做「是否已结账」的拦截 —— 已结账就再生成一版，语义由调用方决定
     * （首次结账传 manual，重结传 reopen 并要求填原因）。
     *
     * @param serveDate   供餐日
     * @param triggerType manual / auto / reopen
     * @param operatorId  操作人；兜底任务传 0
     * @param reason      重结原因，首次结账传 null
     */
    @Transactional
    public FinanceDailySnapshot close(LocalDate serveDate, String triggerType,
                                      Long operatorId, String reason) {
        if (serveDate == null) {
            throw BizException.param("供餐日不能为空");
        }
        FinanceDailySnapshot latest = latestOf(serveDate);
        int nextVersion = latest == null ? 1 : latest.getVersion() + 1;
        FinanceService.FinanceSummary summary = financeService.summary(serveDate);

        FinanceDailySnapshot snapshot = new FinanceDailySnapshot();
        snapshot.setServeDate(serveDate);
        snapshot.setVersion(nextVersion);
        snapshot.setReceivableAmount(summary.receivable().amount());
        snapshot.setReceivableCount(summary.receivable().count());
        snapshot.setPaidAmount(summary.paid().amount());
        snapshot.setPaidCount(summary.paid().count());
        snapshot.setUnpaidAmount(summary.unpaid().amount());
        snapshot.setUnpaidCount(summary.unpaid().count());
        snapshot.setClaimedAmount(summary.claimed().amount());
        snapshot.setClaimedCount(summary.claimed().count());
        snapshot.setRefundingAmount(summary.refunding().amount());
        snapshot.setRefundingCount(summary.refunding().count());
        snapshot.setRefundedAmount(summary.refunded().amount());
        snapshot.setRefundedCount(summary.refunded().count());
        snapshot.setOrderCount(summary.orderCount());
        snapshot.setCheckNetReceivable(summary.check().netReceivable());
        snapshot.setCheckNetReceived(summary.check().netReceived());
        snapshot.setCheckDifference(summary.check().difference());
        snapshot.setNoOrder(summary.orderCount() == 0);
        snapshot.setTriggerType(triggerType);
        snapshot.setOperatorId(operatorId == null ? 0L : operatorId);
        snapshot.setReason(trimToNull(reason));
        snapshot.setSummaryJson(toJson(summary));
        snapshot.setCreatedAt(LocalDateTime.now());

        try {
            snapshotMapper.insert(snapshot);
        } catch (DuplicateKeyException ex) {
            // 连点两次、手动与兜底撞车：唯一键挡住了，转换成人能看懂的话，不生成重复版本
            log.warn("供餐日 {} 结账撞车，已存在 v{}", serveDate, nextVersion);
            throw BizException.conflict("该日已结账，请刷新后查看最新版本");
        }

        writeDetail(snapshot, summary);
        log.info("日结快照生成 serveDate={} v{} trigger={} operator={} 应收={} 净已收={} 差额={}",
                serveDate, nextVersion, triggerType, operatorId,
                summary.receivable().amount(), summary.check().netReceived(),
                summary.check().difference());
        return snapshot;
    }

    /**
     * 写快照明细。
     *
     * <p>订单集合取 {@link FinanceService#ordersOfDate}，与汇总同源 ——
     * 不另写查询，否则「快照说 20 单、明细 19 行」这种账永远查不清。
     */
    private void writeDetail(FinanceDailySnapshot snapshot, FinanceService.FinanceSummary summary) {
        List<Order> orders = financeService.ordersOfDate(summary.serveDate());
        for (Order order : orders) {
            FinanceSnapshotOrder row = new FinanceSnapshotOrder();
            row.setSnapshotId(snapshot.getId());
            row.setOrderId(order.getId());
            row.setOrderNo(order.getOrderNo());
            row.setTotalAmount(order.getTotalAmount() == null ? 0 : order.getTotalAmount());
            row.setStatus(order.getStatus());
            row.setPayStatus(order.getPayStatus());
            row.setRefundAmount(PayStatus.REFUNDED.equals(order.getPayStatus())
                    ? actualRefund(order) : 0);
            row.setPayMethod(order.getPayMethod());
            row.setDiscountAmount(order.getDiscountAmount() == null ? 0 : order.getDiscountAmount());
            row.setReceivedAmount(order.getReceivedAmount());
            snapshotOrderMapper.insert(row);
        }
    }

    private static int actualRefund(Order order) {
        if (order.getRefundAmount() != null) {
            return order.getRefundAmount();
        }
        return order.getTotalAmount() == null ? 0 : order.getTotalAmount();
    }

    /* ==================== 差异留痕 ==================== */

    /**
     * 结账之后发生的金额类变化，挂到该日最新版本上。
     *
     * <p><b>未结账日零成本</b>：没有快照直接 return，不做任何写入 ——
     * 绝大多数操作发生在未结账的日子，这条路径必须轻。
     *
     * <p><b>为什么先查最新版本再写</b>：v1 期间的变化归 v1，重结成 v2 之后归 v2。
     * 这样切到某个版本时，「这版之后发生过什么」是干净的，
     * 不会出现「v2 变动额为 0 却挂着 3 条改账」。
     *
     * @param tag {@link FinanceSnapshotAdjust#TAG_SURCHARGE} 或 {@link FinanceSnapshotAdjust#TAG_CORRECT}
     */
    public void recordAdjust(Order order, String field, String beforeValue, String afterValue,
                             String tag, String reason, Long operatorId) {
        if (order == null || order.getServeDate() == null) {
            return;
        }
        if (Objects.equals(beforeValue, afterValue)) {
            return;
        }
        FinanceDailySnapshot latest = latestOf(order.getServeDate());
        if (latest == null) {
            return;
        }
        FinanceSnapshotAdjust adjust = new FinanceSnapshotAdjust();
        adjust.setSnapshotId(latest.getId());
        adjust.setServeDate(order.getServeDate());
        adjust.setOrderId(order.getId());
        adjust.setOrderNo(order.getOrderNo());
        adjust.setField(field);
        adjust.setBeforeValue(beforeValue);
        adjust.setAfterValue(afterValue);
        adjust.setTag(tag);
        adjust.setReason(trimToNull(reason));
        adjust.setOperatorId(operatorId == null ? 0L : operatorId);
        adjust.setCreatedAt(LocalDateTime.now());
        adjustMapper.insert(adjust);
        log.info("结账后差异 orderNo={} field={} {}->{} tag={} reason={}",
                order.getOrderNo(), field, beforeValue, afterValue, tag, adjust.getReason());
    }

    /**
     * 按状态变化判定档位。
     *
     * <p>三档里只有 {@code correct} 要填原因。另两档都是结账后**预期会发生的正常业务**：
     * 补收（欠的钱还了）、退款完成（该退的钱退了）。它们只让账变得更准，没有推翻任何结论，
     * 所以不打扰 —— 否则每天都弹框，第三天起就会闭眼点确定。
     *
     * <p>规则写成「除了这两个白名单，其余一律改账」：新增一类变化时最坏情况是多弹一次框，
     * 而不是被当成正常业务悄悄改历史。
     */
    public static String tagOf(String field, String beforeValue, String afterValue) {
        if (FinanceSnapshotAdjust.FIELD_PAY_STATUS.equals(field)) {
            if (PayStatus.PAID.equals(afterValue)
                    && (PayStatus.UNPAID.equals(beforeValue) || PayStatus.CLAIMED.equals(beforeValue))) {
                return FinanceSnapshotAdjust.TAG_SURCHARGE;
            }
            if (PayStatus.REFUNDED.equals(afterValue) && PayStatus.REFUNDING.equals(beforeValue)) {
                return FinanceSnapshotAdjust.TAG_REFUND;
            }
        }
        return FinanceSnapshotAdjust.TAG_CORRECT;
    }

    /**
     * 便捷入口：收款状态变化。
     *
     * <p>补收档不传 reason（系统自动标「补收」），改账档由调用方传入原因。
     */
    public void recordPayStatusChange(Order order, String beforeStatus, String afterStatus,
                                      String reason, Long operatorId) {
        String tag = tagOf(FinanceSnapshotAdjust.FIELD_PAY_STATUS, beforeStatus, afterStatus);
        recordAdjust(order, FinanceSnapshotAdjust.FIELD_PAY_STATUS, beforeStatus, afterStatus,
                tag, reason, operatorId);
    }

    /**
     * 订单状态变化（取消 / 拒单 / 系统关闭）。
     *
     * <p>**必须单独挂钩**：{@code summary()} 算应收时把已取消、已拒单剔除，
     * 而一笔未付款的单被取消时 {@code pay_status} 仍然是 unpaid、一个金额字段都没动。
     * 只盯金额字段的钩子完全捕获不到，账会无声变形。
     */
    public void recordOrderStatusChange(Order order, String beforeStatus, String afterStatus,
                                        String reason, Long operatorId) {
        recordAdjust(order, FinanceSnapshotAdjust.FIELD_STATUS, beforeStatus, afterStatus,
                FinanceSnapshotAdjust.TAG_CORRECT, reason, operatorId);
    }

    /* ==================== 查询 ==================== */

    public FinanceDailySnapshot latestOf(LocalDate serveDate) {
        return snapshotMapper.selectOne(Wrappers.<FinanceDailySnapshot>lambdaQuery()
                .eq(FinanceDailySnapshot::getServeDate, serveDate)
                .orderByDesc(FinanceDailySnapshot::getVersion)
                .last("LIMIT 1"));
    }

    /**
     * 区间内每个已结账日的**最终版本**，供经营分析取结账值。
     *
     * <p>金额与订单数直接读快照列（{@code check_net_received} / {@code order_count}）：
     * 这两列就是 {@code summary_json} 里同一份数的投影，与对账页逐位相等，
     * 却不必为每天解析一次 JSON —— 解析是这一层唯一会失败的环节，能省就省。
     *
     * <p>一日多版（重结）时取 {@code version} 最大的那版：新版才是「现在认定的账」。
     * 按升序遍历后写 Map，后写覆盖先写，不需要额外比较。
     *
     * @return serveDate → 该日最终快照；区间内未结账的日子不在 Map 里
     */
    public Map<LocalDate, FinanceDailySnapshot> latestInRange(LocalDate from, LocalDate to) {
        if (from == null || to == null || from.isAfter(to)) {
            return Map.of();
        }
        List<FinanceDailySnapshot> rows = snapshotMapper.selectList(
                Wrappers.<FinanceDailySnapshot>lambdaQuery()
                        .between(FinanceDailySnapshot::getServeDate, from, to)
                        .orderByAsc(FinanceDailySnapshot::getServeDate)
                        .orderByAsc(FinanceDailySnapshot::getVersion));
        Map<LocalDate, FinanceDailySnapshot> latest = new LinkedHashMap<>();
        for (FinanceDailySnapshot row : rows) {
            latest.put(row.getServeDate(), row);
        }
        return latest;
    }

    /** 版本列表，倒序（最新在前），供页面顶部下拉 */
    public List<VersionItem> versions(LocalDate serveDate) {
        List<FinanceDailySnapshot> rows = snapshotMapper.selectList(
                Wrappers.<FinanceDailySnapshot>lambdaQuery()
                        .eq(FinanceDailySnapshot::getServeDate, serveDate)
                        .orderByDesc(FinanceDailySnapshot::getVersion));
        List<VersionItem> items = new ArrayList<>();
        for (FinanceDailySnapshot row : rows) {
            items.add(new VersionItem(row.getId(), row.getVersion(), row.getCreatedAt(),
                    row.getTriggerType(), triggerLabel(row.getTriggerType()),
                    row.getOperatorId(), row.getReason(), row.getReceivableAmount(),
                    row.getCheckNetReceived(), Boolean.TRUE.equals(row.getNoOrder())));
        }
        return items;
    }

    /**
     * 允许结账的最晚供餐日。边界只在 {@link ServeDateClock#latestCloseable()} 算一次，
     * 前端拿 {@code daily.latestCloseable} 用，不自己比 {@code new Date()} ——
     * 客户端时区或时钟慢一天，就会出现「按钮亮着但结不了」。
     */
    public LocalDate latestCloseable() {
        return clock.latestCloseable();
    }

    /**
     * 某一天的完整视图：所选版本快照 + 实时当前值 + 变动额 + 差异清单 + 该版本明细。
     *
     * @param version 版本号，null 取最新
     */
    public DailyDetail detail(LocalDate serveDate, Integer version) {
        FinanceDailySnapshot snapshot = version == null
                ? latestOf(serveDate)
                : snapshotMapper.selectOne(Wrappers.<FinanceDailySnapshot>lambdaQuery()
                        .eq(FinanceDailySnapshot::getServeDate, serveDate)
                        .eq(FinanceDailySnapshot::getVersion, version));
        FinanceService.FinanceSummary current = financeService.summary(serveDate);
        List<VersionItem> versionItems = versions(serveDate);

        if (snapshot == null) {
            // 未结账：只有当前值，三列里的结账值与变动额不出现
            return new DailyDetail(serveDate, false, null, current, null,
                    versionItems, List.of(), List.of(), clock.latestCloseable(), List.of());
        }

        // 变动额用「净已收」：那是实际到手的钱。
        // 用应收算会失真 —— 取消一单应收减 60，但钱根本没进来过，谈不上「变动」。
        int change = current.check().netReceived() - snapshot.getCheckNetReceived();
        List<AdjustRow> adjusts = adjustRows(snapshot.getId());
        List<SnapshotRow> orders = snapshotOrders(snapshot.getId());

        // 变动是否全部来自「正常业务」（补收 / 退款完成）：是则只显示灰色小字，不作警示。
        // 这两类每天都发生，天天黄警等于没有警示。
        boolean normalOnly = !adjusts.isEmpty() && adjusts.stream()
                .allMatch(row -> !FinanceSnapshotAdjust.TAG_CORRECT.equals(row.tag()));

        return new DailyDetail(serveDate, true, snapshot, current,
                new ChangeView(change, normalOnly), versionItems, adjusts, orders,
                clock.latestCloseable(), snapshotByMethod(snapshot));
    }

    private List<AdjustRow> adjustRows(Long snapshotId) {
        List<FinanceSnapshotAdjust> rows = adjustMapper.selectList(
                Wrappers.<FinanceSnapshotAdjust>lambdaQuery()
                        .eq(FinanceSnapshotAdjust::getSnapshotId, snapshotId)
                        .orderByDesc(FinanceSnapshotAdjust::getId));
        List<AdjustRow> result = new ArrayList<>();
        for (FinanceSnapshotAdjust row : rows) {
            result.add(new AdjustRow(row.getId(), row.getOrderNo(), row.getField(),
                    fieldLabel(row.getField()), row.getBeforeValue(), row.getAfterValue(),
                    row.getTag(), tagLabel(row.getTag()), row.getReason(),
                    row.getOperatorId(), row.getCreatedAt()));
        }
        return result;
    }

    private List<SnapshotRow> snapshotOrders(Long snapshotId) {
        List<FinanceSnapshotOrder> rows = snapshotOrderMapper.selectList(
                Wrappers.<FinanceSnapshotOrder>lambdaQuery()
                        .eq(FinanceSnapshotOrder::getSnapshotId, snapshotId)
                        .orderByAsc(FinanceSnapshotOrder::getOrderNo));
        List<SnapshotRow> result = new ArrayList<>();
        for (FinanceSnapshotOrder row : rows) {
            result.add(new SnapshotRow(row.getOrderNo(), row.getTotalAmount(), row.getStatus(),
                    row.getPayStatus(), row.getRefundAmount(), row.getPayMethod(),
                    row.getDiscountAmount() == null ? 0 : row.getDiscountAmount(),
                    row.getReceivedAmount() == null ? -1 : row.getReceivedAmount()));
        }
        return result;
    }

    /**
     * 未结账的日期清单（供工作台角标与列表页）。
     *
     * <p>只列「有订单但没有快照」的日期 —— 没订单的日子不需要账，
     * 把它们也列出来只会让清单变长、让「有 8 天未结账」这个数字失真。
     *
     * <p>上限 60 天：历史很长时不该一次拉出上千个日期，
     * 更早的由兜底任务按天慢慢补，补不上的说明本来就没有订单。
     */
    public List<LocalDate> unclosedDates() {
        LocalDate yesterday = clock.today().minusDays(1);
        LocalDate from = yesterday.minusDays(59);
        String sql = "SELECT DISTINCT o.serve_date FROM `order` o "
                + "WHERE o.serve_date BETWEEN ? AND ? "
                + "AND NOT EXISTS (SELECT 1 FROM finance_daily_snapshot s "
                + "                WHERE s.serve_date = o.serve_date) "
                + "ORDER BY o.serve_date DESC";
        return jdbcTemplate.queryForList(sql, LocalDate.class, from, yesterday);
    }

    /* ==================== 小工具 ==================== */

    public static String triggerLabel(String triggerType) {
        if (TRIGGER_AUTO.equals(triggerType)) {
            return "自动兜底";
        }
        if (TRIGGER_REOPEN.equals(triggerType)) {
            return "重新结账";
        }
        return "手动结账";
    }

    public static String fieldLabel(String field) {
        return switch (field == null ? "" : field) {
            case FinanceSnapshotAdjust.FIELD_PAY_STATUS -> "收款状态";
            case FinanceSnapshotAdjust.FIELD_REFUND_AMOUNT -> "退款金额";
            case FinanceSnapshotAdjust.FIELD_PAY_METHOD -> "收款方式";
            case FinanceSnapshotAdjust.FIELD_STATUS -> "订单状态";
            case FinanceSnapshotAdjust.FIELD_DISCOUNT_AMOUNT -> "优惠金额";
            case FinanceSnapshotAdjust.FIELD_RECEIVED_AMOUNT -> "实收金额";
            default -> field == null ? "" : field;
        };
    }

    public static String tagLabel(String tag) {
        if (FinanceSnapshotAdjust.TAG_SURCHARGE.equals(tag)) {
            return "补收";
        }
        if (FinanceSnapshotAdjust.TAG_REFUND.equals(tag)) {
            return "退款";
        }
        if (FinanceSnapshotAdjust.TAG_CORRECT.equals(tag)) {
            return "改账";
        }
        return tag == null ? "" : tag;
    }

    /** 供餐日已经过去几天（用于兜底任务判断「该结了」） */
    public static long daysSince(LocalDate serveDate, LocalDate today) {
        return today.toEpochDay() - serveDate.toEpochDay();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            // 存不下 JSON 不该让结账失败：六桶的数字已经在列上，JSON 只是逃生口
            log.warn("快照 JSON 序列化失败，仅保留列上的数字", ex);
            return null;
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /* ==================== 视图 ==================== */

    /**
     * @param closed     是否已结账
     * @param snapshot   所选版本的快照；未结账为 null
     * @param current    实时当前值
     * @param change     变动信息；未结账为 null
     * @param versions   版本下拉数据
     * @param adjusts    所选版本之后发生的差异
     * @param orders     所选版本当时的订单明细（**不是当前订单表**）
     */
    /**
     * @param latestCloseable 允许结账的最晚供餐日（今天 + 配置的「结账最晚可到」天数，默认 0 = 今天）。
     *                        前端据此决定「结账」按钮亮不亮 —— 这条边界只在这里算一次，
     *                        客户端自己拿 new Date() 判断迟早会跟服务端差一天。
     */
    /**
     * @param snapshotByMethod 结账那一刻的渠道汇总（取自 {@code summary_json}）。
     *                         未结账、或旧快照没存 JSON 时为空表 —— 前端据此**不显示**
     *                         结账值，而不是显示 0：0 与「不知道」在账上是两件事。
     */
    public record DailyDetail(LocalDate serveDate, boolean closed, FinanceDailySnapshot snapshot,
                              FinanceService.FinanceSummary current, ChangeView change,
                              List<VersionItem> versions, List<AdjustRow> adjusts,
                              List<SnapshotRow> orders, LocalDate latestCloseable,
                              List<FinanceService.MethodSummary> snapshotByMethod) {
    }

    /**
     * 从快照的 {@code summary_json} 取回渠道汇总。
     *
     * <p>为什么不另存一张渠道快照表：这张表的唯一用途是「结账时微信多少」，一个月 30 行、
     * 一年 365 行，为它建表建索引不值；而 {@code summary_json} 本来就是整份
     * {@link FinanceService.FinanceSummary} 的存档，渠道数在里面。
     *
     * <p>解析失败**不抛异常**：主表六桶的数字在列上已经安全，渠道只是附加信息，
     * 为它让整个对账页打不开是本末倒置。返回空表，前端不显示结账值。
     */
    private List<FinanceService.MethodSummary> snapshotByMethod(FinanceDailySnapshot snapshot) {
        String json = snapshot == null ? null : snapshot.getSummaryJson();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            FinanceService.FinanceSummary parsed =
                    objectMapper.readValue(json, FinanceService.FinanceSummary.class);
            return parsed.byMethod() == null ? List.of() : parsed.byMethod();
        } catch (Exception ex) {
            log.warn("快照 {} v{} 的 summary_json 解析失败，渠道结账值不可用",
                    snapshot.getServeDate(), snapshot.getVersion(), ex);
            return List.of();
        }
    }

    /**
     * @param amount     变动额 = 当前净已收 − 该版本结账时的净已收（分）
     * @param normalOnly 变动是否全部来自正常业务（补收 / 退款完成）：是则只给灰色小字，不标黄
     */
    public record ChangeView(int amount, boolean normalOnly) {
    }

    public record VersionItem(Long id, int version, LocalDateTime createdAt, String triggerType,
                              String triggerLabel, Long operatorId, String reason,
                              int receivableAmount, int netReceived, boolean noOrder) {
    }

    public record AdjustRow(Long id, String orderNo, String field, String fieldLabel,
                            String beforeValue, String afterValue, String tag, String tagLabel,
                            String reason, Long operatorId, LocalDateTime createdAt) {
    }

    public record SnapshotRow(String orderNo, int totalAmount, String status, String payStatus,
                              int refundAmount, String payMethod,
                              /** 结账那一刻的优惠额（分）：解释「这单为什么 15 变 12」 */
                              int discountAmount,
                              /** 结账那一刻的实收（分），-1 表示当时没填 */
                              int receivedAmount) {

        public String statusLabel() {
            return OrderStatus.label(status);
        }

        public String payStatusLabel() {
            return PayStatus.label(payStatus);
        }
    }

    /** 退款原因中文名，给前端下拉与列表用 */
    public static List<RefundReason.Option> refundReasons() {
        return RefundReason.all();
    }
}
