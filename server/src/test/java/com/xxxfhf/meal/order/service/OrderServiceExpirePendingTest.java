package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.coupon.service.CouponService;
import com.xxxfhf.meal.coupon.service.CouponSettleService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 供餐日已过的系统关单（{@code expirePending}，券结算的第 4 个入口）。
 *
 * <p>这个方法原来一条用例都没有，而它有两件事必须同时成立：
 * <ul>
 *   <li><b>只关「供餐日 &lt; 今天且仍是待接单」</b> —— 供餐日当天全天都允许商家补接单，
 *       0 点刚过就关会把当天要送的餐全废掉；</li>
 *   <li><b>关单必须结算券</b> —— 与用户取消同一条规则，漏了用户那张券永久「使用中」。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderServiceExpirePendingTest {

    private static final long ORDER_ID = 1L;
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 8);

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
    @Mock
    private CouponSettleService couponSettleService;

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
                org.mockito.Mockito.mock(CouponService.class), couponSettleService,
                comboMapperStub());

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261207-000001");
        order.setUserId(2L);
        order.setServeDate(TODAY.minusDays(1));
        order.setDeliveryType("pickup");
        order.setStatus(OrderStatus.PENDING_ACCEPT);
        order.setPayStatus(PayStatus.UNPAID);
        order.setTotalAmount(1800);

        when(clock.today()).thenReturn(TODAY);
        lenient().when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        lenient().when(orderMapper.update(isNull(), any())).thenReturn(1);
    }

    @Test
    @DisplayName("供餐日已过且未接单：关单、释放份数、转待退款，并且必须结算券")
    void closesAndSettlesCoupon() {
        assertThat(service.expirePending(ORDER_ID)).isTrue();

        verify(couponSettleService).settleOnTerminal(any());
        verify(notifyService).orderExpired(any());
    }

    @Test
    @DisplayName("供餐日就是今天：不关 —— 当天全天都允许商家补接单")
    void serveDateTodayIsNotClosed() {
        order.setServeDate(TODAY);

        assertThat(service.expirePending(ORDER_ID)).isFalse();

        verify(couponSettleService, never()).settleOnTerminal(any());
    }

    @Test
    @DisplayName("状态已不是待接单（被商家接走了）：不关，券也不能顺手结掉")
    void acceptedOrderIsNotClosed() {
        order.setStatus(OrderStatus.ACCEPTED);

        assertThat(service.expirePending(ORDER_ID)).isFalse();

        verify(couponSettleService, never()).settleOnTerminal(any());
    }

    private static ComboMapper comboMapperStub() {
        ComboMapper mapper = org.mockito.Mockito.mock(ComboMapper.class);
        org.mockito.Mockito.lenient()
                .when(mapper.selectBatchIds(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Collections.emptyList());
        return mapper;
    }
}
