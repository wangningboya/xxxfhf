package com.xxxfhf.meal.finance.service;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.annotation.ExcelProperty;
import com.alibaba.excel.annotation.write.style.ColumnWidth;
import com.alibaba.excel.write.metadata.WriteSheet;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayMethod;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对账视图（F-4.16）。
 *
 * 线下转账与现金都没有支付流水，**系统里这几个数就是唯一的账**，所以口径必须写死在这里：
 *
 * 应收 = 未取消且未拒单的订单金额合计
 * 已确认收款 = 收款状态 paid
 * 未收款 = 收款状态 unpaid（用户没点付款）
 * 用户声称已付款 = 收款状态 claimed（用户说付了，商家还没核）
 * 待退款 = 收款状态 refunding（已收的钱挂着要退）
 * 已退款 = 收款状态 refunded，金额取**实际退款额**（refund_amount，为空回退订单合计）
 *
 * 为什么要单独列「待退款」：不列出来，应收 ≠ 已收 + 未收 + 已退，
 * 商家月底对账会永远差一笔钱且找不到去向。
 */
@Service
public class FinanceService {

    private final OrderMapper orderMapper;
    private final ServeDateClock clock;

    public FinanceService(OrderMapper orderMapper, ServeDateClock clock) {
        this.orderMapper = orderMapper;
        this.clock = clock;
    }

    public FinanceSummary summary(LocalDate serveDate) {
        LocalDate date = serveDate == null ? clock.tomorrow() : serveDate;
        List<Order> orders = ordersOf(date);

        Accumulator receivable = new Accumulator();
        Accumulator paid = new Accumulator();
        Accumulator unpaid = new Accumulator();
        Accumulator claimed = new Accumulator();
        Accumulator refunding = new Accumulator();
        Accumulator refunded = new Accumulator();

        for (Order order : orders) {
            int amount = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
            boolean valid = !OrderStatus.CANCELLED.equals(order.getStatus())
                    && !OrderStatus.REJECTED.equals(order.getStatus());
            if (valid) {
                receivable.add(amount);
            }
            switch (order.getPayStatus() == null ? "" : order.getPayStatus()) {
                // 已取消 / 已拒单的「未收款」不计入未收：那笔钱本来就不该收，算进去等于虚增欠款
                case PayStatus.UNPAID -> {
                    if (valid) {
                        unpaid.add(amount);
                    }
                }
                case PayStatus.CLAIMED -> {
                    if (valid) {
                        claimed.add(amount);
                    }
                }
                case PayStatus.PAID -> {
                    if (valid) {
                        paid.add(amount);
                    }
                }
                // 退款相关不分有效单：钱确实动过，取消单也要留痕
                case PayStatus.REFUNDING -> refunding.add(amount);
                // 已退款按**实际退的钱**累加，不是订单合计：线下退款天然会有部分退
                // （少送一份、扣掉已发生的配送费），按合计算出来的「已退款」是虚的。
                // refund_amount 为空的是 v3.49 之前的历史单，回退订单合计
                case PayStatus.REFUNDED -> refunded.add(refundedAmount(order));
                default -> {
                }
            }
        }

        return new FinanceSummary(date, receivable.toBucket(), paid.toBucket(), unpaid.toBucket(),
                claimed.toBucket(), refunding.toBucket(), refunded.toBucket(), orders.size(),
                check(orders, receivable, paid, unpaid, claimed, refunding, refunded),
                byMethod(orders));
    }

