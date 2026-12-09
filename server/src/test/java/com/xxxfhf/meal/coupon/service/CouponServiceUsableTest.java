package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.mapper.CouponMapper;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.order.domain.OrderItem;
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
import com.xxxfhf.meal.order.mapper.OrderMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 确认页的「可用 / 不可用」券列表（优惠券需求 6.1）。
 *
 * <p>这一页的设计初衷写在这里，防止后来人「优化」掉不可用券：
 * 只返回可用券，用户会以为系统吞了他的券；只把按钮置灰，他不知道差在哪。
 * 所以不可用的**必须返回并写清原因**。
 *
 * <p>另一条更关键：试算必须调 {@link CouponCalc}，与下单**同一个方法**。
 * 两边各算一次，就是「页面减 3 元、提交后减 2 元」这类投诉的唯一来源。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponServiceUsableTest {

    private static final long USER = 7L;
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 8, 10, 0);

    @Mock
    private CouponMapper couponMapper;
    @Mock
    private UserCouponMapper userCouponMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private DictService dictService;
    @Mock
    private AuditService auditService;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private MessageService messageService;

    private CouponService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Coupon.class);
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new CouponService(couponMapper, userCouponMapper, userMapper,
                orderMapper, dictService, auditService, messageService);
        lenient().when(dictService.label(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
    }

    /* ==================== 造数据 ==================== */

    private static Coupon coupon(long id, String name, int threshold, int off) {
        Coupon coupon = new Coupon();
        coupon.setId(id);
        coupon.setName(name);
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setThresholdAmount(threshold);
        coupon.setDiscountAmount(off);
        coupon.setScopeType(ScopeType.ALL);
        return coupon;
    }

    private static UserCoupon item(long id, long couponId, String status, int expireDays) {
        UserCoupon item = new UserCoupon();
        item.setId(id);
        item.setCouponId(couponId);
        item.setUserId(USER);
        item.setStatus(status);
        item.setExpireAt(NOW.plusDays(expireDays));
        item.setReceivedAt(NOW.minusDays(1));
        return item;
    }

    private static List<OrderItem> order15() {
        return List.of(new OrderItem(11L, "红烧肉饭", 1500, 1,
                List.of(new ComboDish(11L, "红烧肉", 1)), List.of(), "bento"));
    }

    private void givenItems(UserCoupon... items) {
        when(userCouponMapper.selectList(any())).thenReturn(List.of(items));
    }

    /* ==================== 用例 ==================== */

    @Test
    @DisplayName("没有券：两个列表都空，不报错")
    void noCoupons() {
        givenItems();

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usableCount()).isZero();
        assertThat(view.bestDiscount()).isZero();
        assertThat(view.usable()).isEmpty();
        assertThat(view.unusable()).isEmpty();
    }

    @Test
    @DisplayName("可达门槛的券进「可用」，给出优惠额与抵扣基数")
    void usableCouponIsListed() {
        givenItems(item(99L, 7L, CouponState.UNUSED, 3));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usableCount()).isEqualTo(1);
        assertThat(view.bestDiscount()).isEqualTo(300);
        assertThat(view.usable().get(0).discountAmount()).isEqualTo(300);
        assertThat(view.usable().get(0).applyAmount()).isEqualTo(1500);
    }

    @Test
    @DisplayName("模板已停发，用户手上那张券照常可用：停发只管「不再发新的」（F-L02 的卖点）")
    void stoppedTemplateDoesNotAffectIssuedCoupons() {
        givenItems(item(99L, 7L, CouponState.UNUSED, 3));
        Coupon stopped = coupon(7L, "满 10 减 3", 1000, 300);
        stopped.setStatus(com.xxxfhf.meal.coupon.domain.CouponStatus.STOPPED);
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(stopped));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        // 可用性判定只看 user_coupon 的状态与时刻，根本不读模板状态 —— 这一条是刻意的：
        // 强制作废已发出的券会引发投诉，「不想再发」与「把发出去的收回来」是两件事
        assertThat(view.usableCount()).isEqualTo(1);
        assertThat(view.usable().get(0).discountAmount()).isEqualTo(300);
    }

    @Test
    @DisplayName("未达门槛的券也要返回，并写清「还差多少」——只给灰按钮用户不知道差在哪")
    void belowThresholdStillListedWithShortfall() {
        givenItems(item(99L, 7L, CouponState.UNUSED, 3));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 20 减 3", 2000, 300)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usableCount()).isZero();
        assertThat(view.unusable()).hasSize(1);
        CouponService.UsableRow row = view.unusable().get(0);
        assertThat(row.usable()).isFalse();
        assertThat(row.reason()).contains("还差").contains("5");
        assertThat(row.shortfall()).isEqualTo(500);
    }

    @Test
    @DisplayName("已过期的券也列出来并说明原因，不能让它看起来像凭空消失")
    void expiredCouponIsListed() {
        givenItems(item(99L, 7L, CouponState.UNUSED, -1));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usable()).isEmpty();
        assertThat(view.unusable()).hasSize(1);
        assertThat(view.unusable().get(0).reason()).contains("过期");
    }

    @Test
    @DisplayName("使用中的券也要进不可用列表，理由写「已被一张未完成的订单占用」")
    void lockedCouponExplainsWhy() {
        givenItems(item(99L, 7L, CouponState.LOCKED, 3));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usable()).isEmpty();
        assertThat(view.unusable()).hasSize(1);
        assertThat(view.unusable().get(0).reason()).contains("使用中").contains("占用");
    }

    @Test
    @DisplayName("未生效的券进不可用并写明「哪天生效」：说「已过期」会让用户以为券废了")
    void notYetEffectiveCouponIsListed() {
        UserCoupon delayed = item(99L, 7L, CouponState.UNUSED, 9);
        delayed.setStartAt(NOW.plusDays(2));
        givenItems(delayed);
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usable()).isEmpty();
        assertThat(view.unusable()).hasSize(1);
        assertThat(view.unusable().get(0).reason()).contains("才生效");
        // 未生效的不能参与「最多减 ¥X」，否则默认选中的是一张用不了的券
        assertThat(view.bestDiscount()).isZero();
    }

    @Test
    @DisplayName("我的券：未生效的留在「未使用」页签，但不计入可用张数")
    void notYetEffectiveStaysVisibleButNotCounted() {
        UserCoupon delayed = item(99L, 7L, CouponState.UNUSED, 9);
        delayed.setStartAt(NOW.plusDays(2));
        UserCoupon ready = item(98L, 7L, CouponState.UNUSED, 9);
        ready.setStartAt(NOW.minusDays(1));
        when(userCouponMapper.selectList(any())).thenReturn(List.of(delayed, ready));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        CouponService.MyCoupons view = service.mine(USER, NOW);

        // 两张都在「未使用」里 —— 藏起来用户会以为系统吞了券
        assertThat(view.unused()).hasSize(2);
        // 但只有已生效的那张算可用
        assertThat(view.availableCount()).isEqualTo(1);
        // 未生效的那张卡片要能拿到「哪天生效」，且不提示临期
        CouponService.MyCouponRow row = view.unused().stream()
                .filter(r -> !r.effective()).findFirst().orElseThrow();
        // 起点带 10:00，不是零点，所以露到分 —— HOUR 券配了 delay_days 就是这个形状。
        // 写成「12-10 生效」的话，用户 12-10 一早就看到一张下不了单的券
        assertThat(row.effectiveHint()).isEqualTo("12-10 10:00 生效");
        // 「还有几天 / 是不是今天」不由服务端算（v3.100）：只保证到期时刻原样带出去，
        // 措辞与天数都在小程序 `utils/format.js` 的 `couponExpireHint()` 一处
        assertThat(row.expireAt()).isEqualTo(NOW.plusDays(9));
    }

    @Test
    @DisplayName("到期时刻带时分秒原样返回：前端靠它区分「今天 14:30」与「明天 01:00」")
    void expireAtKeepsTimeOfDay() {
        // 12-08 10:00 看两张券：一张今天 14:30 到期，一张明天 01:00 到期。
        // 两者剩余时长差 10.5 小时，但「是不是今天」完全不同 —— 服务端若把 expire_at
        // 截断成日期（或只下发天数），前端就再也分不出来了。
        UserCoupon today = item(96L, 7L, CouponState.UNUSED, 0);
        today.setExpireAt(LocalDateTime.of(2026, 12, 8, 14, 30));
        UserCoupon tomorrow = item(97L, 7L, CouponState.UNUSED, 1);
        tomorrow.setExpireAt(LocalDateTime.of(2026, 12, 9, 1, 0));
        givenItems(today, tomorrow);
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));

        List<CouponService.MyCouponRow> rows = service.mine(USER, NOW).unused();

        assertThat(rows).extracting(CouponService.MyCouponRow::expireAt)
                .containsExactlyInAnyOrder(
                        LocalDateTime.of(2026, 12, 8, 14, 30),
                        LocalDateTime.of(2026, 12, 9, 1, 0));
    }

    @Test
    @DisplayName("未生效的券不能下单：给出生效日期，不是一句「操作失败」")
    void notYetEffectiveCannotBeLocked() {
        UserCoupon delayed = item(99L, 7L, CouponState.UNUSED, 9);
        delayed.setUserId(USER);
        delayed.setStartAt(NOW.plusDays(2));
        when(userCouponMapper.selectById(99L)).thenReturn(delayed);

        assertThatThrownBy(() -> service.requireUsableItem(USER, 99L, NOW))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("才生效");
    }

    @Test
    @DisplayName("多张可用时 bestDiscount 取最大的一张，供前端默认帮用户选上")
    void bestDiscountIsTheLargest() {
        givenItems(item(99L, 7L, CouponState.UNUSED, 3),
                item(98L, 8L, CouponState.UNUSED, 5));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(
                coupon(7L, "满 10 减 3", 1000, 300),
                coupon(8L, "满 10 减 5", 1000, 500)));

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usableCount()).isEqualTo(2);
        assertThat(view.bestDiscount()).isEqualTo(500);
    }

    @Test
    @DisplayName("券模板被删（历史脏数据）：跳过而不是 NPE，页面照常打开")
    void missingTemplateIsSkipped() {
        givenItems(item(99L, 7L, CouponState.UNUSED, 3));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of());

        CouponService.UsableCoupons view = service.usable(USER, order15(), NOW);

        assertThat(view.usableCount()).isZero();
        assertThat(view.unusable()).isEmpty();
    }

    @Test
    @DisplayName("可用券数量角标只算「未使用且在有效期内」，与列表口径一致")
    void availableCountIgnoresLockedAndExpired() {
        when(userCouponMapper.selectCount(any())).thenReturn(2L);

        assertThat(service.availableCount(USER)).isEqualTo(2);
    }

    @Test
    @DisplayName("count 返回 null（Mockito 默认）时不拆箱 NPE")
    void nullCountIsZero() {
        when(userCouponMapper.selectCount(any())).thenReturn(null);

        assertThat(service.availableCount(USER)).isZero();
    }

    @Test
    @DisplayName("「使用中」的券要带这单的订单号：核销前 used_order_id 还是空的，取的是 lock_order_id")
    void lockedCouponCarriesLockOrderNo() {
        UserCoupon locked = item(99L, 7L, CouponState.LOCKED, 9);
        locked.setLockOrderId(500L);
        when(userCouponMapper.selectList(any())).thenReturn(List.of(locked));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));
        when(orderMapper.selectBatchIds(any())).thenReturn(List.of(order(500L, "20261208123456")));

        CouponService.MyCoupons view = service.mine(USER);

        // 只写「使用中」而它又待在「未使用」页签里，用户无从判断是哪一单、券还能不能回来
        CouponService.MyCouponRow row = view.unused().get(0);
        assertThat(row.status()).isEqualTo(CouponState.LOCKED);
        assertThat(row.orderNo()).isEqualTo("20261208123456");
    }

    @Test
    @DisplayName("已使用的券取 used_order_id 的单号：核销不清 lock_order_id，两列都在时不能取错")
    void usedCouponPrefersUsedOrderNo() {
        UserCoupon used = item(98L, 7L, CouponState.USED, -1);
        used.setLockOrderId(500L);
        used.setUsedOrderId(600L);
        used.setUsedAt(NOW.minusHours(2));
        when(userCouponMapper.selectList(any())).thenReturn(List.of(used));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon(7L, "满 10 减 3", 1000, 300)));
        when(orderMapper.selectBatchIds(any())).thenReturn(List.of(
                order(500L, "20261208000001"), order(600L, "20261208666666")));

        CouponService.MyCoupons view = service.mine(USER);

        assertThat(view.used().get(0).orderNo()).isEqualTo("20261208666666");
    }

    private static com.xxxfhf.meal.order.domain.Order order(long id, String orderNo) {
        com.xxxfhf.meal.order.domain.Order order = new com.xxxfhf.meal.order.domain.Order();
        order.setId(id);
        order.setOrderNo(orderNo);
        return order;
    }
}
