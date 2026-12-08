package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 接释放单时的份数读写（v3.86）。
 *
 * <p>两个方向都要钉住：
 * <ul>
 *   <li>读剩余：不限量返回 {@code null}（前端据此判断「永不超卖」），菜单行不存在返回 0；</li>
 *   <li>占份：没确认超卖时按限量校验且失败即 409，确认过则强制累加、允许超过限量。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceReoccupyTest {

    private static final long COMBO = 11L;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 6);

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

    private Order order(int qty) {
        Order order = new Order();
        order.setId(1L);
        order.setOrderNo("20261205-000001");
        order.setServeDate(DATE);
        order.setItems(List.of(new OrderItem(COMBO, "卤肉饭", 3000, qty, List.of(), List.of())));
        return order;
    }

    private DailyMenu menu(Integer limit, Integer sold) {
        DailyMenu menu = new DailyMenu();
        menu.setServeDate(DATE);
        menu.setComboId(COMBO);
        menu.setLimitQty(limit);
        menu.setSoldQty(sold);
        return menu;
    }

    @Test
    @DisplayName("剩余份数 = 限量 − 已售")
    void remainSubtractsSold() {
        when(menuMapper.selectOne(any(Wrapper.class))).thenReturn(menu(10, 7));

        assertThat(service.remainQty(DATE, COMBO)).isEqualTo(3);
    }

    @Test
    @DisplayName("已售超过限量（此前超卖过）：剩余按 0 算，不出负数")
    void remainNeverNegative() {
        when(menuMapper.selectOne(any(Wrapper.class))).thenReturn(menu(10, 12));

        assertThat(service.remainQty(DATE, COMBO)).isZero();
    }

    @Test
    @DisplayName("不限量：剩余返回 null，调用方据此跳过超卖判断")
    void remainNullWhenUnlimited() {
        when(menuMapper.selectOne(any(Wrapper.class))).thenReturn(menu(null, 99));

        assertThat(service.remainQty(DATE, COMBO)).isNull();
    }

    @Test
    @DisplayName("菜单行不存在：剩余按 0 算（也占不到份）")
    void remainZeroWhenMenuMissing() {
        when(menuMapper.selectOne(any(Wrapper.class))).thenReturn(null);

        assertThat(service.remainQty(DATE, COMBO)).isZero();
    }

    @Test
    @DisplayName("没确认超卖：走带限量校验的占份，占不到抛 409")
    void reoccupyWithoutOversellChecksLimit() {
        when(menuMapper.occupy(DATE, COMBO, 2)).thenReturn(0);

        assertThatThrownBy(() -> service.reoccupyStock(order(2), false))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("刚被其他订单买走");
        verify(menuMapper, org.mockito.Mockito.never()).occupyForced(any(), any(), anyInt());
    }

    @Test
    @DisplayName("确认超卖：强制累加，不再校验限量")
    void reoccupyWithOversellForces() {
        when(menuMapper.occupyForced(DATE, COMBO, 2)).thenReturn(1);

        service.reoccupyStock(order(2), true);

        verify(menuMapper).occupyForced(eq(DATE), eq(COMBO), eq(2));
    }

    @Test
    @DisplayName("确认超卖但菜单行已不存在：记 WARN，不阻断接单")
    void reoccupyForcedMissingMenuDoesNotFail() {
        when(menuMapper.occupyForced(DATE, COMBO, 2)).thenReturn(0);

        assertThatCode(() -> service.reoccupyStock(order(2), true)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("份数为 0 的明细：跳过，不产生一次无意义的 UPDATE")
    void zeroQtyItemSkipped() {
        service.reoccupyStock(order(0), false);

        verify(menuMapper, org.mockito.Mockito.never()).occupy(any(), any(), anyInt());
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