    /**
     * 按收款方式拆一遍：每个渠道「收到多少、退出多少、净多少」。
     *
     * <p><b>为什么必须在这里算而不是前端拼</b>：渠道净额与六桶必须同源。两处各算一次，
     * 迟早出现「总账对得上、分渠道差 60」这种没法解释的局面。
     *
     * <p>两条口径容易被问：
     * <ul>
     *   <li><b>只算钱真的进过口袋的单</b>（paid / refunding / refunded）。未付款与
     *       「用户声称已付款」都不算 —— 没到手的钱不能进渠道账。</li>
     *   <li><b>退款按 refund_method 归集，不按原收款方式</b>。微信收的钱退的现金，
     *       减少的是现金，不是微信。这正是「退到哪个口袋」必须单独记的原因。</li>
     * </ul>
     *
     * <p>历史单没有 {@code pay_method} / {@code refund_method}，归到「未记录」一行，
     * <b>不并入任何真实渠道</b>：宁可让这一行难看，也不要让微信的数字虚高。
     */
    private List<MethodSummary> byMethod(List<Order> orders) {
        Map<String, int[]> received = new LinkedHashMap<>();
        Map<String, int[]> refunded = new LinkedHashMap<>();
        for (Order order : orders) {
            String pay = order.getPayStatus() == null ? "" : order.getPayStatus();
            int amount = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
            if (PayStatus.PAID.equals(pay) || PayStatus.REFUNDING.equals(pay)
                    || PayStatus.REFUNDED.equals(pay)) {
                accumulate(received, blankToEmpty(order.getPayMethod()), amount);
            }
            if (PayStatus.REFUNDED.equals(pay)) {
                int back = refundedAmount(order);
                if (back > 0) {
                    accumulate(refunded, blankToEmpty(order.getRefundMethod()), back);
                }
            }
        }
        List<String> methods = new ArrayList<>(received.keySet());
        for (String method : refunded.keySet()) {
            if (!methods.contains(method)) {
                methods.add(method);
            }
        }
        // 「未记录」永远排最后：它是历史数据的残留，不该夹在微信和支付宝中间
        methods.remove("");
        methods.add("");

        List<MethodSummary> rows = new ArrayList<>();
        for (String method : methods) {
            int[] in = received.getOrDefault(method, new int[2]);
            int[] out = refunded.getOrDefault(method, new int[2]);
            rows.add(new MethodSummary(method,
                    method.isEmpty() ? "未记录" : PayMethod.label(method),
                    in[0], in[1], out[0], out[1]));
        }
        return rows;
    }

    private static void accumulate(Map<String, int[]> target, String key, int amount) {
        int[] cell = target.computeIfAbsent(key, k -> new int[2]);
        cell[0] += amount;
        cell[1] += 1;
    }

    private static String blankToEmpty(String value) {
        return value == null || value.isBlank() ? "" : value;
    }

    /**
     * 供日结快照写明细用。
     *
     * <p>不另写查询：快照的汇总与明细必须来自同一份订单集合，
     * 否则「快照说 20 单、明细只有 19 行」这种账永远查不清。
     */
    public List<Order> ordersOfDate(LocalDate serveDate) {
        return ordersOf(serveDate);
    }

    /**
     * 勾稽校验（v3.50 / 4.16）：六个桶各自看都对、合起来不平，是最难查的一类账。
     *
     * <p>恒等式：**净应收 − 净已收 − 未收 − 声称已付 = 0**。
     * <ul>
     *   <li>净应收 = 有效订单合计 − 有效单已退的钱</li>
     *   <li>净已收 = 已确认收款 + 待退款 + （已退款单的 合计 − 退款额）</li>
     * </ul>
     *
     * <p>差额不为 0 时，把「贡献了差额」的订单列出来：绝大多数是「单子关了、收款状态没跟着改」，
     * 一眼就能认出是哪几单。不加第七个桶 —— 多一个数只是多一处要维护的口径，
     * 而这里要的是一个能自证的等式。
     */
    private FinanceCheck check(List<Order> orders,
                               Accumulator receivable, Accumulator paid, Accumulator unpaid,
                               Accumulator claimed, Accumulator refunding, Accumulator refunded) {
        int netReceivable = receivable.amount - refundedOnValid(orders);
        int netReceived = paid.amount + refunding.amount + refundedKept(orders);
        int difference = netReceivable - netReceived - unpaid.amount - claimed.amount;

        List<CheckRow> rows = new ArrayList<>();
        if (difference != 0) {
            for (Order order : orders) {
                int amount = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
                boolean valid = !OrderStatus.CANCELLED.equals(order.getStatus())
                        && !OrderStatus.REJECTED.equals(order.getStatus());
                String pay = order.getPayStatus() == null ? "" : order.getPayStatus();
                int rowReceivable = valid ? amount : 0;
                if (valid && PayStatus.REFUNDED.equals(pay)) {
                    rowReceivable -= refundedAmount(order);
                }
                int rowReceived = switch (pay) {
                    case PayStatus.PAID -> valid ? amount : 0;
                    case PayStatus.REFUNDING -> amount;
                    case PayStatus.REFUNDED -> amount - refundedAmount(order);
                    default -> 0;
                };
                int rowOutstanding = valid && (PayStatus.UNPAID.equals(pay) || PayStatus.CLAIMED.equals(pay))
                        ? amount : 0;
                int contribution = rowReceivable - rowReceived - rowOutstanding;
                if (contribution != 0) {
                    rows.add(new CheckRow(order.getOrderNo(), OrderStatus.label(order.getStatus()),
                            PayStatus.label(pay), rowReceivable, rowReceived, contribution));
                }
            }
        }
        return new FinanceCheck(netReceivable, netReceived, difference, rows);
    }

