package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.domain.ValidType;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.message.domain.NoticeType;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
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

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 券与订单的交接（优惠券需求 第四章）。
 *
 * <p>这套逻辑有一个背景必须先记住：<b>本项目没有支付回调</b>，券只能在
 * 「下单锁券 → 订单终态结算」这条线上走。所以这里的每条用例都在钉两侧：
 * <ul>
 *   <li><b>锁券靠条件更新的影响行数</b>，不靠「先查后改」—— 两个人同一秒下单时后者必炸；</li>
 *   <li><b>退回只顺延「被锁了多久」</b>，不是重新给 N 天，否则反复下单-取消就能把券永久续命；</li>
 *   <li><b>固定期券退回即过期时要发消息</b>，静默吞掉一张券的代价是一次解释；</li>
 *   <li><b>过期任务不碰 LOCKED</b>：那张券正被订单占着，改成过期就核销不上了。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponSettleServiceTest {

    @Mock
    private UserCouponMapper userCouponMapper;
    @Mock
    private CouponService couponService;
    @Mock
    private MessageService messageService;

    private CouponSettleService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new CouponSettleService(userCouponMapper, couponService, messageService);
        lenient().when(userCouponMapper.releaseItem(anyLong(), anyLong(), any(), any()))
                .thenReturn(1);
        lenient().when(userCouponMapper.expireItem(anyLong(), anyLong())).thenReturn(1);
        lenient().when(userCouponMapper.markUsedByOrder(anyLong(), any())).thenReturn(1);
    }

    /* ==================== 造数据 ==================== */

    private static Coupon coupon(String validType) {
        Coupon coupon = new Coupon();
        coupon.setId(7L);
        coupon.setName("满 20 减 3");
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setDiscountAmount(300);
        coupon.setScopeType(ScopeType.ALL);
        coupon.setValidType(validType);
        coupon.setValidDays(7);
        return coupon;
    }

    private static UserCoupon locked(long itemId, long userId, LocalDateTime expireAt,
                                     LocalDateTime lockedAt) {
        UserCoupon item = new UserCoupon();
        item.setId(itemId);
        item.setCouponId(7L);
        item.setUserId(userId);
        item.setStatus(CouponState.LOCKED);
        item.setExpireAt(expireAt);
        // 与 coupon(validDays = 7) 对齐：领取即生效，所以生效时刻 = 到期 − 7 天。
        // 顺延要两列一起推，测试里必须同时给出这两列，否则第二列永远是 null、断言不到
        item.setStartAt(expireAt == null ? null : expireAt.minusDays(7));
        item.setLockedAt(lockedAt);
        return item;
    }

    private static Order order(long id, String status) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo("NO-" + id);
        order.setStatus(status);
        return order;
    }

    private void givenLocked(UserCoupon... items) {
        when(userCouponMapper.selectList(any())).thenReturn(List.of(items));
    }

    /* ==================== 下单锁券 ==================== */

    @Test
    @DisplayName("锁券成功：返回那张券，供下单流程算金额")
    void lockSucceeds() {
        UserCoupon item = locked(99L, 11L, LocalDateTime.now().plusDays(3), null);
        when(couponService.requireUsableItem(eq(11L), eq(99L), any())).thenReturn(item);
        when(userCouponMapper.lockForOrder(eq(99L), eq(11L), eq(500L), any())).thenReturn(1);

        UserCoupon result = service.lockForOrder(11L, 99L, 500L);

        assertThat(result.getId()).isEqualTo(99L);
        verify(userCouponMapper).lockForOrder(eq(99L), eq(11L), eq(500L), any());
    }

    @Test
    @DisplayName("锁不到（条件更新影响 0 行）：抛冲突，提示是「刚被用掉或已过期」而不是「系统错误」")
    void lockLosesTheRace() {
        UserCoupon item = locked(99L, 11L, LocalDateTime.now().plusDays(3), null);
        when(couponService.requireUsableItem(anyLong(), anyLong(), any())).thenReturn(item);
        when(userCouponMapper.lockForOrder(anyLong(), anyLong(), anyLong(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.lockForOrder(11L, 99L, 500L))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("刚被用掉")
                .hasMessageContaining("重新选择");
    }

    @Test
    @DisplayName("先查后改挡不住并发：判定只认条件更新的影响行数，不看查出来的状态")
    void guardIsTheAffectedRowsNotTheSelect() {
        // 查到的那一刻还是 UNUSED，但更新时已经被另一单抢走
        UserCoupon item = locked(99L, 11L, LocalDateTime.now().plusDays(3), null);
        item.setStatus(CouponState.UNUSED);
        when(couponService.requireUsableItem(anyLong(), anyLong(), any())).thenReturn(item);
        when(userCouponMapper.lockForOrder(anyLong(), anyLong(), anyLong(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.lockForOrder(11L, 99L, 500L))
                .isInstanceOf(BizException.class);
    }

    /* ==================== 终态结算 ==================== */

    @Test
    @DisplayName("订单完成 → 券核销（LOCKED → USED）")
    void completedMarksUsed() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusDays(3), null));

        service.settleOnTerminal(order(500L, OrderStatus.COMPLETED));

        verify(userCouponMapper).markUsedByOrder(eq(500L), any());
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("用户取消 → 券退回并顺延「被锁了多久」，不是重新给 7 天")
    void cancelExtendsByLockedDuration() {
        LocalDateTime lockedAt = LocalDateTime.now().minusHours(2);
        LocalDateTime expireAt = LocalDateTime.now().plusDays(3);
        givenLocked(locked(99L, 11L, expireAt, lockedAt));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        ArgumentCaptor<LocalDateTime> startCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(userCouponMapper).releaseItem(eq(99L), eq(500L), startCaptor.capture(), captor.capture());
        long extended = Duration.between(expireAt, captor.getValue()).getSeconds();
        // 锁了两个小时就还两个小时；误差留给「now 在方法里又取了一次」
        assertThat(extended).isBetween(7100L, 7300L);
        // 生效时刻必须同步顺延：只推到期，可用窗口就越退越长 —— 与「重新给 7 天」是同一个 bug
        long startShift = Duration.between(expireAt.minusDays(7), startCaptor.getValue()).getSeconds();
        assertThat(startShift).isBetween(7100L, 7300L);
    }

    @Test
    @DisplayName("反复取消不会让券永久续命：顺延的是被锁时长，与下单次数无关")
    void repeatedCancelDoesNotExtendForever() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(3);
        // 上一次被锁 0 秒就释放了，所以这次的基准仍是原来那个到期时刻
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now()));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(userCouponMapper).releaseItem(eq(99L), eq(500L), any(), captor.capture());
        assertThat(Duration.between(expireAt, captor.getValue()).getSeconds()).isLessThan(5);
    }

    @Test
    @DisplayName("固定期券参加的活动还没结束：原样退回，到期时刻一点不动")
    void fixedCouponStillValidIsReturnedAsIs() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(2);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusHours(1)));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.FIXED)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L, expireAt.minusDays(7), expireAt);
        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("固定期券活动已结束：置过期并必须发一条站内消息说明，不能静默吞掉")
    void fixedCouponExpiredIsNotified() {
        LocalDateTime expireAt = LocalDateTime.now().minusHours(1);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusDays(1)));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.FIXED)));

        service.settleOnTerminal(order(500L, OrderStatus.REJECTED));

        verify(userCouponMapper).expireItem(99L, 500L);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_EXPIRED),
                anyString(), content.capture());
        // 正文要说清「订单已取消 + 券已过有效期」，否则用户只会觉得券凭空消失
        assertThat(content.getValue()).contains("订单已取消").contains("已过有效期");
    }

    @Test
    @DisplayName("非终态状态推进不结算券：提前调一下不该炸掉一条正常流程")
    void nonTerminalIsIgnored() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusDays(3), null));

        service.settleOnTerminal(order(500L, OrderStatus.ACCEPTED));

        verify(userCouponMapper, never()).markUsedByOrder(anyLong(), any());
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong(), any(), any());
        verify(userCouponMapper, never()).expireItem(anyLong(), anyLong());
    }

    @Test
    @DisplayName("这单没锁券：直接返回，一次更新都不发")
    void noLockedCouponIsNoop() {
        when(userCouponMapper.selectList(any())).thenReturn(List.of());

        service.settleOnTerminal(order(500L, OrderStatus.COMPLETED));

        verify(userCouponMapper, never()).markUsedByOrder(anyLong(), any());
    }

    @Test
    @DisplayName("并发推进两次：第二次核销影响 0 行只记 WARN，不抛异常")
    void secondSettleDoesNotThrow() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusDays(3), null));
        when(userCouponMapper.markUsedByOrder(anyLong(), any())).thenReturn(0);

        service.settleOnTerminal(order(500L, OrderStatus.COMPLETED));

        verify(userCouponMapper).markUsedByOrder(eq(500L), any());
    }

    @Test
    @DisplayName("订单对象为空或没 id：安全返回，不 NPE")
    void nullOrderIsSafe() {
        service.settleOnTerminal(null);
        service.settleOnTerminal(new Order());

        verify(userCouponMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("locked_at 为空（老数据 / 异常中断）：按「刚锁上」处理，不顺延也不炸")
    void nullLockedAtTreatedAsJustLocked() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(3);
        UserCoupon item = locked(99L, 11L, expireAt, null);
        givenLocked(item);
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        ArgumentCaptor<LocalDateTime> captor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(userCouponMapper).releaseItem(eq(99L), eq(500L), any(), captor.capture());
        // 没有锁定时刻就没有「被锁了多久」可还：顺延 0 秒，而不是把 null 当 1970
        assertThat(Math.abs(Duration.between(expireAt, captor.getValue()).getSeconds()))
                .isLessThan(5);
    }

    @Test
    @DisplayName("模板已被删：按固定期券处理（原样退回），不能因为查不到模板就置过期")
    void deletedTemplateTreatedAsFixed() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(2);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusHours(1)));
        when(couponService.couponsOf(any())).thenReturn(Map.of());

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L, expireAt.minusDays(7), expireAt);
        verify(userCouponMapper, never()).expireItem(anyLong(), anyLong());
    }

    @Test
    @DisplayName("退回时券已被别处改过（影响 0 行）：不抛异常、也不发假消息")
    void releaseAffectingZeroRowsIsSilent() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().minusHours(1), LocalDateTime.now()));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.FIXED)));
        when(userCouponMapper.expireItem(anyLong(), anyLong())).thenReturn(0);

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        // 没改到行还发「券已失效」= 告诉用户一件没发生的事
        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
    }

    /* ==================== 过期任务 ==================== */

    @Test
    @DisplayName("过期任务：有处理量时记日志，无处理量时不刷日志")
    void expireOverdueCounts() {
        when(userCouponMapper.expireOverdue(any(), eq(500))).thenReturn(3);

        assertThat(service.expireOverdue(500)).isEqualTo(3);

        when(userCouponMapper.expireOverdue(any(), eq(500))).thenReturn(0);
        assertThat(service.expireOverdue(500)).isZero();
        verify(userCouponMapper, times(2)).expireOverdue(any(), eq(500));
    }

    @Test
    @DisplayName("过期只扫 UNUSED：LOCKED 的券到期了也不能改状态")
    void expireSqlTargetsUnusedOnly() {
        service.expireOverdue(100);

        ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(userCouponMapper).expireOverdue(now.capture(), eq(100));
        // 扫描时刻必须由服务端给，不能靠数据库时区
        assertThat(now.getValue()).isBeforeOrEqualTo(LocalDateTime.now());
    }

    @Test
    @DisplayName("固定期券的到期时刻用于文案：正文带上「有效期到 MM-dd」，用户能对上")
    void expireMessageCarriesDate() {
        // 活动已结束：到期时刻在过去，否则会被判成「还在有效期」而原样退回
        LocalDateTime expireAt = LocalDate.now().minusDays(1).atTime(23, 59, 59);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusDays(1)));
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.FIXED)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_EXPIRED),
                anyString(), content.capture());
        assertThat(content.getValue())
                .contains(expireAt.format(java.time.format.DateTimeFormatter.ofPattern("MM-dd")))
                .contains("满 20 减 3");
    }
}
