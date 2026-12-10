package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigKey;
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

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * 付款时限的下发口径（`F-D14` / 技术文档 4.21.2）。
 *
 * <p>这条规则的价值全在**「什么时候不给值」**上：给了不该给的，页面会对一张份数
 * 早已释放、或者已被接单只是没付钱的单说「请在 X 前付款」，而且不会报错。
 * 所以四个分支逐个钉住。
 */
@ExtendWith(MockitoExtension.class)
class OrderServicePayDeadlineTest {

    /** 下单时刻：故意带秒，验证 +N 分钟是按秒精度的加法，不是取整到分钟 */
    private static final LocalDateTime CREATED_AT = LocalDateTime.of(2026, 12, 10, 11, 20, 30);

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
    private ComboMapper comboMapper;

    /** 提成字段而不是内联 mock(...)：toView 会问券名，签名变化时这里才看得见 */
    private final CouponService couponService = mock(CouponService.class);
    private final CouponSettleService couponSettleService = mock(CouponSettleService.class);

    private OrderService service;

    @BeforeAll
    static void initTableInfo() {
        // 纯单元测试没有 MyBatis 上下文，lambda 列名需要先有实体列缓存
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderService(orderMapper, menuMapper, addressService, userMapper, clock,
                configService, numberService, accessGuard, notifyService, dictService,
                statusLogService, contentSecurity, qrCodeService, snapshotService, auditService,
                couponService, couponSettleService, comboMapper);
        // toView 会给标签取字典；返回 null 也能过，但显式给个值更接近真实
        lenient().when(dictService.label(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(2));
        lenient().when(dictService.tagType(anyString(), anyString())).thenReturn("info");
    }

    private Order order(String status, String payStatus, boolean stockReleased) {
        Order order = new Order();
        order.setId(1L);
        order.setOrderNo("20261210-000001");
        order.setUserId(2L);
        order.setServeDate(CREATED_AT.toLocalDate().plusDays(1));
        order.setDeliveryType("pickup");
        order.setStatus(status);
        order.setPayStatus(payStatus);
        order.setStockReleased(stockReleased);
        order.setTotalAmount(1800);
        order.setGoodsAmount(1800);
        order.setSpecAmount(0);
        order.setDeliveryFee(0);
        order.setItems(List.of());
        order.setCreatedAt(CREATED_AT);
        return order;
    }

    @Test
    @DisplayName("待接单 + 未付款 + 份数未释放：给值，等于下单时刻 + 释放分钟数")
    void givesDeadlineWhileStillReleasable() {
        lenient().when(configService.getInt(eq(ConfigKey.PREPAY_RELEASE_MINUTES), anyInt()))
                .thenReturn(30);

        OrderService.OrderView view = service.toView(
                order(OrderStatus.PENDING_ACCEPT, PayStatus.UNPAID, false));

        // 秒必须原样保留：取整到分钟会让 30 分钟变成 29 分 30 秒
        assertThat(view.payDeadline()).isEqualTo(LocalDateTime.of(2026, 12, 10, 11, 50, 30));
    }

    @Test
    @DisplayName("后台把 30 分钟改成 10：同一个下单时刻，时限跟着变（这就是不落库的理由）")
    void followsCurrentConfig() {
        lenient().when(configService.getInt(eq(ConfigKey.PREPAY_RELEASE_MINUTES), anyInt()))
                .thenReturn(10);

        OrderService.OrderView view = service.toView(
                order(OrderStatus.PENDING_ACCEPT, PayStatus.UNPAID, false));

        assertThat(view.payDeadline()).isEqualTo(LocalDateTime.of(2026, 12, 10, 11, 30, 30));
    }

    @Test
    @DisplayName("份数已释放：不给值 —— 再说「请在 X 前付款」是骗人，由「付款已超时」负责")
    void noDeadlineWhenStockReleased() {
        OrderService.OrderView view = service.toView(
                order(OrderStatus.PENDING_ACCEPT, PayStatus.UNPAID, true));

        assertThat(view.payDeadline()).isNull();
    }

    @Test
    @DisplayName("已接单但没付款：不给值 —— 那是欠款不是时限，份数不会再释放")
    void noDeadlineWhenAccepted() {
        OrderService.OrderView view = service.toView(
                order(OrderStatus.ACCEPTED, PayStatus.UNPAID, false));

        assertThat(view.payDeadline()).isNull();
    }

    @Test
    @DisplayName("用户已声称付款：不给值 —— 他点过按钮，份数不会再被释放")
    void noDeadlineWhenClaimed() {
        OrderService.OrderView view = service.toView(
                order(OrderStatus.PENDING_ACCEPT, PayStatus.CLAIMED, false));

        assertThat(view.payDeadline()).isNull();
    }

    @Test
    @DisplayName("已收款：不给值")
    void noDeadlineWhenPaid() {
        OrderService.OrderView view = service.toView(
                order(OrderStatus.PENDING_ACCEPT, PayStatus.PAID, false));

        assertThat(view.payDeadline()).isNull();
    }
}