    /** 有效单里已经退掉的钱：这部分不该再算应收 */
    private int refundedOnValid(List<Order> orders) {
        int total = 0;
        for (Order order : orders) {
            boolean valid = !OrderStatus.CANCELLED.equals(order.getStatus())
                    && !OrderStatus.REJECTED.equals(order.getStatus());
            if (valid && PayStatus.REFUNDED.equals(order.getPayStatus())) {
                total += refundedAmount(order);
            }
        }
        return total;
    }

    /** 已退款单里实际留下的钱（部分退款时不为 0），这部分仍算「已收」 */
    private int refundedKept(List<Order> orders) {
        int total = 0;
        for (Order order : orders) {
            if (!PayStatus.REFUNDED.equals(order.getPayStatus())) {
                continue;
            }
            int amount = order.getTotalAmount() == null ? 0 : order.getTotalAmount();
            total += amount - refundedAmount(order);
        }
        return total;
    }

    /**
     * 下钻：某个数字对应的订单清单。
     *
     * @param bucket receivable / paid / unpaid / claimed / refunding / refunded
     */
    public List<FinanceRow> detail(LocalDate serveDate, String bucket) {
        LocalDate date = serveDate == null ? clock.tomorrow() : serveDate;
        String key = bucket == null ? "" : bucket.trim();
        List<FinanceRow> rows = new ArrayList<>();
        for (Order order : ordersOf(date)) {
            if (!matches(order, key)) {
                continue;
            }
            rows.add(new FinanceRow(order.getOrderNo(),
                    order.getAddressSnapshot() == null ? null : order.getAddressSnapshot().contactName(),
                    order.getDeliveryType(),
                    OrderStatus.label(order.getStatus()),
                    PayStatus.label(order.getPayStatus()),
                    order.getTotalAmount() == null ? 0 : order.getTotalAmount(),
                    // 非已退款的单这里是 0，前端只在已退款行上展示
                    PayStatus.REFUNDED.equals(order.getPayStatus()) ? refundedAmount(order) : 0,
                    order.getRefundRemark(),
                    itemsSummary(order)));
        }
        return rows;
    }

    /** 导出一个文件两个 Sheet：对账汇总、订单明细。 */
    public byte[] export(LocalDate serveDate) {
        return export(serveDate, null);
    }

    /**
     * 导出对账 Excel。
     *
     * @param snapshot 该日已结账时传快照：汇总表会**多出一列「结账值」**，
     *                 与当前值并排。不传（未结账）则该列留空。
     *                 <p>为什么不给已结账日单独出两份文件：会计要的是「当时报了多少、
     *                 现在变成多少、差在哪」，两个文件放在一起时，人只会看第一份。
     */
    public byte[] export(LocalDate serveDate, FinanceDailySnapshot snapshot) {
        LocalDate date = serveDate == null ? clock.tomorrow() : serveDate;
        FinanceSummary summary = summary(date);
        boolean closed = snapshot != null && date.equals(snapshot.getServeDate());

        List<SummaryExcelRow> summaryRows = List.of(
                new SummaryExcelRow("应收（全部有效订单）", summary.receivable().amount(),
                        summary.receivable().count(), closed ? snapshot.getReceivableAmount() : null),
                new SummaryExcelRow("已确认收款", summary.paid().amount(), summary.paid().count(),
                        closed ? snapshot.getPaidAmount() : null),
                new SummaryExcelRow("未收款（用户未点付款）", summary.unpaid().amount(),
                        summary.unpaid().count(), closed ? snapshot.getUnpaidAmount() : null),
                new SummaryExcelRow("用户声称已付款（待核对）", summary.claimed().amount(),
                        summary.claimed().count(), closed ? snapshot.getClaimedAmount() : null),
                new SummaryExcelRow("待退款", summary.refunding().amount(), summary.refunding().count(),
                        closed ? snapshot.getRefundingAmount() : null),
                new SummaryExcelRow("已退款", summary.refunded().amount(), summary.refunded().count(),
                        closed ? snapshot.getRefundedAmount() : null));
        // 勾稽校验跟着表一起走：只看六个数字的表格，等于把「自证账平」这件事留给人工
        summaryRows = new ArrayList<>(summaryRows);
        summaryRows.add(new SummaryExcelRow("净应收（应收 − 已退）",
                summary.check().netReceivable(), 0,
                closed ? snapshot.getCheckNetReceivable() : null));
        summaryRows.add(new SummaryExcelRow("净已收（已收 + 待退 + 部分退留款）",
                summary.check().netReceived(), 0,
                closed ? snapshot.getCheckNetReceived() : null));
        summaryRows.add(new SummaryExcelRow("差额（净应收 − 净已收 − 未收 − 声称，应为 0）",
                summary.check().difference(), 0,
                closed ? snapshot.getCheckDifference() : null));
        if (closed) {
            summaryRows.add(new SummaryExcelRow("变动额（净已收 当前 − 结账）",
                    summary.check().netReceived() - snapshot.getCheckNetReceived(), 0, null));
        }

        List<DetailExcelRow> detailRows = new ArrayList<>();
        for (Order order : ordersOf(date)) {
            detailRows.add(new DetailExcelRow(order.getOrderNo(),
                    order.getAddressSnapshot() == null ? null : order.getAddressSnapshot().contactName(),
                    "pickup".equals(order.getDeliveryType()) ? "自取" : "配送",
                    OrderStatus.label(order.getStatus()),
                    PayStatus.label(order.getPayStatus()),
                    yuan(order.getTotalAmount()),
                    PayStatus.REFUNDED.equals(order.getPayStatus())
                            ? yuan(refundedAmount(order)) : "",
                    order.getRefundRemark() == null ? "" : order.getRefundRemark(),
                    itemsSummary(order)));
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ExcelWriter writer = EasyExcel.write(out).build()) {
            writer.write(summaryRows, EasyExcel.writerSheet(0, "对账汇总")
                    .head(SummaryExcelRow.class).build());
            writer.write(detailRows, EasyExcel.writerSheet(1, closed ? "订单明细（当前）" : "订单明细")
                    .head(DetailExcelRow.class).build());
        }
        return out.toByteArray();
    }

