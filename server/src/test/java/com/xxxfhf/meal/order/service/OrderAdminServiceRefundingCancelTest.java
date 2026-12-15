package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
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
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 撤销待退款（v3.70）：待退款 → 未收款。
 *
 * <p><b>为什么必须有这条路</b>：{@code refunding} 在六桶里按「已收」算
 * （净已收 = 已收 + 待退 + 退单留下的钱）。拒单时「钱收到没有」点错一次，
 * 这单就永远挂在待退款里 —— 要么标「已退款」记一笔没发生的退款，要么让虚账一直占着。
 *
 * <p>这组测试盯三件事：状态真的回到未收款、账上的留痕一条不少（时间轴 / 差异清单 / 通知用户）、
 * 以及「重复点」和「状态不对」都进不来。
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceRefundingCancelTest {

    private static final long OPERATOR = 9L;
    private static final long ORDER_ID = 1L;
    private static final String REASON = "核对微信账单，没有这笔进账";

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

    /** 纯单元测试没有 MyBatis 上下文，lambda 列名需要先有实体列缓存 */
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
        order.setOrderNo("20261129-000002");
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 11, 29));
        order.setTotalAmount(6000);
        order.setStatus(OrderStatus.REJECTED);
        order.setPayStatus(PayStatus.REFUNDING);
        // lenient：「原因缺失 / 超长」这类用例在读订单之前就抛了，严格桩会把打桩判成噪音
        lenient().when(orderService.require(ORDER_ID)).thenReturn(order);
    }

    @Test
    @DisplayName("待退款 + 有原因：改回未收款，时间轴、差异清单、通知三处都留痕")
    void cancelRefundingRevertsToUnpaid() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.cancelRefunding(OPERATOR, ORDER_ID, REASON);

        verify(statusLogService).record(eq(ORDER_ID),
                eq(OrderLogActions.PAY_REFUNDING_VOID),
                eq(PayStatus.REFUNDING), eq(PayStatus.UNPAID),
                eq(REASON), any(LocalDateTime.class));
        // 待退款算「已收」，撤掉它净已收少一笔 —— 已结账日必须在差异清单里留一行解释
        verify(snapshotService).recordPayStatusChange(eq(order),
                eq(PayStatus.REFUNDING), eq(PayStatus.UNPAID), eq(REASON), eq(OPERATOR));
        // 用户那边一直看着「待退款」，变回未收款必须给句话，否则只能来问
        verify(notifyService).payReverted(any(), eq(REASON));
    }

    @Test
    @DisplayName("没填原因：400，状态一个字都不动")
    void blankReasonIsRejected() {
        assertThatThrownBy(() -> service.cancelRefunding(OPERATOR, ORDER_ID, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写原因");

        verify(orderMapper, never()).update(any(), any());
        verify(snapshotService, never()).recordPayStatusChange(any(), any(), any(), any(), any());
        verify(notifyService, never()).payReverted(any(), any());
    }

    @Test
    @DisplayName("原因超过 200 字：400，不截断也不入库")
    void overlongReasonIsRejected() {
        String longReason = "很".repeat(201);

        assertThatThrownBy(() -> service.cancelRefunding(OPERATOR, ORDER_ID, longReason))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多 200 字");

        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("不是待退款的单（比如已确认收款）：409，不能借这个口子改已收")
    void nonRefundingOrderIsRejected() {
        order.setPayStatus(PayStatus.PAID);
        // 带 pay_status='refunding' 的条件更新打不到行：这正是防"用撤销绕过退款"的那道门
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.cancelRefunding(OPERATOR, ORDER_ID, REASON))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有「待退款」的单可以撤销");

        verify(statusLogService, never()).record(any(), anyString(), any(), any(), any(), any());
        verify(notifyService, never()).payReverted(any(), any());
    }

    @Test
    @DisplayName("重复点击：第二次打不到行（refunding 已不在），不会重复记账")
    void secondClickHitsNothing() {
        when(orderMapper.update(isNull(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.cancelRefunding(OPERATOR, ORDER_ID, REASON))
                .isInstanceOf(BizException.class);

        verify(snapshotService, never()).recordPayStatusChange(any(), any(), any(), any(), any());
    }
}
