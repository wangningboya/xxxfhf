package com.xxxfhf.meal.finance.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.OrderStatusLog;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 渠道汇总的口径（P0-2）。
 *
 * <p>这张表存在的意义是「能自己证明对不对」，所以每个用例最后都钉一条：
 * <b>各渠道净额之和 == 六桶的净已收</b>。这条不成立，表就该亮红，而不是让人去猜。
 *
 * <p>另外三条口径同样是「错了不会报错、只会让账悄悄变形」的类型：
 * <ul>
 *   <li>钱还在口袋里但已经许出去 → 记「其中待退」，<b>不从净额里扣</b>；</li>
 *   <li>历史单没有 pay_method → 单列「未记录」，不并进任何真实渠道；</li>
 *   <li>用户申报的方式与商家确认的不同 → 记在<b>商家确认的那个口袋</b>。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class FinanceServiceMethodTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderStatusLogMapper statusLogMapper;
    @Mock
    private ServeDateClock clock;

    private FinanceService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, OrderStatusLog.class);
    }

    @BeforeEach
    void setUp() {
        service = new FinanceService(orderMapper, statusLogMapper, clock);
        // 大多数用例没有申报记录；个别用例再覆盖
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of());
    }

    /* ==================== 造数据 ==================== */

    private static Order order(long id, String payStatus, String payMethod, int total) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo("NO-" + id);
        order.setServeDate(DAY);
        order.setStatus(OrderStatus.READY);
        order.setPayStatus(payStatus);
        order.setPayMethod(payMethod);
        order.setTotalAmount(total);
        return order;
    }

    private static OrderStatusLog claim(long orderId, String payMethod) {
        OrderStatusLog log = new OrderStatusLog();
        log.setOrderId(orderId);
        log.setAction(OrderLogActions.PAY_CLAIM);
        log.setPayMethod(payMethod);
        log.setCreatedAt(LocalDateTime.now());
        return log;
    }

    private FinanceService.FinanceSummary summarize(Order... orders) {
        List<Order> list = new ArrayList<>(List.of(orders));
        lenient().when(orderMapper.selectList(any())).thenReturn(list);
        return service.summary(DAY);
    }

    private static FinanceService.MethodSummary row(FinanceService.FinanceSummary summary, String method) {
        return summary.byMethod().stream()
                .filter(item -> method.equals(item.method()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("渠道表里没有 " + method + " 这一行"));
    }

    /**
     * 每个用例都钉一次：渠道净额之和 = 净已收 + 收付差额。
     *
     * <p>不是「= 净已收」：券上线后实收金额可能与应收不一致（用户付了原价）。
     * 渠道汇总必须用真实到账去对账单，而六桶只认应收 —— 两者差的正是「收付差额」。
     */
    private static void assertSelfProving(FinanceService.FinanceSummary summary) {
        int sum = summary.byMethod().stream().mapToInt(FinanceService.MethodSummary::netAmount).sum();
        assertEquals(summary.check().netReceived() + summary.payDelta().amount(), sum,
                "渠道净额合计与「净已收 + 收付差额」不一致，这张表就不能自证");
    }

    /* ==================== 用例 ==================== */

    @Test
    @DisplayName("按口袋拆：现金收的钱从微信退，微信净额为负，合计仍等于净已收")
    void splitsByPocket() {
        Order cash = order(1, PayStatus.PAID, "cash", 1500);
        Order refunded = order(2, PayStatus.REFUNDED, "cash", 1300);
        refunded.setRefundMethod("wechat");
        refunded.setRefundAmount(1300);

        FinanceService.FinanceSummary summary = summarize(cash, refunded);

        assertEquals(2800, row(summary, "cash").receivedAmount());
        assertEquals(2, row(summary, "cash").receivedCount());
        assertEquals(0, row(summary, "cash").refundedAmount());
        assertEquals(2800, row(summary, "cash").netAmount());

        // 退款归「退款方式」而不是原收款方式：微信这个口袋从没进过钱，却退出去 1300
        assertEquals(0, row(summary, "wechat").receivedAmount());
        assertEquals(1300, row(summary, "wechat").refundedAmount());
        assertEquals(-1300, row(summary, "wechat").netAmount());

        assertSelfProving(summary);
    }

    @Test
    @DisplayName("待退的钱算在净额里，另列「其中待退」提醒它已经许出去了")
    void pendingStaysInNet() {
        FinanceService.FinanceSummary summary =
                summarize(order(1, PayStatus.REFUNDING, "alipay", 2000));

        FinanceService.MethodSummary alipay = row(summary, "alipay");
        assertEquals(2000, alipay.receivedAmount());
        assertEquals(0, alipay.refundedAmount());
        assertEquals(2000, alipay.pendingAmount());
        assertEquals(1, alipay.pendingCount());
        // 没有真退出去之前，钱确实还在支付宝里
        assertEquals(2000, alipay.netAmount());

        assertSelfProving(summary);
    }

    @Test
    @DisplayName("没有订单的一天不摆「未记录」空行：一行 0 会让人以为数据有问题")
    void emptyDayHasNoRows() {
        FinanceService.FinanceSummary summary = summarize();

        assertTrue(summary.byMethod().isEmpty());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("未收款与「用户声称已付」不进渠道表：没到手的钱不能分口袋")
    void unpaidAndClaimedExcluded() {
        FinanceService.FinanceSummary summary = summarize(
                order(1, PayStatus.UNPAID, null, 1200),
                order(2, PayStatus.CLAIMED, "wechat", 800));

        assertTrue(summary.byMethod().isEmpty(),
                "没确认收款的钱不该出现在任何渠道行里");
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("历史单没记收款方式：单列「未记录」，不并进任何真实渠道")
    void unrecordedStaysSeparate() {
        FinanceService.FinanceSummary summary = summarize(
                order(1, PayStatus.PAID, null, 900),
                order(2, PayStatus.PAID, "cash", 600));

        assertEquals(900, row(summary, "").receivedAmount());
        assertEquals("未记录", row(summary, "").label());
        assertEquals(1, row(summary, "").receivedCount());
        assertEquals(600, row(summary, "cash").receivedAmount());

        assertSelfProving(summary);
    }

    @Test
    @DisplayName("申报≠确认：用户说微信、商家记现金 → 记在现金那行，微信不多一行")
    void claimMismatchCountedOnActualPocket() {
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of(claim(1, "wechat")));

        FinanceService.FinanceSummary summary = summarize(order(1, PayStatus.PAID, "cash", 1500));

        assertEquals(1, row(summary, "cash").mismatchCount());
        assertTrue(summary.byMethod().stream().noneMatch(item -> "wechat".equals(item.method())),
                "钱没进微信，不该因为用户嘴上说微信就多出一行");
    }

    @Test
    @DisplayName("申报与确认一致时不计差异：否则天天报一堆假警报")
    void claimMatchIgnored() {
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of(claim(1, "wechat")));

        FinanceService.FinanceSummary summary = summarize(order(1, PayStatus.PAID, "wechat", 1500));

        assertEquals(0, row(summary, "wechat").mismatchCount());
    }

    @Test
    @DisplayName("老版本用户端申报时不带方式：没有可比的，不算「不一致」")
    void blankClaimIgnored() {
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of(claim(1, null)));

        FinanceService.FinanceSummary summary = summarize(order(1, PayStatus.PAID, "cash", 1500));

        assertEquals(0, row(summary, "cash").mismatchCount());
    }

    @Test
    @DisplayName("部分退款：收到记全款、退出记实退，净额是留在手里的那部分")
    void partialRefundKeepsTheDifference() {
        Order order = order(1, PayStatus.REFUNDED, "alipay", 1500);
        order.setRefundMethod("alipay");
        order.setRefundAmount(500);

        FinanceService.FinanceSummary summary = summarize(order);

        // 收到记 15 元全款、退出只记实退的 5 元：收到列是「这笔钱当初进了多少」，
        // 不是「现在还留多少」—— 否则收到列会跟着退款一起缩水，账单永远核不上
        assertEquals(1500, row(summary, "alipay").receivedAmount());
        assertEquals(500, row(summary, "alipay").refundedAmount());
        assertEquals(1000, row(summary, "alipay").netAmount());
        assertEquals(0, row(summary, "alipay").pendingAmount());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("v3.49 之前退款的历史单没记实退金额：按整单退，净额归零")
    void legacyRefundWithoutAmountTreatedAsFullRefund() {
        Order order = order(1, PayStatus.REFUNDED, "cash", 1300);
        order.setRefundMethod("cash");
        // refundAmount 为空：v3.49 之前的单没有这个字段

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(1300, row(summary, "cash").receivedAmount());
        assertEquals(1300, row(summary, "cash").refundedAmount());
        assertEquals(0, row(summary, "cash").netAmount());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("同一渠道既有待退又有已退：各记各的，待退不抵已退")
    void pendingAndRefundedCoexistOnSamePocket() {
        Order waiting = order(1, PayStatus.REFUNDING, "wechat", 2000);
        Order done = order(2, PayStatus.REFUNDED, "wechat", 1000);
        done.setRefundMethod("wechat");
        done.setRefundAmount(1000);

        FinanceService.FinanceSummary summary = summarize(waiting, done);

        FinanceService.MethodSummary wechat = row(summary, "wechat");
        assertEquals(3000, wechat.receivedAmount());
        assertEquals(2, wechat.receivedCount());
        assertEquals(1000, wechat.refundedAmount());
        assertEquals(1, wechat.refundedCount());
        // 待退的 2000 单列，不能因为「已经有 1000 退掉了」而被冲掉
        assertEquals(2000, wechat.pendingAmount());
        assertEquals(1, wechat.pendingCount());
        assertEquals(2000, wechat.netAmount());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("退款方式丢了、收款方式还在：「未记录」也要出行，退的钱不能凭空消失")
    void unrecordedRefundStillGetsItsOwnRow() {
        Order order = order(1, PayStatus.REFUNDED, "cash", 900);
        order.setRefundAmount(900);
        // refundMethod 为空：P0-3 之前退的单没记方式

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(900, row(summary, "cash").receivedAmount());
        // 钱从「不知道哪个口袋」出去了，就得有一行承认这件事；
        // 硬猜成现金会让现金抽屉凭空少 9 元，比难看更糟
        assertEquals(900, row(summary, "").refundedAmount());
        assertEquals(1, row(summary, "").refundedCount());
        assertEquals("未记录", row(summary, "").label());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("「未记录」永远排最后：夹在微信和现金中间会让人以为它是个渠道")
    void unrecordedRowAlwaysSortsLast() {
        FinanceService.FinanceSummary summary = summarize(
                order(1, PayStatus.PAID, null, 100),
                order(2, PayStatus.PAID, "cash", 200),
                order(3, PayStatus.PAID, "alipay", 300));

        List<String> methods = summary.byMethod().stream()
                .map(FinanceService.MethodSummary::method).toList();
        assertEquals(3, methods.size());
        assertEquals("", methods.get(methods.size() - 1));
        // 真实渠道保持「订单里出现的顺序」，不额外排序：同一份数据两次打开顺序一致
        assertEquals("cash", methods.get(0));
        assertEquals("alipay", methods.get(1));
    }

    @Test
    @DisplayName("实退 0 元不产生退款笔数：否则「退出 0 元 / 1 笔」永远解释不清")
    void zeroRefundDoesNotCountAsARefund() {
        Order order = order(1, PayStatus.REFUNDED, "cash", 1000);
        order.setRefundMethod("cash");
        order.setRefundAmount(0);

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(1000, row(summary, "cash").receivedAmount());
        assertEquals(0, row(summary, "cash").refundedAmount());
        assertEquals(0, row(summary, "cash").refundedCount());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("同一单申报过两次：以最后一次为准，不重复计数")
    void latestClaimWins() {
        lenient().when(statusLogMapper.selectList(any()))
                .thenReturn(List.of(claim(1, "wechat"), claim(1, "cash")));

        FinanceService.FinanceSummary summary = summarize(order(1, PayStatus.PAID, "alipay", 1500));

        assertEquals(1, row(summary, "alipay").mismatchCount(),
                "申报两次仍是一单，计成 2 笔会让差异数看着比实际严重");
    }

    @Test
    @DisplayName("待退的单也参与「申报≠确认」：钱同样进了口袋，方式一样可能记错")
    void mismatchCoversRefundingOrders() {
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of(claim(1, "wechat")));

        FinanceService.FinanceSummary summary = summarize(order(1, PayStatus.REFUNDING, "alipay", 2000));

        assertEquals(1, row(summary, "alipay").mismatchCount());
        // 差异只是「提醒」，不是「扣款」：待退的钱仍算在净额里
        assertEquals(2000, row(summary, "alipay").netAmount());
    }

    @Test
    @DisplayName("没确认收款的单不进申报查询条件：连它的日志都不该读")
    void unpaidOrderNotQueriedForClaims() {
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of(claim(9, "wechat")));

        summarize(order(1, PayStatus.PAID, "cash", 1000),
                order(9, PayStatus.CLAIMED, "wechat", 500));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<AbstractWrapper> captor = ArgumentCaptor.forClass(AbstractWrapper.class);
        verify(statusLogMapper).selectList(captor.capture());
        // 必须先取一次 SQL 片段：MyBatis-Plus 的 in 参数是在生成片段时才写进参数表的
        String segment = captor.getValue().getSqlSegment();
        assertTrue(segment.contains("action"), "查询条件应带 action = pay.claim，实际 " + segment);

        List<String> params = new ArrayList<>();
        for (Object value : captor.getValue().getParamNameValuePairs().values()) {
            // in 的集合会被整体塞进一个参数位，得摊平后再比
            if (value instanceof Collection<?> coll) {
                coll.forEach(item -> params.add(String.valueOf(item)));
            } else {
                params.add(String.valueOf(value));
            }
        }
        assertTrue(params.contains("1"), "已进渠道的 1 号单应在查询条件里，实际参数 " + params);
        assertFalse(params.contains("9"), "还没确认收款的 9 号单不该被查，实际参数 " + params);
        // 哪怕日志表真返回了 9 号单的记录，也不该被算成差异（actual 里没有它）
        assertEquals(0, row(summarize(order(1, PayStatus.PAID, "cash", 1000)),
                "cash").mismatchCount());
    }

    @Test
    @DisplayName("查申报日志是一次 in 查询，不是每单一遍")
    void claimLookupHappensOnce() {
        summarize(order(1, PayStatus.PAID, "cash", 100),
                order(2, PayStatus.PAID, "cash", 200),
                order(3, PayStatus.REFUNDED, "wechat", 300));

        // 一单一次查询 = N+1：日期里几十单时，打开对账页会变成几十次往返
        verify(statusLogMapper, times(1)).selectList(any());
    }

    /* ==================== 收付差额（券上线后） ==================== */

    @Test
    @DisplayName("用户付了原价：渠道按实收 15 元记，六桶仍按应收 12 元，差额 3 元单列")
    void overpaidIsChannelledButNotInBuckets() {
        Order order = order(1, PayStatus.PAID, "wechat", 1200);
        order.setDiscountAmount(300);
        order.setReceivedAmount(1500);

        FinanceService.FinanceSummary summary = summarize(order);

        // 六桶一分不改：勾稽仍然是 1200 − 1200 = 0，多收的钱不是错账
        assertEquals(1200, summary.check().netReceivable());
        assertEquals(1200, summary.check().netReceived());
        assertEquals(0, summary.check().difference());
        // 渠道这一列必须跟微信账单对得上，所以是 15 元
        assertEquals(1500, row(summary, "wechat").receivedAmount());
        // 差额单列
        assertEquals(300, summary.payDelta().amount());
        assertEquals(1, summary.payDelta().count());
        assertEquals(1200, summary.payDelta().rows().get(0).receivable());
        assertEquals(1500, summary.payDelta().rows().get(0).received());
        assertTrue(summary.payDelta().rows().get(0).over());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("少收：实收 10 元应收 12 元，差额 −2 元，渠道净额跟着少")
    void underpaidIsNegativeDelta() {
        Order order = order(1, PayStatus.PAID, "cash", 1200);
        order.setReceivedAmount(1000);

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(-200, summary.payDelta().amount());
        assertFalse(summary.payDelta().rows().get(0).over());
        assertEquals(1000, row(summary, "cash").receivedAmount());
        // 六桶仍按应收算，勾稽不受影响
        assertEquals(1200, summary.check().netReceived());
        assertSelfProving(summary);
    }

    @Test
    @DisplayName("转待退款后差额不能凭空消失：钱确实进来过，只是已经许出去要还")
    void deltaSurvivesRefunding() {
        Order order = order(1, PayStatus.REFUNDING, "wechat", 1200);
        order.setReceivedAmount(1500);

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(300, summary.payDelta().amount(),
                "只在 paid 上算差额，会让一单转待退款后「多收的钱」看起来被系统吞了");
    }

    @Test
    @DisplayName("历史单没有实收字段：按应收对待，差额为 0、不产生噪音")
    void legacyOrderHasNoDelta() {
        Order order = order(1, PayStatus.PAID, "cash", 1200);

        FinanceService.FinanceSummary summary = summarize(order);

        assertEquals(0, summary.payDelta().amount());
        assertEquals(0, summary.payDelta().count());
        assertFalse(summary.payDelta().abnormal());
    }

    @Test
    @DisplayName("没收到钱的单不进收付差额：未收款与声称已付都还没到账")
    void unpaidOrdersNeverContributeDelta() {
        Order unpaid = order(1, PayStatus.UNPAID, null, 1200);
        unpaid.setReceivedAmount(1500);
        Order claimed = order(2, PayStatus.CLAIMED, "wechat", 1200);
        claimed.setReceivedAmount(1500);

        FinanceService.FinanceSummary summary = summarize(unpaid, claimed);

        assertEquals(0, summary.payDelta().amount());
    }

    @Test
    @DisplayName("空日不查申报日志表：没有进账的单，一次都不用碰")
    void emptyDayNeverTouchesClaimLog() {
        summarize();

        verify(statusLogMapper, never()).selectList(any());
    }
}