    /* ==================== 内部 ==================== */

    private List<Order> ordersOf(LocalDate serveDate) {
        return orderMapper.selectList(Wrappers.<Order>lambdaQuery()
                .eq(Order::getServeDate, serveDate)
                .orderByAsc(Order::getOrderNo));
    }

    private static boolean matches(Order order, String bucket) {
        boolean valid = !OrderStatus.CANCELLED.equals(order.getStatus())
                && !OrderStatus.REJECTED.equals(order.getStatus());
        return switch (bucket) {
            case "receivable" -> valid;
            case "paid" -> valid && PayStatus.PAID.equals(order.getPayStatus());
            case "unpaid" -> valid && PayStatus.UNPAID.equals(order.getPayStatus());
            case "claimed" -> valid && PayStatus.CLAIMED.equals(order.getPayStatus());
            case "refunding" -> PayStatus.REFUNDING.equals(order.getPayStatus());
            case "refunded" -> PayStatus.REFUNDED.equals(order.getPayStatus());
            default -> throw com.xxxfhf.meal.common.BizException.param(
                    "bucket 只能是 receivable / paid / unpaid / claimed / refunding / refunded");
        };
    }

    /** 实际退款额（分）：优先 refund_amount，为空回退订单合计（兼容 v3.49 之前的历史单） */
    private static int refundedAmount(Order order) {
        if (order.getRefundAmount() != null) {
            return order.getRefundAmount();
        }
        return order.getTotalAmount() == null ? 0 : order.getTotalAmount();
    }

