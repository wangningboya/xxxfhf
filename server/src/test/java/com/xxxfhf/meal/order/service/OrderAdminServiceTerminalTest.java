package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.coupon.service.CouponSettleService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「完成订单」与「取餐核销」这两个终态入口（优惠券需求 4.2 的第 5、6 个入口）。
 *
 * <p><b>为什么单开一个类</b>：这两个方法此前一条用例都没有 —— 而它们各自都要调一次
 * {@link CouponSettleService#settleOnTerminal}。券核销漏掉的表现是「订单已完成，券还在使用中」：
 * 用户下次用不了、后台看不出来，只有用户会撞上。
 *
 * <p>两个入口的边界同样重要：只有 {@code COMPLETE} / {@code PICKUP} 才结算券，
 * 推进到「已接单」「出餐」时**不能**顺手结算 —— 那时候单子还没结束。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderAdminServiceTerminalTest {

    private static final long OPERATOR = 9L;
    private static final long ORDER_ID = 1L;
    private static final LocalDate SERVE_DATE = LocalDate.of(2026, 11, 29);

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
    @Mock
    private CouponSettleService couponSettleService;

    private OrderAdminService service;
    private Order order;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderAdminService(orderMapper, orderService, userMapper, clock,
                notifyService, statusLogService, statusLogMapper, dictService, printService,
                configService, appProperties, snapshotService, couponSettleService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class));

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261129-000001");
        order.setUserId(2L);
        order.setServeDate(SERVE_DATE);
        order.setDeliveryType("pickup");
        order.setStatus(OrderStatus.READY);
        order.setPickupCode("1234");
        order.setTotalAmount(1800);

        when(clock.today()).thenReturn(SERVE_DATE);
        lenient().when(orderService.require(ORDER_ID)).thenReturn(order);
        lenient().when(orderMapper.update(isNull(), any())).thenReturn(1);
    }

    /* ==================== 手动「完成订单」 ==================== */

    @Test
    @DisplayName("推进到已完成：必须核销券（这是自取/配送单的「完成」入口）")
    void completeSettlesCoupon() {
        service.advance(OPERATOR, ORDER_ID, OrderStatus.COMPLETED);

        verify(couponSettleService).settleOnTerminal(any());
    }

    @Test
    @DisplayName("推进到出餐：不能结算券 —— 单子还没结束，券得继续占着")
    void readyDoesNotSettleCoupon() {
        order.setStatus(OrderStatus.ACCEPTED);

        service.advance(OPERATOR, ORDER_ID, OrderStatus.READY);

        verify(couponSettleService, never()).settleOnTerminal(any());
        verify(notifyService).ready(any());
    }

    /* ==================== 取餐核销 ==================== */

    @Test
    @DisplayName("取餐码核销：同样要核销券（与手动点「完成」是同一条路的两个动作码）")
    void pickupSettlesCoupon() {
        when(orderMapper.selectList(any())).thenReturn(List.of(order));

        service.pickupByCode(OPERATOR, SERVE_DATE.toString(), "1234");

        verify(couponSettleService).settleOnTerminal(any());
        verify(notifyService).completed(any());
    }

    @Test
    @DisplayName("核销只认「出餐」：待接单还没做，报错要说清该先做什么")
    void pickupRequiresReady() {
        order.setStatus(OrderStatus.ACCEPTED);
        when(orderMapper.selectList(any())).thenReturn(List.of(order));

        assertThatThrownBy(() -> service.pickupByCode(OPERATOR, SERVE_DATE.toString(), "1234"))
                .hasMessageContaining("还没出餐")
                .hasMessageContaining("待取餐");
        verify(couponSettleService, never()).settleOnTerminal(any());
    }

    @Test
    @DisplayName("取餐码必须是 4 位数字：3 位就报参数错，不去查库")
    void pickupCodeMustBeFourDigits() {
        assertThatThrownBy(() -> service.pickupByCode(OPERATOR, SERVE_DATE.toString(), "12"))
                .hasMessageContaining("4 位取餐码");
        verify(couponSettleService, never()).settleOnTerminal(any());
    }
}
