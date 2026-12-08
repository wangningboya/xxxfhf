package com.xxxfhf.meal.finance.service;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 日结快照的规则边界（P0-1）。
 *
 * <p>重点钉四件事，它们出错时不会报错、只会让账悄悄变形：
 * <ol>
 *   <li>档位白名单 —— 什么算「正常业务不打扰」，什么必须让人写原因；</li>
 *   <li>未结账日零成本 —— 没有快照就不该落任何差异行；</li>
 *   <li>变动额用净已收而不是应收 —— 取消一单钱没进来过，谈不上变动；</li>
 *   <li>明细读快照表而不是实时订单表 —— 否则版本下拉是装饰。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class FinanceSnapshotServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 28);

    @Mock
    private FinanceService financeService;
    @Mock
    private FinanceDailySnapshotMapper snapshotMapper;
    @Mock
    private FinanceSnapshotOrderMapper snapshotOrderMapper;
    @Mock
    private FinanceSnapshotAdjustMapper adjustMapper;
    @Mock
    private ServeDateClock clock;
    @Mock
    private JdbcTemplate jdbcTemplate;

    private FinanceSnapshotService service;

    @BeforeEach
    void setUp() {
        service = new FinanceSnapshotService(financeService, snapshotMapper, snapshotOrderMapper,
                adjustMapper, clock, JsonMapper.builder().build(), jdbcTemplate);
    }

    /* ==================== 造数据 ==================== */

    private static FinanceService.Bucket bucket(int amount, int count) {
        return new FinanceService.Bucket(amount, count);
    }

    /** 典型一天：20 单、应收 1240 元；已收 1000、未收 180、声称 60，勾稽差额 0 */
    private static FinanceService.FinanceSummary balancedDay(int netReceived) {
        return new FinanceService.FinanceSummary(DAY,
                bucket(124000, 20), bucket(100000, 16), bucket(18000, 3), bucket(6000, 1),
                bucket(0, 0), bucket(0, 0), 20,
                new FinanceService.FinanceCheck(124000, netReceived, 0, List.of()),
                List.of(), noDelta());
    }

    private static FinanceService.FinanceSummary emptyDay() {
        return new FinanceService.FinanceSummary(DAY,
                bucket(0, 0), bucket(0, 0), bucket(0, 0), bucket(0, 0),
                bucket(0, 0), bucket(0, 0), 0,
                new FinanceService.FinanceCheck(0, 0, 0, List.of()),
                List.of(), noDelta());
    }

    private static FinanceDailySnapshot snapshotOf(int version, int netReceived) {
        FinanceDailySnapshot row = new FinanceDailySnapshot();
        row.setId(30L + version);
        row.setServeDate(DAY);
        row.setVersion(version);
        row.setReceivableAmount(124000);
        row.setCheckNetReceived(netReceived);
        row.setTriggerType(FinanceSnapshotService.TRIGGER_MANUAL);
        return row;
    }

    private static Order order(long id) {
        Order o = new Order();
        o.setId(id);
        o.setOrderNo("20261128-0000" + id);
        o.setServeDate(DAY);
        o.setTotalAmount(6000);
        o.setStatus(OrderStatus.ACCEPTED);
        o.setPayStatus(PayStatus.UNPAID);
        return o;
    }

    private static FinanceSnapshotAdjust adjustOf(String tag) {
        FinanceSnapshotAdjust a = new FinanceSnapshotAdjust();
        a.setId(1L);
        a.setOrderNo("20261128-000011");
        a.setField(FinanceSnapshotAdjust.FIELD_PAY_STATUS);
        a.setBeforeValue(PayStatus.UNPAID);
        a.setAfterValue(PayStatus.PAID);
        a.setTag(tag);
        return a;
    }

    /* ==================== 档位判定 ==================== */

    @Test
    @DisplayName("未收 / 声称 → 已收：补收，不打扰商家")
    void unpaidOrClaimedToPaidIsSurcharge() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.UNPAID, PayStatus.PAID))
                .isEqualTo(FinanceSnapshotAdjust.TAG_SURCHARGE);
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.CLAIMED, PayStatus.PAID))
                .isEqualTo(FinanceSnapshotAdjust.TAG_SURCHARGE);
    }

    @Test
    @DisplayName("待退 → 已退：退款完成，也不打扰")
    void refundingToRefundedIsRefund() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.REFUNDING, PayStatus.REFUNDED))
                .isEqualTo(FinanceSnapshotAdjust.TAG_REFUND);
    }

    @Test
    @DisplayName("已收 → 未收（回退收款）：改账，必须写原因")
    void paidToUnpaidIsCorrect() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.PAID, PayStatus.UNPAID))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
    }

    @Test
    @DisplayName("已退 → 待退：也是改账（不能借改账把已退悄悄退回待退）")
    void refundedBackToRefundingIsCorrect() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.REFUNDED, PayStatus.REFUNDING))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
    }

    @Test
    @DisplayName("未收 → 声称已付：改账（声称不是收款，账上没有变化的事实）")
    void unpaidToClaimedIsCorrect() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, PayStatus.UNPAID, PayStatus.CLAIMED))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
    }

    @Test
    @DisplayName("订单状态变化：无论前后值一律改账（应收被改掉了）")
    void statusFieldAlwaysCorrect() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_STATUS, OrderStatus.ACCEPTED, OrderStatus.CANCELLED))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_STATUS, OrderStatus.PENDING_ACCEPT, OrderStatus.CANCELLED))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
    }

    @Test
    @DisplayName("前值缺失：不猜，按改账处理（宁可多弹一次框）")
    void nullBeforeValueFallsBackToCorrect() {
        assertThat(FinanceSnapshotService.tagOf(
                FinanceSnapshotAdjust.FIELD_PAY_STATUS, null, PayStatus.PAID))
                .isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
    }

    /* ==================== 结账 ==================== */

    @Test
    @DisplayName("首次结账：版本从 1 开始")
    void firstCloseStartsAtVersionOne() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null);

        assertThat(snap.getVersion()).isEqualTo(1);
        assertThat(snap.getTriggerType()).isEqualTo(FinanceSnapshotService.TRIGGER_MANUAL);
        assertThat(snap.getOperatorId()).isEqualTo(7L);
        assertThat(snap.getReason()).isNull();
        assertThat(snap.getNoOrder()).isFalse();
    }

    @Test
    @DisplayName("重新结账：版本递增，旧版不覆盖")
    void reCloseIncrementsVersion() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, 100000));
        when(financeService.summary(DAY)).thenReturn(balancedDay(112000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_REOPEN, 7L, "  漏记 2 单现金  ");

        assertThat(snap.getVersion()).isEqualTo(2);
        assertThat(snap.getTriggerType()).isEqualTo(FinanceSnapshotService.TRIGGER_REOPEN);
        assertThat(snap.getReason()).isEqualTo("漏记 2 单现金");
    }

    @Test
    @DisplayName("六桶与勾稽三列逐个落库，一个都不能漏")
    void closeCopiesEveryBucketAndCheckColumn() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null);

        assertThat(snap.getReceivableAmount()).isEqualTo(124000);
        assertThat(snap.getReceivableCount()).isEqualTo(20);
        assertThat(snap.getPaidAmount()).isEqualTo(100000);
        assertThat(snap.getPaidCount()).isEqualTo(16);
        assertThat(snap.getUnpaidAmount()).isEqualTo(18000);
        assertThat(snap.getUnpaidCount()).isEqualTo(3);
        assertThat(snap.getClaimedAmount()).isEqualTo(6000);
        assertThat(snap.getClaimedCount()).isEqualTo(1);
        assertThat(snap.getRefundingAmount()).isZero();
        assertThat(snap.getRefundedAmount()).isZero();
        assertThat(snap.getOrderCount()).isEqualTo(20);
        assertThat(snap.getCheckNetReceivable()).isEqualTo(124000);
        assertThat(snap.getCheckNetReceived()).isEqualTo(100000);
        assertThat(snap.getCheckDifference()).isZero();
        assertThat(snap.getSummaryJson()).contains("\"orderCount\":20");
    }

    @Test
    @DisplayName("无订单日：标 no_order，六桶全 0 也照结")
    void emptyDayStillClosesWithNoOrderFlag() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(emptyDay());
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, "停业一天");

        assertThat(snap.getNoOrder()).isTrue();
        assertThat(snap.getOrderCount()).isZero();
        assertThat(snap.getReceivableAmount()).isZero();
    }

    @Test
    @DisplayName("并发撞唯一键：转 409 人话，且不再写明细（不留半份快照）")
    void duplicateVersionBecomesConflict() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.insert(any(FinanceDailySnapshot.class))).thenThrow(new DuplicateKeyException("uk_serve_date_version"));

        assertThatThrownBy(() -> service.close(
                DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("该日已结账");
        verify(snapshotOrderMapper, never()).insert(any(FinanceSnapshotOrder.class));
    }

    @Test
    @DisplayName("供餐日为空：400，不落库")
    void rejectsNullServeDate() {
        assertThatThrownBy(() -> service.close(
                null, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("供餐日不能为空");
        verify(snapshotMapper, never()).insert(any(FinanceDailySnapshot.class));
    }

    @Test
    @DisplayName("原因为纯空白：按「没填」存 null，不存一串空格")
    void blankReasonStoredAsNull() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, "   ");

        assertThat(snap.getReason()).isNull();
    }

    @Test
    @DisplayName("操作人为 null（脚本调用）：落 0，不落 null")
    void nullOperatorFallsBackToZero() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of());

        FinanceDailySnapshot snap = service.close(
                DAY, FinanceSnapshotService.TRIGGER_AUTO, null, null);

        assertThat(snap.getOperatorId()).isZero();
    }

    @Test
    @DisplayName("明细与汇总同源：ordersOfDate 返回几单就写几行")
    void detailRowsWrittenFromSameOrderSet() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of(order(11L), order(12L)));

        service.close(DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null);

        ArgumentCaptor<FinanceSnapshotOrder> captor =
                ArgumentCaptor.forClass(FinanceSnapshotOrder.class);
        verify(snapshotOrderMapper, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues())
                .extracting(FinanceSnapshotOrder::getOrderNo)
                .containsExactly("20261128-000011", "20261128-000012");
    }

    @Test
    @DisplayName("已退款单的明细记实际退款额；未退款单记 0 而不是订单合计")
    void detailRefundAmountOnlyForRefundedOrders() {
        Order refunded = order(21L);
        refunded.setPayStatus(PayStatus.REFUNDED);
        refunded.setRefundAmount(1000);
        Order plain = order(22L);

        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(financeService.ordersOfDate(DAY)).thenReturn(List.of(refunded, plain));

        service.close(DAY, FinanceSnapshotService.TRIGGER_MANUAL, 7L, null);

        ArgumentCaptor<FinanceSnapshotOrder> captor =
                ArgumentCaptor.forClass(FinanceSnapshotOrder.class);
        verify(snapshotOrderMapper, times(2)).insert(captor.capture());
        assertThat(captor.getAllValues().get(0).getRefundAmount()).isEqualTo(1000);
        assertThat(captor.getAllValues().get(1).getRefundAmount()).isZero();
    }

    /* ==================== 差异留痕 ==================== */

    @Test
    @DisplayName("未结账的日子：直接返回，一条差异都不写（绝大多数操作走这条路）")
    void adjustSkippedWhenDayNotClosed() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);

        service.recordAdjust(order(11L), FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.UNPAID, PayStatus.PAID,
                FinanceSnapshotAdjust.TAG_SURCHARGE, null, 5L);

        verify(adjustMapper, never()).insert(any(FinanceSnapshotAdjust.class));
    }

    @Test
    @DisplayName("前后值相同：连快照都不查，省一次 IO")
    void adjustSkippedWhenValueUnchanged() {
        service.recordAdjust(order(11L), FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.PAID, PayStatus.PAID,
                FinanceSnapshotAdjust.TAG_CORRECT, "手滑", 5L);

        verify(adjustMapper, never()).insert(any(FinanceSnapshotAdjust.class));
        verify(snapshotMapper, never()).selectOne(any());
    }

    @Test
    @DisplayName("没有订单对象：直接返回，不空指针")
    void adjustSkippedWithoutOrder() {
        service.recordAdjust(null, FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.PAID, PayStatus.UNPAID, FinanceSnapshotAdjust.TAG_CORRECT, "回退", 5L);

        verify(adjustMapper, never()).insert(any(FinanceSnapshotAdjust.class));
    }

    @Test
    @DisplayName("订单没有供餐日：直接返回，不拿 null 去查库")
    void adjustSkippedWithoutServeDate() {
        Order orphan = new Order();
        orphan.setId(99L);

        service.recordAdjust(orphan, FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.PAID, PayStatus.UNPAID, FinanceSnapshotAdjust.TAG_CORRECT, "回退", 5L);

        verify(adjustMapper, never()).insert(any(FinanceSnapshotAdjust.class));
        verify(snapshotMapper, never()).selectOne(any());
    }

    @Test
    @DisplayName("挂了差异：挂到该日最新版本上，原因 trim 后存")
    void adjustAttachesToLatestVersion() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(3, 100000));

        service.recordAdjust(order(11L), FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.PAID, PayStatus.UNPAID,
                FinanceSnapshotAdjust.TAG_CORRECT, "  顾客说没收到  ", 5L);

        ArgumentCaptor<FinanceSnapshotAdjust> captor =
                ArgumentCaptor.forClass(FinanceSnapshotAdjust.class);
        verify(adjustMapper).insert(captor.capture());
        FinanceSnapshotAdjust saved = captor.getValue();
        assertThat(saved.getSnapshotId()).isEqualTo(33L);
        assertThat(saved.getServeDate()).isEqualTo(DAY);
        assertThat(saved.getOrderNo()).isEqualTo("20261128-000011");
        assertThat(saved.getTag()).isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
        assertThat(saved.getReason()).isEqualTo("顾客说没收到");
        assertThat(saved.getOperatorId()).isEqualTo(5L);
    }

    @Test
    @DisplayName("操作人缺失：落 0")
    void adjustOperatorFallsBackToZero() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, 100000));

        service.recordAdjust(order(11L), FinanceSnapshotAdjust.FIELD_PAY_STATUS,
                PayStatus.UNPAID, PayStatus.PAID,
                FinanceSnapshotAdjust.TAG_SURCHARGE, null, null);

        ArgumentCaptor<FinanceSnapshotAdjust> captor =
                ArgumentCaptor.forClass(FinanceSnapshotAdjust.class);
        verify(adjustMapper).insert(captor.capture());
        assertThat(captor.getValue().getOperatorId()).isZero();
        assertThat(captor.getValue().getReason()).isNull();
    }

    @Test
    @DisplayName("确认收款走补收档：不传原因也留一条，不然变动额变了却找不到出处")
    void payStatusChangeToPaidTagsSurcharge() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, 100000));

        service.recordPayStatusChange(order(11L), PayStatus.UNPAID, PayStatus.PAID, null, 5L);

        ArgumentCaptor<FinanceSnapshotAdjust> captor =
                ArgumentCaptor.forClass(FinanceSnapshotAdjust.class);
        verify(adjustMapper).insert(captor.capture());
        assertThat(captor.getValue().getField()).isEqualTo(FinanceSnapshotAdjust.FIELD_PAY_STATUS);
        assertThat(captor.getValue().getTag()).isEqualTo(FinanceSnapshotAdjust.TAG_SURCHARGE);
    }

    @Test
    @DisplayName("订单状态变化：字段记 status、档位恒为改账")
    void orderStatusChangeAlwaysCorrect() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, 100000));

        service.recordOrderStatusChange(order(11L),
                OrderStatus.PENDING_ACCEPT, OrderStatus.CANCELLED, "用户取消", 5L);

        ArgumentCaptor<FinanceSnapshotAdjust> captor =
                ArgumentCaptor.forClass(FinanceSnapshotAdjust.class);
        verify(adjustMapper).insert(captor.capture());
        assertThat(captor.getValue().getField()).isEqualTo(FinanceSnapshotAdjust.FIELD_STATUS);
        assertThat(captor.getValue().getTag()).isEqualTo(FinanceSnapshotAdjust.TAG_CORRECT);
        assertThat(captor.getValue().getReason()).isEqualTo("用户取消");
    }

    /* ==================== 视图 ==================== */

    @Test
    @DisplayName("未结账：closed=false，没有变动额，明细为空")
    void unclosedDayHasNoChangeAndNoDetail() {
        when(snapshotMapper.selectOne(any())).thenReturn(null);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, null);

        assertThat(view.closed()).isFalse();
        assertThat(view.snapshot()).isNull();
        assertThat(view.change()).isNull();
        assertThat(view.orders()).isEmpty();
        assertThat(view.adjusts()).isEmpty();
    }

    @Test
    @DisplayName("变动额用净已收：补收 120 元就是 +12000")
    void changeUsesNetReceived() {
        stubClosedDay(100000, balancedDay(112000), List.of(), List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, null);

        assertThat(view.closed()).isTrue();
        assertThat(view.change().amount()).isEqualTo(12000);
    }

    @Test
    @DisplayName("变动额与应收无关：应收没变、净已收没变，变动额就是 0")
    void changeIgnoresReceivable() {
        // 快照时净已收 100000；现在净已收还是 100000，但应收从 124000 掉到 118000（取消一单未付款）
        FinanceService.FinanceSummary now = new FinanceService.FinanceSummary(DAY,
                bucket(118000, 19), bucket(100000, 16), bucket(12000, 2), bucket(6000, 1),
                bucket(0, 0), bucket(0, 0), 19,
                new FinanceService.FinanceCheck(118000, 100000, 0, List.of()),
                List.of(), noDelta());
        stubClosedDay(100000, now, List.of(), List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, null);

        assertThat(view.change().amount()).isZero();
    }

    @Test
    @DisplayName("变动全来自补收 / 退款完成：只给灰色小字，不标黄")
    void normalOnlyWhenAllAdjustsAreRoutine() {
        stubClosedDay(100000, balancedDay(112000),
                List.of(adjustOf(FinanceSnapshotAdjust.TAG_SURCHARGE),
                        adjustOf(FinanceSnapshotAdjust.TAG_REFUND)),
                List.of());

        assertThat(service.detail(DAY, null).change().normalOnly()).isTrue();
    }

    @Test
    @DisplayName("只要有一条改账：就要标黄，不能混在正常业务里糊过去")
    void notNormalWhenAnyCorrectAdjust() {
        stubClosedDay(100000, balancedDay(112000),
                List.of(adjustOf(FinanceSnapshotAdjust.TAG_SURCHARGE),
                        adjustOf(FinanceSnapshotAdjust.TAG_CORRECT)),
                List.of());

        assertThat(service.detail(DAY, null).change().normalOnly()).isFalse();
    }

    @Test
    @DisplayName("一条差异都没有：不标黄（没有可警示的东西）")
    void normalOnlyFalseWhenNoAdjust() {
        stubClosedDay(100000, balancedDay(100000), List.of(), List.of());

        assertThat(service.detail(DAY, null).change().normalOnly()).isFalse();
    }

    @Test
    @DisplayName("明细读快照表：不碰实时订单表，否则版本下拉是装饰")
    void detailReadsSnapshotOrdersNotLiveOrders() {
        FinanceSnapshotOrder row = new FinanceSnapshotOrder();
        row.setOrderNo("20261128-000011");
        row.setTotalAmount(6000);
        row.setStatus(OrderStatus.ACCEPTED);
        row.setPayStatus(PayStatus.PAID);
        row.setRefundAmount(0);

        stubClosedDay(100000, balancedDay(100000), List.of(), List.of(row));

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, null);

        assertThat(view.orders()).hasSize(1);
        assertThat(view.orders().get(0).orderNo()).isEqualTo("20261128-000011");
        assertThat(view.orders().get(0).payStatusLabel()).isEqualTo(PayStatus.label(PayStatus.PAID));
        verify(financeService, never()).ordersOfDate(any());
    }

    @Test
    @DisplayName("指定版本：按版本号取，不取最新")
    void detailHonoursRequestedVersion() {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, 100000));
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(List.of());
        when(snapshotOrderMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, 1);

        assertThat(view.snapshot().getVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("结账那刻的渠道数从 summary_json 取回：账回头看得见「当时微信多少」")
    void snapshotByMethodParsedFromJson() {
        FinanceDailySnapshot row = snapshotOf(1, 100000);
        row.setSummaryJson("""
                {"serveDate":"2026-11-28",
                 "receivable":{"amount":124000,"count":2},
                 "paid":{"amount":100000,"count":2},
                 "unpaid":{"amount":0,"count":0},
                 "claimed":{"amount":0,"count":0},
                 "refunding":{"amount":0,"count":0},
                 "refunded":{"amount":0,"count":0},
                 "orderCount":2,
                 "check":{"netReceivable":124000,"netReceived":100000,"difference":0,"rows":[]},
                 "byMethod":[{"method":"cash","label":"现金","receivedAmount":100000,
                   "receivedCount":2,"refundedAmount":0,"refundedCount":0,
                   "pendingAmount":0,"pendingCount":0,"mismatchCount":0,"netAmount":100000}]}
                """);
        when(snapshotMapper.selectOne(any())).thenReturn(row);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(List.of());
        when(snapshotOrderMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, 1);

        assertThat(view.snapshotByMethod()).hasSize(1);
        assertThat(view.snapshotByMethod().get(0).method()).isEqualTo("cash");
        assertThat(view.snapshotByMethod().get(0).netAmount()).isEqualTo(100000);
    }

    @Test
    @DisplayName("旧快照没存 JSON、或 JSON 坏了：渠道结账值为空表，不是一堆 0")
    void snapshotByMethodEmptyWhenJsonMissingOrBroken() {
        FinanceDailySnapshot broken = snapshotOf(1, 100000);
        broken.setSummaryJson("{不是合法 JSON");
        when(snapshotMapper.selectOne(any())).thenReturn(broken);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(List.of());
        when(snapshotOrderMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, 1);

        // 空表 = 「不知道」，前端据此不显示结账值；0 会让会计以为那天某渠道真的一分没收
        assertThat(view.snapshotByMethod()).isEmpty();
    }

    @Test
    @DisplayName("旧快照没存 summary_json：渠道结账值为空表，不是一行 0")
    void snapshotByMethodEmptyWhenJsonAbsent() {
        FinanceDailySnapshot legacy = snapshotOf(1, 100000);
        // 渠道汇总上线前结的账，只有六桶字段，没有 JSON
        legacy.setSummaryJson(null);
        when(snapshotMapper.selectOne(any())).thenReturn(legacy);
        when(financeService.summary(DAY)).thenReturn(balancedDay(100000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(List.of());
        when(snapshotOrderMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, 1);

        assertThat(view.snapshotByMethod()).isEmpty();
    }

    @Test
    @DisplayName("「结账 ¥X」要带回待退与差异笔数：只回金额的话，结账那天许出去多少就看不见了")
    void snapshotByMethodKeepsPendingAndMismatch() {
        FinanceDailySnapshot row = snapshotOf(1, 80000);
        row.setSummaryJson("""
                {"serveDate":"2026-11-28",
                 "receivable":{"amount":124000,"count":3},
                 "paid":{"amount":80000,"count":1},
                 "unpaid":{"amount":0,"count":0},
                 "claimed":{"amount":0,"count":0},
                 "refunding":{"amount":20000,"count":1},
                 "refunded":{"amount":24000,"count":1},
                 "orderCount":3,
                 "check":{"netReceivable":100000,"netReceived":80000,"difference":0,"rows":[]},
                 "byMethod":[{"method":"wechat","label":"微信","receivedAmount":120000,
                   "receivedCount":3,"refundedAmount":24000,"refundedCount":1,
                   "pendingAmount":20000,"pendingCount":1,"mismatchCount":1,"netAmount":96000}]}
                """);
        when(snapshotMapper.selectOne(any())).thenReturn(row);
        when(financeService.summary(DAY)).thenReturn(balancedDay(80000));
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(List.of());
        when(snapshotOrderMapper.selectList(any())).thenReturn(List.of());

        FinanceSnapshotService.DailyDetail view = service.detail(DAY, 1);

        FinanceService.MethodSummary wechat = view.snapshotByMethod().get(0);
        assertThat(wechat.pendingAmount()).isEqualTo(20000);
        assertThat(wechat.pendingCount()).isEqualTo(1);
        assertThat(wechat.mismatchCount()).isEqualTo(1);
        assertThat(wechat.netAmount()).isEqualTo(96000);
    }

    private void stubClosedDay(int snapshotNetReceived,
                               FinanceService.FinanceSummary current,
                               List<FinanceSnapshotAdjust> adjusts,
                               List<FinanceSnapshotOrder> orders) {
        when(snapshotMapper.selectOne(any())).thenReturn(snapshotOf(1, snapshotNetReceived));
        when(financeService.summary(DAY)).thenReturn(current);
        when(snapshotMapper.selectList(any())).thenReturn(List.of());
        when(adjustMapper.selectList(any())).thenReturn(adjusts);
        when(snapshotOrderMapper.selectList(any())).thenReturn(orders);
    }

    /* ==================== 版本下拉与文案 ==================== */

    @Test
    @DisplayName("版本列表带触发方式中文与重结原因")
    void versionItemCarriesLabels() {
        FinanceDailySnapshot v1 = snapshotOf(1, 100000);
        v1.setTriggerType(FinanceSnapshotService.TRIGGER_REOPEN);
        v1.setReason("漏记 2 单");
        when(snapshotMapper.selectList(any())).thenReturn(List.of(v1));

        List<FinanceSnapshotService.VersionItem> items = service.versions(DAY);

        assertThat(items).hasSize(1);
        assertThat(items.get(0).version()).isEqualTo(1);
        assertThat(items.get(0).triggerLabel()).isEqualTo("重新结账");
        assertThat(items.get(0).reason()).isEqualTo("漏记 2 单");
        assertThat(items.get(0).netReceived()).isEqualTo(100000);
    }

    @Test
    @DisplayName("触发方式文案：未知值不崩，按手动结账")
    void triggerLabels() {
        assertThat(FinanceSnapshotService.triggerLabel(FinanceSnapshotService.TRIGGER_AUTO))
                .isEqualTo("自动兜底");
        assertThat(FinanceSnapshotService.triggerLabel(FinanceSnapshotService.TRIGGER_REOPEN))
                .isEqualTo("重新结账");
        assertThat(FinanceSnapshotService.triggerLabel(FinanceSnapshotService.TRIGGER_MANUAL))
                .isEqualTo("手动结账");
        assertThat(FinanceSnapshotService.triggerLabel(null)).isEqualTo("手动结账");
    }

    @Test
    @DisplayName("字段与档位文案：null 不崩")
    void fieldAndTagLabels() {
        assertThat(FinanceSnapshotService.fieldLabel(FinanceSnapshotAdjust.FIELD_PAY_STATUS))
                .isEqualTo("收款状态");
        assertThat(FinanceSnapshotService.fieldLabel(FinanceSnapshotAdjust.FIELD_STATUS))
                .isEqualTo("订单状态");
        assertThat(FinanceSnapshotService.fieldLabel(null)).isEmpty();

        assertThat(FinanceSnapshotService.tagLabel(FinanceSnapshotAdjust.TAG_SURCHARGE))
                .isEqualTo("补收");
        assertThat(FinanceSnapshotService.tagLabel(FinanceSnapshotAdjust.TAG_REFUND))
                .isEqualTo("退款");
        assertThat(FinanceSnapshotService.tagLabel(FinanceSnapshotAdjust.TAG_CORRECT))
                .isEqualTo("改账");
        assertThat(FinanceSnapshotService.tagLabel(null)).isEmpty();
    }

    @Test
    @DisplayName("算供餐日过去几天：用于兜底任务判断「该结了」")
    void daysSince() {
        assertThat(FinanceSnapshotService.daysSince(
                LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 29))).isEqualTo(1);
        assertThat(FinanceSnapshotService.daysSince(
                LocalDate.of(2026, 11, 28), LocalDate.of(2026, 11, 28))).isZero();
        assertThat(FinanceSnapshotService.daysSince(
                LocalDate.of(2026, 11, 28), LocalDate.of(2026, 12, 5))).isEqualTo(7);
    }

    /** 收付差额为空：这些用例都不关心实收与应收的差 */
    private static FinanceService.PayDelta noDelta() {
        return new FinanceService.PayDelta(0, 0, List.of());
    }
}
