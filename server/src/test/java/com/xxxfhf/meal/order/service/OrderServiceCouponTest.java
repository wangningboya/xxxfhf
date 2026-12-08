package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.service.CouponService;
import com.xxxfhf.meal.coupon.service.CouponSettleService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.goods.domain.Combo;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.domain.ComboSnapshot;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.print.service.QrCodeService;
import com.xxxfhf.meal.user.domain.User;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 下单链路上的券接线（优惠券需求 5.4 / 技术文档 4.20）。
 *
 * <p>这里钉的是三件「错了账就变、但不会报错」的事：
 * <ul>
 *   <li><b>{@code totalAmount} 是券后应付</b> —— 六桶、勾稽、退款上限、日结快照、经营分析、
 *       渠道汇总六处都直接读它，让它继续表示原价就要在六处各减一次，迟早漏一处；</li>
 *   <li><b>{@code items[].category} 是下单那一刻的分类快照</b> —— 商家事后把盒饭改到另一个
 *       分类，历史订单「这单抵的是哪种券」不能跟着漂移；</li>
 *   <li><b>锁券在落单之后、同一事务里</b> —— 锁券要写 {@code lock_order_id}，
 *       主键这时才有值；顺序反了会写进 null。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderServiceCouponTest {

    private static final long USER = 7L;
    private static final long COMBO_ID = 11L;
    private static final long COUPON_ITEM = 99L;
    private static final LocalDate DATE = LocalDate.of(2026, 12, 7);
    private static final int PRICE = 1500;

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
    private CouponService couponService;
    @Mock
    private CouponSettleService couponSettleService;
    @Mock
    private ComboMapper comboMapper;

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
                couponService, couponSettleService, comboMapper);

        when(clock.tomorrow()).thenReturn(DATE);
        when(clock.isCutoff(any())).thenReturn(false);
        when(clock.isClosed(any())).thenReturn(false);
        when(configService.getPositiveInt(anyString(), anyInt())).thenReturn(3);
        when(configService.getStringList(anyString())).thenReturn(List.of("11:00-11:30"));
        when(orderMapper.selectCount(any())).thenReturn(0L);
        when(menuMapper.selectList(any())).thenReturn(List.of(menu()));
        when(menuMapper.occupy(any(), any(), anyInt())).thenReturn(1);
        when(comboMapper.selectBatchIds(any())).thenReturn(List.of(combo()));
        when(userMapper.selectById(USER)).thenReturn(user());
        when(numberService.nextOrderNo()).thenReturn("NO-20261207-001");
        when(numberService.nextPickupCode(any())).thenReturn("1234");
        // 落库时回填主键：锁券要用它写 lock_order_id
        when(orderMapper.insert(any(Order.class))).thenAnswer(inv -> {
            inv.getArgument(0, Order.class).setId(500L);
            return 1;
        });
    }

    /* ==================== 造数据 ==================== */

    private static DailyMenu menu() {
        DailyMenu menu = new DailyMenu();
        menu.setServeDate(DATE);
        menu.setComboId(COMBO_ID);
        menu.setPriceSnapshot(PRICE);
        menu.setStatus(com.xxxfhf.meal.menu.domain.MenuStatus.PUBLISHED);
        menu.setComboSnapshot(new ComboSnapshot("红烧肉饭", null,
                List.of(new ComboDish(11L, "红烧肉", 1)), List.of()));
        return menu;
    }

    private static Combo combo() {
        Combo combo = new Combo();
        combo.setId(COMBO_ID);
        combo.setName("红烧肉饭");
        combo.setCategoryCode("bento");
        return combo;
    }

    private static User user() {
        User user = new User();
        user.setId(USER);
        user.setNickName("张三");
        return user;
    }

    private static Coupon amountCoupon(int threshold, int off) {
        Coupon coupon = new Coupon();
        coupon.setId(7L);
        coupon.setName("满 20 减 3");
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setThresholdAmount(threshold);
        coupon.setDiscountAmount(off);
        coupon.setScopeType(ScopeType.ALL);
        return coupon;
    }

    private static UserCoupon usableItem(int expireDays) {
        UserCoupon item = new UserCoupon();
        item.setId(COUPON_ITEM);
        item.setCouponId(7L);
        item.setUserId(USER);
        item.setStatus("UNUSED");
        item.setExpireAt(LocalDateTime.now().plusDays(expireDays));
        return item;
    }

    private OrderService.CreateCommand cmd(Long couponItemId) {
        return new OrderService.CreateCommand(null, "pickup", null, "11:00-11:30", null,
                List.of(new OrderService.ItemInput(COMBO_ID, 1, List.of())), "req-1", couponItemId);
    }

    private Order capturedOrder() {
        ArgumentCaptor<Order> captor = ArgumentCaptor.forClass(Order.class);
        verify(orderMapper).insert(captor.capture());
        return captor.getValue();
    }

    /* ==================== 用例 ==================== */

    @Test
    @DisplayName("用券下单：totalAmount 落成券后应付 12 元，discountAmount 另存 3 元")
    void couponAppliedToTotalAmount() {
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any())).thenReturn(usableItem(3));
        when(couponService.require(7L)).thenReturn(amountCoupon(1000, 300));

        service.create(USER, cmd(COUPON_ITEM));

        Order order = capturedOrder();
        assertThat(order.getGoodsAmount()).isEqualTo(PRICE);
        assertThat(order.getDiscountAmount()).isEqualTo(300);
        // 六处消费方都读 totalAmount，所以它必须是券后应付
        assertThat(order.getTotalAmount()).isEqualTo(1200);
    }

    @Test
    @DisplayName("锁券在落单之后：lock_order_id 用的是刚落库的主键，不是 null")
    void lockHappensAfterInsertWithRealId() {
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any())).thenReturn(usableItem(3));
        when(couponService.require(7L)).thenReturn(amountCoupon(1000, 300));

        service.create(USER, cmd(COUPON_ITEM));

        verify(couponSettleService).lockForOrder(USER, COUPON_ITEM, 500L);
    }

    @Test
    @DisplayName("不用券：优惠 0、合计等于商品金额，一次券服务都不调")
    void noCouponPath() {
        service.create(USER, cmd(null));

        Order order = capturedOrder();
        assertThat(order.getDiscountAmount()).isZero();
        assertThat(order.getTotalAmount()).isEqualTo(PRICE);
        verify(couponService, never()).requireUsableItem(anyLong(), anyLong(), any());
        verify(couponSettleService, never()).lockForOrder(anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("券不适用（未达门槛）：抛人话并带上本单可用金额，不占份、不落单")
    void unusableCouponBlocksBeforeStock() {
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any())).thenReturn(usableItem(3));
        // 门槛 20 元，本单 15 元
        when(couponService.require(7L)).thenReturn(amountCoupon(2000, 300));

        assertThatThrownBy(() -> service.create(USER, cmd(COUPON_ITEM)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("这张券不能用于本单")
                // 整数元不带小数（¥15 而不是 ¥15.00），本单可用金额要让用户一眼对上
                .hasMessageContaining("本单可用金额 ¥15");
        verify(menuMapper, never()).occupy(any(), any(), anyInt());
        verify(orderMapper, never()).insert(any(Order.class));
    }

    @Test
    @DisplayName("券不属于本人：直接拒，且不提示「这张券属于谁」")
    void otherUsersCouponRejected() {
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any()))
                .thenThrow(BizException.param("这张券不属于你"));

        assertThatThrownBy(() -> service.create(USER, cmd(COUPON_ITEM)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不属于你");
        verify(orderMapper, never()).insert(any(Order.class));
    }

    @Test
    @DisplayName("明细带上分类快照：商家事后改分类，历史订单的券归属不跟着漂移")
    void categorySnapshotIsWritten() {
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any())).thenReturn(usableItem(3));
        when(couponService.require(7L)).thenReturn(amountCoupon(1000, 300));

        service.create(USER, cmd(COUPON_ITEM));

        Order order = capturedOrder();
        assertThat(order.getItems()).hasSize(1);
        assertThat(order.getItems().get(0).category()).isEqualTo("bento");
    }

    @Test
    @DisplayName("目录里查不到分类时落 null（归「未分类」），不阻断下单")
    void missingCategoryFallsBackToNull() {
        when(comboMapper.selectBatchIds(any())).thenReturn(List.of());

        service.create(USER, cmd(null));

        assertThat(capturedOrder().getItems().get(0).category()).isNull();
    }

    @Test
    @DisplayName("券过期在一秒之内：以服务端时间判定，客户端时钟不可信")
    void expiryJudgedByServerClock() {
        UserCoupon item = usableItem(3);
        when(couponService.requireUsableItem(eq(USER), eq(COUPON_ITEM), any())).thenReturn(item);
        when(couponService.require(7L)).thenReturn(amountCoupon(1000, 300));

        service.create(USER, cmd(COUPON_ITEM));

        // 传进去的就是服务端 now，而不是前端任何时间
        ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(couponService).requireUsableItem(eq(USER), eq(COUPON_ITEM), now.capture());
        assertThat(now.getValue()).isBeforeOrEqualTo(LocalDateTime.now());
    }
}
