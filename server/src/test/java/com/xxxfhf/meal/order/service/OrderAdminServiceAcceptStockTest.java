package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
import com.xxxfhf.meal.user.mapper.UserMapper;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 接释放单重新占份 + 超卖二次确认（v3.86）。
 *
 * <p>这里钉住三件事，任意一条破了都会让份数出错：
 * <ol>
 *   <li><b>没确认时一行都不写</b> —— 返回超卖明细就返回，不能先接掉一半等商家确认；</li>
 *   <li><b>只对释放过的单占份</b> —— 其余单下单时已经占过，再占就是双倍；</li>
 *   <li><b>批量里同盒饭要累计</b> —— 单看每单都不超、加起来超了，是最容易漏的形态。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceAcceptStockTest {

    private static final long OPERATOR = 9L;
    private static final long MENU_COMBO = 11L;

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private UserMapper userMapper;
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
        // 批量上限：多数用例都要过这一关；提前抛的用例用不到，lenient 避免严格桩报错
        lenient().when(configService.getPositiveInt(anyString(), anyInt())).thenReturn(20);
    }

    private Order pendingOrder(long id, String orderNo, boolean released, int qty) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo(orderNo);
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 12, 6));
        order.setStatus(OrderStatus.PENDING_ACCEPT);
        order.setCancelRequested(false);
        order.setStockReleased(released);
        order.setItems(List.of(new OrderItem(MENU_COMBO, "卤肉饭", 3000, qty, List.of(), List.of())));
        when(orderMapper.selectById(id)).thenReturn(order);
        return order;
    }

    @Test
    @DisplayName("有超卖且没确认：返回明细，一单都不接、份数不动")
    void unconfirmedOversellWritesNothing() {
        Order order = pendingOrder(1L, "20261205-000001", true, 2);
        // 限量 10 已售 10 → 剩余 0，这单要 2 份，差 2 份
        when(orderService.remainQty(order.getServeDate(), MENU_COMBO)).thenReturn(0);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.accepted()).isEmpty();
        assertThat(result.oversell()).hasSize(1);
        assertThat(result.oversell().get(0).shortQty()).isEqualTo(2);
        assertThat(result.oversell().get(0).orderNo()).isEqualTo("20261205-000001");
        verify(orderMapper, never()).update(any(), any());
        verify(orderService, never()).reoccupyStock(any(), anyBoolean());
    }

    @Test
    @DisplayName("确认超卖后：份数如实累加（允许超限量）、接单、并清释放标记")
    void confirmedOversellReoccupiesAndAccepts() {
        Order order = pendingOrder(1L, "20261205-000001", true, 2);
        when(orderService.remainQty(order.getServeDate(), MENU_COMBO)).thenReturn(0);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        var result = service.accept(OPERATOR, List.of(1L), true);

        assertThat(result.accepted()).containsExactly("20261205-000001");
        assertThat(result.oversell()).isEmpty();
        // allowOversell = true：商家已经决定照做，不能因为 exceed 限量就 409
        verify(orderService).reoccupyStock(order, true);

        ArgumentCaptor<Wrapper<Order>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        String sqlSet = ((LambdaUpdateWrapper<?>) captor.getValue()).getSqlSet();
        // 不清标记的话，之后拒单时 releaseStock 见 stockReleased=true 会直接跳过，份数永久少掉
        assertThat(sqlSet).contains("stock_released");
    }

    @Test
    @DisplayName("没超卖：直接接单，按限量校验占份")
    void enoughStockReoccupiesWithLimitCheck() {
        Order order = pendingOrder(1L, "20261205-000001", true, 2);
        when(orderService.remainQty(order.getServeDate(), MENU_COMBO)).thenReturn(5);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.accepted()).containsExactly("20261205-000001");
        assertThat(result.oversell()).isEmpty();
        verify(orderService).reoccupyStock(order, false);
    }

    @Test
    @DisplayName("非释放单：不占份（下单时已占过，再占就是双倍）")
    void normalOrderDoesNotTouchStock() {
        pendingOrder(1L, "20261205-000001", false, 2);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.accepted()).containsExactly("20261205-000001");
        verify(orderService, never()).reoccupyStock(any(), anyBoolean());
        verify(orderService, never()).remainQty(any(), any());
    }

    @Test
    @DisplayName("同批两张释放单指向同一盒饭：按批累计，只报后一张不足")
    void sameComboInOneBatchAccumulates() {
        Order first = pendingOrder(1L, "20261205-000001", true, 2);
        pendingOrder(2L, "20261205-000002", true, 2);
        // 剩余 2：第一单刚好占满（不超），第二单再要 2 就差 2 份 —— 单看都不超，加起来超了
        when(orderService.remainQty(first.getServeDate(), MENU_COMBO)).thenReturn(2);

        var result = service.accept(OPERATOR, List.of(1L, 2L), false);

        assertThat(result.oversell()).hasSize(1);
        assertThat(result.oversell().get(0).orderNo()).isEqualTo("20261205-000002");
        assertThat(result.oversell().get(0).shortQty()).isEqualTo(2);
        // 同一个盒饭只查一次剩余，不按单重复查库
        verify(orderService, times(1)).remainQty(any(), any());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("不限量盒饭：永远不算超卖")
    void unlimitedMenuNeverOversells() {
        Order order = pendingOrder(1L, "20261205-000001", true, 99);
        when(orderService.remainQty(order.getServeDate(), MENU_COMBO)).thenReturn(null);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.oversell()).isEmpty();
        assertThat(result.accepted()).containsExactly("20261205-000001");
        verify(orderService).reoccupyStock(order, false);
    }

    @Test
    @DisplayName("用户已申请取消的单：校验阶段就跳过，不参与占份判断")
    void cancelRequestedSkippedBeforeCheck() {
        Order order = pendingOrder(1L, "20261205-000001", true, 2);
        order.setCancelRequested(true);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.accepted()).isEmpty();
        assertThat(result.skipped()).hasSize(1);
        verify(orderService, never()).remainQty(any(), any());
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("状态已不是待接单：跳过，提示状态已变化")
    void wrongStatusSkipped() {
        Order order = pendingOrder(1L, "20261205-000001", true, 2);
        order.setStatus(OrderStatus.ACCEPTED);

        var result = service.accept(OPERATOR, List.of(1L), false);

        assertThat(result.skipped()).singleElement().asString().contains("状态已变化");
        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("订单不存在：跳过，不影响同批其它单")
    void missingOrderSkipped() {
        pendingOrder(1L, "20261205-000001", false, 1);
        when(orderMapper.selectById(99L)).thenReturn(null);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        var result = service.accept(OPERATOR, List.of(99L, 1L), false);

        assertThat(result.accepted()).containsExactly("20261205-000001");
        assertThat(result.skipped()).singleElement().asString().contains("订单不存在");
    }
}
