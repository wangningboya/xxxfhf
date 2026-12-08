package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.domain.DictCodes;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.PayMethod;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RefundReason;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.print.service.QrCodeService;
import com.xxxfhf.meal.user.mapper.UserMapper;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 收款状态在关单前后的三条路径（v3.69）。
 *
 * <p>这三条规则各自对应一次「账对不上」：
 * <ul>
 *   <li>{@code paid} 被关单 → 自动转待退款：钱确实在手上，不挂出来商家就少了一笔要退的；</li>
 *   <li>{@code claimed} 被关单 → <b>不动</b>：那是「用户说付了、商家没核对」，
 *       自动当已收会让「已收」和「待退款」同时虚增，差额还挂一条负数；</li>
 *   <li>核实没收到 → 销掉申报回未收款，账上归零，且必须留一条 {@code pay.void}。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceRefundingTest {

    private static final long ORDER_ID = 1L;

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private DailyMenuMapper menuMapper;
    @Mock
    private AddressService addressService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private ServeDateClock clock;
    @Mock
    private ConfigService configService;
    @Mock
    private OrderNumberService numberService;
    @Mock
    private AccessGuard accessGuard;
    @Mock
    private NotifyService notifyService;
    @Mock
    private DictService dictService;
    @Mock
    private OrderStatusLogService statusLogService;
    @Mock
    private ContentSecurityService contentSecurity;
    @Mock
    private QrCodeService qrCodeService;
    @Mock
    private FinanceSnapshotService snapshotService;
    @Mock
    private AuditService auditService;

    private OrderService service;
    private Order order;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderService(orderMapper, menuMapper, addressService, userMapper, clock,
                configService, numberService, accessGuard, notifyService, dictService,
                statusLogService, contentSecurity, qrCodeService, snapshotService, auditService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class),
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponSettleService.class),
                comboMapperStub());

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261129-000001");
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 11, 29));
        order.setTotalAmount(6000);
        lenient().when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
    }

    @Test
    @DisplayName("已确认收款的单被关单：自动转待退款，并记下开始欠钱的时间")
    void paidIsMovedToRefunding() {
        order.setPayStatus(PayStatus.PAID);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.moveToRefundingIfPaid(ORDER_ID);

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUNDING),
                eq(PayStatus.PAID), eq(PayStatus.REFUNDING), isNull(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("用户声称已付款的单被关单：不动它（这才是之前虚增待退款的根源）")
    void claimedIsNotAutoMoved() {
        order.setPayStatus(PayStatus.CLAIMED);

        service.moveToRefundingIfPaid(ORDER_ID);

        // 一个字都不改：核实是人的判断，关单动作不替他下结论
        verify(orderMapper, never()).update(any(), any());
        verify(statusLogService, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("核实没收到：claimed → unpaid，记 pay.void（不是 pay.revert）")
    void voidClaimTurnsClaimedIntoUnpaid() {
        order.setPayStatus(PayStatus.CLAIMED);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.voidClaim(ORDER_ID, "拒单时核实：没收到这笔钱");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_VOID),
                eq(PayStatus.CLAIMED), eq(PayStatus.UNPAID),
                contains("没收到"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("voidClaim 只对 claimed 生效：已确认收款的单不许被它顺手销掉")
    void voidClaimIgnoresNonClaimed() {
        order.setPayStatus(PayStatus.PAID);

        service.voidClaim(ORDER_ID, "不小心点错了");

        verify(orderMapper, never()).update(any(), any());
        verify(statusLogService, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("已退款单的订单视图带出方式/原因/时间/经办人：详情页要能独立复盘")
    void viewCarriesRefundTrace() {
        order.setPayStatus(PayStatus.REFUNDED);
        order.setRefundAmount(4000);
        order.setRefundMethod(PayMethod.WECHAT);
        order.setRefundReason(RefundReason.UNDELIVERED);
        order.setRefundedAt(LocalDateTime.of(2026, 11, 29, 18, 20));
        order.setRefundOperator(9L);
        // lenient：toView 还会用别的参数调同一个 label（状态名、收款状态名），
        // 严格桩会把这些无关调用当成「桩没对上」直接报错
        lenient().when(dictService.label(DictCodes.PAY_METHOD, PayMethod.WECHAT, "微信"))
                .thenReturn("微信");
        lenient().when(auditService.operatorName(9L)).thenReturn("老板");

        OrderService.OrderView view = service.toView(order);

        assertEquals(4000, view.refundAmount());
        assertEquals("微信", view.refundMethodLabel());
        // 原因走代码里的固定枚举，不吃字典：统计口径不许商家自己加项
        assertEquals("漏送少送", view.refundReasonLabel());
        assertNotNull(view.refundedAt());
        assertEquals("老板", view.refundOperatorName());
    }

    @Test
    @DisplayName("未退款的单不伪造退款信息：留痕字段全为 null")
    void viewHidesRefundTraceWhenNotRefunded() {
        order.setPayStatus(PayStatus.UNPAID);

        OrderService.OrderView view = service.toView(order);

        assertNull(view.refundAmount());
        assertNull(view.refundMethodLabel());
        assertNull(view.refundReason());
        assertNull(view.refundReasonLabel());
        assertNull(view.refundedAt());
        // 未退款时不该去查用户表：列表每行都会调 toView，白查一次就是 N+1
        assertNull(view.refundOperatorName());
        verify(auditService, never()).operatorName(any());
    }

    @Test
    @DisplayName("历史退款单没记方式/原因：返回 null 由前端显示「未记录」，不按取消猜")
    void viewKeepsUnknownRefundFieldsEmpty() {
        order.setPayStatus(PayStatus.REFUNDED);
        order.setRefundAmount(6000);
        order.setRefundMethod(null);
        order.setRefundReason(null);

        OrderService.OrderView view = service.toView(order);

        assertNull(view.refundMethodLabel());
        assertNull(view.refundReasonLabel());
    }

    /**
     * 盒饭分类查询的桩。
     *
     * <p>下单要把 {@code category_code} 落进 {@code items[].category}（分类券靠它判适用范围），
     * 这些用例都不关心具体分类，返回空表即可 —— 目录里查不到就落 null，
     * 归入「未分类」，与历史订单没有分类快照是同一种语义。
     */
    @SuppressWarnings("unchecked")
    private static com.xxxfhf.meal.goods.mapper.ComboMapper comboMapperStub() {
        com.xxxfhf.meal.goods.mapper.ComboMapper mapper =
                org.mockito.Mockito.mock(com.xxxfhf.meal.goods.mapper.ComboMapper.class);
        org.mockito.Mockito.lenient()
                .when(mapper.selectBatchIds(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Collections.emptyList());
        return mapper;
    }
}