    private static String itemsSummary(Order order) {
        if (order.getItems() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (OrderItem item : order.getItems()) {
            if (!sb.isEmpty()) {
                sb.append("、");
            }
            sb.append(item.name()).append(" ×").append(item.qtyOrZero());
        }
        return sb.toString();
    }

    /** 分转元，仅用于导出展示。计算一律在分上做。 */
    private static String yuan(Integer cent) {
        int value = cent == null ? 0 : cent;
        return String.format("%d.%02d", value / 100, value % 100);
    }

    private static final class Accumulator {
        private int amount;
        private int count;

        private void add(int value) {
            amount += value;
            count++;
        }

        private Bucket toBucket() {
            return new Bucket(amount, count);
        }
    }

    /* ==================== 视图 ==================== */

    public record Bucket(int amount, int count) {
    }

    public record FinanceSummary(LocalDate serveDate, Bucket receivable, Bucket paid, Bucket unpaid,
                                 Bucket claimed, Bucket refunding, Bucket refunded, int orderCount,
                                 FinanceCheck check,
                                 /** 按收款方式拆的口袋账（P0-2）；历史单无方式的归「未记录」 */
                                 List<MethodSummary> byMethod) {
    }

    /**
     * 单个收款方式的收付净额。
     *
     * @param method           存值，空串表示历史单未记录方式
     * @param label            显示名，空串时为「未记录」
     * @param receivedAmount   该渠道收到的钱（分）
     * @param receivedCount    该渠道收款的单数
     * @param refundedAmount   从该渠道退出去的钱（分）
     * @param refundedCount    该渠道退款的笔数
     * @param netAmount        净额 = 收到 − 退出
     */
    public record MethodSummary(String method, String label, int receivedAmount, int receivedCount,
                                int refundedAmount, int refundedCount, int netAmount) {

        public MethodSummary(String method, String label, int receivedAmount, int receivedCount,
                             int refundedAmount, int refundedCount) {
            this(method, label, receivedAmount, receivedCount, refundedAmount, refundedCount,
                    receivedAmount - refundedAmount);
        }
    }

    /**
     * 勾稽校验结果。
     *
     * @param netReceivable 净应收（有效订单合计 − 有效单已退）
     * @param netReceived   净已收（已确认收款 + 待退款 + 已退款单里留下的钱）
     * @param difference    差额，应恒为 0；不为 0 时 {@code rows} 列出贡献差额的订单
     * @param rows          贡献差额的订单，按订单号升序
     */
    public record FinanceCheck(int netReceivable, int netReceived, int difference,
                               List<CheckRow> rows) {
    }

    /** @param contribution 该单对差额的贡献（分）：正数=应收多算，负数=已收多算 */
    public record CheckRow(String orderNo, String statusLabel, String payStatusLabel,
                           int receivable, int received, int contribution) {
    }

    public record FinanceRow(String orderNo, String contactName, String deliveryType,
                             String statusLabel, String payStatusLabel, int totalAmount,
                             /** 实际退款额（分）：只有「已退款」的行有值，其余为 0 */
                             int refundAmount, String refundRemark,
                             String items) {
    }

    /* ==================== Excel 行 ==================== */

    @ColumnWidth(28)
    public static class SummaryExcelRow {

        @ExcelProperty("项目")
        private String name;
        @ExcelProperty("金额（元）")
        private String amount;
        @ExcelProperty("订单数")
        private int count;
        /**
         * 结账时的金额（元）。只有已结账的供餐日才有值，未结账留空。
         *
         * <p>必须和当前值并排在同一张表里：只导出一套数，会计拿到的就可能与
         * 商家当时报上去的不一致，而对不上的时候没人说得清是哪边变了。
         */
        @ExcelProperty("结账值（元，未结账为空）")
        private String snapshotAmount;

        public SummaryExcelRow() {
        }

        public SummaryExcelRow(String name, int amountCent, int count) {
            this.name = name;
            this.amount = yuan(amountCent);
            this.count = count;
        }

        public SummaryExcelRow(String name, int amountCent, int count, Integer snapshotCent) {
            this(name, amountCent, count);
            this.snapshotAmount = snapshotCent == null ? "" : yuan(snapshotCent);
        }

        public String getName() {
            return name;
        }

        public String getAmount() {
            return amount;
        }

        public int getCount() {
            return count;
        }

        public String getSnapshotAmount() {
            return snapshotAmount;
        }
    }

    @ColumnWidth(18)
    public static class DetailExcelRow {

        @ExcelProperty("订单号")
        private String orderNo;
        @ExcelProperty("收货人")
        private String contactName;
        @ExcelProperty("取餐方式")
        private String deliveryType;
        @ExcelProperty("订单状态")
        private String statusLabel;
        @ExcelProperty("收款状态")
        private String payStatusLabel;
        @ExcelProperty("金额（元）")
        private String amount;
        @ExcelProperty("退款金额（元）")
        private String refundAmount;
        @ExcelProperty("退款备注")
        @ColumnWidth(28)
        private String refundRemark;
        @ExcelProperty("盒饭明细")
        @ColumnWidth(36)
        private String items;

        public DetailExcelRow() {
        }

        public DetailExcelRow(String orderNo, String contactName, String deliveryType,
                              String statusLabel, String payStatusLabel, String amount,
                              String refundAmount, String refundRemark, String items) {
            this.orderNo = orderNo;
            this.contactName = contactName;
            this.deliveryType = deliveryType;
            this.statusLabel = statusLabel;
            this.payStatusLabel = payStatusLabel;
            this.amount = amount;
            this.refundAmount = refundAmount;
            this.refundRemark = refundRemark;
            this.items = items;
        }

        public String getOrderNo() {
            return orderNo;
        }

        public String getRefundAmount() {
            return refundAmount;
        }

        public String getRefundRemark() {
            return refundRemark;
        }

        public String getContactName() {
            return contactName;
        }

        public String getDeliveryType() {
            return deliveryType;
        }

        public String getStatusLabel() {
            return statusLabel;
        }

        public String getPayStatusLabel() {
            return payStatusLabel;
        }

        public String getAmount() {
            return amount;
        }

        public String getItems() {
            return items;
        }
    }
}
