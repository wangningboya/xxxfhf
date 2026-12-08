package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderQuery;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「每人每天最多几单」的拦截（v3.87）。
 *
 * <p>钉四件事：
 * <ul>
 *   <li>达到上限时在**建明细之前**就拒，不查菜单、不占份；</li>
 *   <li>未达上限不误伤（继续走后面的校验）；</li>
 *   <li>库里是 0 这种脏值时按 1 生效，文案不出现「最多 0 单」；</li>
 *   <li>代客下单与重复提交（同 requestId）都不走这道闸。</li>
 * </ul>
 *
 * <p>计数口径本身（哪些状态算一单）在 {@link #countStatusesAreStockHoldingOnly()} 里直接断言常量，
 * 不依赖 SQL 文本 —— MyBatis-Plus 的 in 参数是懒填充的，断言参数槽位既脆弱又容易误判。
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceDailyLimitTest {

    private static final long USER = 7L;
    private static final long COMBO = 11L;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 7);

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
    }

    /** 只走「自助下单、明天那顿」这一条路；明细留空，让未超限的用例在明细校验处停下 */
    private OrderService.CreateCommand cmd(List<OrderService.ItemInput> items, String requestId) {
        return new OrderService.CreateCommand(null, "pickup", null, "11:00-11:30", null,
                items, requestId, null);
    }

    private List<OrderService.ItemInput> oneItem() {
        return List.of(new OrderService.ItemInput(COMBO, 1, List.of()));
    }

    private void stubTomorrow() {
        when(clock.tomorrow()).thenReturn(DATE);
        when(clock.isCutoff(DATE)).thenReturn(false);
        when(clock.isClosed(DATE)).thenReturn(false);
    }

    @Test
    @DisplayName("已下 3 单：第 4 单在明细校验之前就被拒，不查菜单也不占份")
    void fourthOrderIsRejectedBeforeBuildingItems() {
        stubTomorrow();
        when(configService.getPositiveInt(eq(ConfigKey.USER_DAILY_ORDER_LIMIT), anyInt())).thenReturn(3);
        when(orderMapper.selectCount(any(Wrapper.class))).thenReturn(3L);

        assertThatThrownBy(() -> service.create(USER, cmd(oneItem(), null)))
                .isInstanceOf(BizException.class)
                .hasMessage("每人每天最多 3 单，当前已下 3 单");

        // 拦在建明细之前：菜单没查、份数没占 —— 这两件事做了就是白占一次库存
        verify(menuMapper, never()).selectList(any());
        verify(menuMapper, never()).occupy(any(), any(), anyInt());
    }

    @Test
    @DisplayName("已下 2 单：不拦，继续走到明细校验（证明放行路径没被误伤）")
    void underLimitPassesThrough() {
        stubTomorrow();
        when(configService.getPositiveInt(eq(ConfigKey.USER_DAILY_ORDER_LIMIT), anyInt())).thenReturn(3);
        when(orderMapper.selectCount(any(Wrapper.class))).thenReturn(2L);

        // 明细为空 → 由 buildItems 抛出。能走到这里就说明没被单数闸挡住
        assertThatThrownBy(() -> service.create(USER, cmd(null, null)))
                .isInstanceOf(BizException.class)
                .hasMessage("请先选择盒饭");
    }

    @Test
    @DisplayName("库里配成 0：读取侧夹到 1，第 2 单被拒，文案不出现「最多 0 单」")
    void dirtyZeroFallsBackToOne() {
        stubTomorrow();
        // getPositiveInt 的夹紧行为由 ConfigService 保证，这里模拟它已经返回 1
        when(configService.getPositiveInt(eq(ConfigKey.USER_DAILY_ORDER_LIMIT), anyInt())).thenReturn(1);
        when(orderMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        assertThatThrownBy(() -> service.create(USER, cmd(oneItem(), null)))
                .isInstanceOf(BizException.class)
                .hasMessage("每人每天最多 1 单，当前已下 1 单")
                .hasMessageNotContaining("最多 0 单");
    }

    @Test
    @DisplayName("代客下单：完全不计单数，一次都不查")
    void proxyOrderSkipsDailyLimit() {
        when(clock.tomorrow()).thenReturn(DATE);
        when(clock.isClosed(DATE)).thenReturn(false);
        // 代客下单 skipCutoff = true，所以不 stub isCutoff（严格桩会报未使用）

        // 明细为空 → 由 buildItems 抛出，说明已经越过单数闸继续往下走
        assertThatThrownBy(() -> service.createForUser(USER, cmd(null, null), false))
                .isInstanceOf(BizException.class)
                .hasMessage("请先选择盒饭");

        verify(orderMapper, never()).selectCount(any());
    }

    @Test
    @DisplayName("同一 requestId 重复提交：返回原单，不查单数（否则会被自己刚下的单挤掉）")
    void duplicateRequestIdReturnsExistingOrder() {
        Order existing = new Order();
        existing.setId(9L);
        existing.setUserId(USER);
        existing.setOrderNo("20261207-000001");
        existing.setServeDate(DATE);
        existing.setDeliveryType(OrderStatus.TYPE_PICKUP);
        existing.setStatus(OrderStatus.PENDING_ACCEPT);
        existing.setPayStatus(PayStatus.UNPAID);
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(existing));

        OrderService.OrderView view = service.create(USER, cmd(oneItem(), "req-dup"));

        assertThat(view.orderId()).isEqualTo(9L);
        verify(orderMapper, never()).selectCount(any());
        // 幂等命中就直接返回，日期校验都不该跑
        verify(clock, never()).tomorrow();
    }

    @Test
    @DisplayName("计数口径只含占份状态：取消与拒单不占名额")
    void countStatusesAreStockHoldingOnly() {
        assertThat(OrderQuery.DAILY_COUNT_STATUSES)
                .containsExactlyInAnyOrder(OrderStatus.PENDING_ACCEPT, OrderStatus.ACCEPTED,
                        OrderStatus.READY, OrderStatus.COMPLETED)
                .doesNotContain(OrderStatus.CANCELLED, OrderStatus.REJECTED);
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
