package com.xxxfhf.meal.order.service;

import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RefundReason;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 退款与更正退款的参数校验（P0-3）。
 *
 * <p>这些校验听起来琐碎，但每一条都对应一次「账上少了一块」：
 * 不记方式算不出渠道净额，不记原因做不了原因统计，不填更正原因就能无声改掉历史金额。
 *
 * <p>同时钉住一件事：<b>更正只改字段，绝不碰支付状态机</b> ——
 * 一旦能把 refunded 改回 refunding，就等于给重复退款开了后门。
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceRefundTest {

    private static final long OPERATOR = 9L;
    private static final long ORDER_ID = 1L;

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private com.xxxfhf.meal.user.mapper.UserMapper userMapper;
    @Mock
    private ServeDateClock clock;
    @Mock
    private NotifyService notifyService;
    @Mock
    private OrderStatusLogService statusLogService;
    @Mock
    private OrderStatusLogMapper statusLogMapper;
    @Mock
    private DictService dictService;
    @Mock
    private PrintService printService;
    @Mock
    private ConfigService configService;
    @Mock
    private AppProperties appProperties;
    @Mock
    private FinanceSnapshotService snapshotService;

    private OrderAdminService service;
    private Order order;

    /**
     * 纯单元测试没有 MyBatis 上下文，`Wrappers.lambdaUpdate().set(Order::getPayStatus, ...)`
     * 需要先有实体的列缓存，否则抛「can not find lambda cache for this entity」。
     */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderAdminService(orderMapper, orderService, userMapper, clock,
                notifyService, statusLogService, statusLogMapper, dictService, printService,
                configService, appProperties, snapshotService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponSettleService.class),
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class));

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261128-000001");
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 11, 28));
        order.setTotalAmount(6000);
        order.setPayStatus(PayStatus.REFUNDING);
        when(orderService.require(ORDER_ID)).thenReturn(order);
    }

    private void refund(Integer amount, String method, String reason, String remark) {
        service.refund(OPERATOR, ORDER_ID, amount, method, reason, remark);
    }

    /* ==================== 标记退款 ==================== */

    @Test
    @DisplayName("退款金额为 0：拒绝（不是「不用退」的意思，是漏填）")
    void rejectsZeroAmount() {
        assertThatThrownBy(() -> refund(0, "cash", RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须大于 0");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("退款金额为负：拒绝")
    void rejectsNegativeAmount() {
        assertThatThrownBy(() -> refund(-100, "cash", RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须大于 0");
    }

    @Test
    @DisplayName("退款超过订单合计：拒绝（退得比收得多是错账）")
    void rejectsAmountAboveTotal() {
        assertThatThrownBy(() -> refund(6001, "cash", RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能超过订单合计");
    }

    @Test
    @DisplayName("不传退款金额：按订单合计退（兼容没带金额的旧版客户端）")
    void nullAmountFallsBackToTotal() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        refund(null, "cash", RefundReason.CANCEL, null);

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUND),
                eq(PayStatus.REFUNDING), eq(PayStatus.REFUNDED),
                contains("60.00"), any());
    }

    @Test
    @DisplayName("不选退款方式：拒绝，且提示三个选项")
    void rejectsMissingMethod() {
        assertThatThrownBy(() -> refund(6000, null, RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择退款方式");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("退款方式只填空格：同样算没填")
    void rejectsBlankMethod() {
        assertThatThrownBy(() -> refund(6000, "   ", RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择退款方式");
    }

    @Test
    @DisplayName("不选退款原因：拒绝")
    void rejectsMissingReason() {
        assertThatThrownBy(() -> refund(6000, "cash", null, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择退款原因");
    }

    @Test
    @DisplayName("退款原因不在固定五值内：拒绝（自由文本会让统计口径漂）")
    void rejectsUnknownReason() {
        assertThatThrownBy(() -> refund(6000, "cash", "refund-all", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("退款原因不合法");
    }

    @Test
    @DisplayName("退款备注超 200 字：拒绝，不静默截断")
    void rejectsLongRemark() {
        assertThatThrownBy(() -> refund(6000, "cash", RefundReason.CANCEL, "附".repeat(201)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("退款备注最多 200 字");
    }

    @Test
    @DisplayName("状态不是待退款：409，且不写任何流水（防重复退）")
    void rejectsWhenNotRefunding() {
        order.setPayStatus(PayStatus.PAID);
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertThatThrownBy(() -> refund(6000, "cash", RefundReason.CANCEL, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有「待退款」可以标记退款");
        verify(statusLogService, never()).record(any(), any(), any(), any(), any(), any());
        verify(snapshotService, never()).recordPayStatusChange(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("退款成功：方式与原因写进时间轴，并挂一条「退款」档差异")
    void successfulRefundRecordsMethodAndReason() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        refund(1200, "cash", RefundReason.QUALITY, "少送一份");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUND),
                eq(PayStatus.REFUNDING), eq(PayStatus.REFUNDED),
                contains("质量问题"), any());
        verify(snapshotService).recordPayStatusChange(eq(order),
                eq(PayStatus.REFUNDING), eq(PayStatus.REFUNDED),
                contains("质量问题"), eq(OPERATOR));
    }

    @Test
    @DisplayName("退款成功：备注前后空格被 trim，纯空格当没填")
    void trimsRemark() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        refund(6000, "cash", RefundReason.OTHER, "   退到支付宝   ");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUND),
                eq(PayStatus.REFUNDING), eq(PayStatus.REFUNDED),
                contains("退到支付宝"), any());
    }

    /* ==================== 更正退款 ==================== */

    private void correct(Integer amount, String method, String reason,
                         String remark, String why) {
        service.correctRefund(OPERATOR, ORDER_ID, amount, method, reason, remark, why);
    }

    @Test
    @DisplayName("更正一条还没退成功的记录：拒绝（只能改已退的）")
    void correctRejectsNonRefunded() {
        assertThatThrownBy(() -> correct(6000, "cash", RefundReason.CANCEL, null, "填错金额"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有「已退款」的记录可以更正");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("更正不填原因：拒绝 —— 这是唯一能无声改掉历史金额的入口")
    void correctRequiresReason() {
        order.setPayStatus(PayStatus.REFUNDED);

        assertThatThrownBy(() -> correct(6000, "cash", RefundReason.CANCEL, null, "   "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请填写更正原因");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("更正金额超合计：拒绝")
    void correctRejectsAmountAboveTotal() {
        order.setPayStatus(PayStatus.REFUNDED);

        assertThatThrownBy(() -> correct(9999, "cash", RefundReason.CANCEL, null, "填错"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能超过订单合计");
    }

    @Test
    @DisplayName("更正不选方式：拒绝")
    void correctRequiresMethod() {
        order.setPayStatus(PayStatus.REFUNDED);

        assertThatThrownBy(() -> correct(6000, null, RefundReason.CANCEL, null, "填错"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择退款方式");
    }

    @Test
    @DisplayName("更正原因为空或非法：拒绝")
    void correctRejectsBadReason() {
        order.setPayStatus(PayStatus.REFUNDED);

        assertThatThrownBy(() -> correct(6000, "cash", null, null, "填错"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("退款原因不合法");
        assertThatThrownBy(() -> correct(6000, "cash", "unknown", null, "填错"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("退款原因不合法");
    }

    @Test
    @DisplayName("更正金额变了：写一条「改账」档差异，净已收确实被改动了")
    void correctAmountChangeGoesToAdjustList() {
        order.setPayStatus(PayStatus.REFUNDED);
        order.setRefundAmount(1200);
        order.setRefundMethod("cash");
        order.setRefundReason(RefundReason.CANCEL);

        correct(1000, "cash", RefundReason.CANCEL, null, "多算了 2 元");

        verify(snapshotService).recordAdjust(eq(order),
                eq(com.xxxfhf.meal.finance.domain.FinanceSnapshotAdjust.FIELD_REFUND_AMOUNT),
                eq("1200"), eq("1000"),
                eq(com.xxxfhf.meal.finance.domain.FinanceSnapshotAdjust.TAG_CORRECT),
                eq("多算了 2 元"), eq(OPERATOR));
    }

    @Test
    @DisplayName("只改方式 / 原因：只进时间轴，不往对账页塞差异（钱没动）")
    void correctMethodOnlyDoesNotTouchSnapshot() {
        order.setPayStatus(PayStatus.REFUNDED);
        order.setRefundAmount(1200);
        order.setRefundMethod("cash");
        order.setRefundReason(RefundReason.CANCEL);

        correct(1200, "wechat", RefundReason.QUALITY, null, "方式记错了");

        verify(snapshotService, never()).recordAdjust(any(), any(), any(), any(), any(), any(), any());
        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUND_CORRECT),
                eq(PayStatus.REFUNDED), eq(PayStatus.REFUNDED),
                contains("方式记错了"), any());
    }

    @Test
    @DisplayName("更正绝不改支付状态：流转记录前后状态都是「已退款」")
    void correctNeverTouchesPayState() {
        order.setPayStatus(PayStatus.REFUNDED);
        order.setRefundAmount(1200);
        order.setRefundMethod("cash");
        order.setRefundReason(RefundReason.CANCEL);

        correct(1000, "cash", RefundReason.CANCEL, null, "多算了");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUND_CORRECT),
                eq(PayStatus.REFUNDED), eq(PayStatus.REFUNDED), any(), any());
    }
}
