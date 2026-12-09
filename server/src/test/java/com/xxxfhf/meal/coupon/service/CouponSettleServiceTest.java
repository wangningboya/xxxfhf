package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.DurationUnit;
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
 *   <li><b>退回一个字节都不改有效期</b>（v3.107）：只在「过没过到期时刻」上分两支，
 *       不按锁了多久顺延 —— 否则反复下单-取消就是给一张券无限续命；</li>
 *   <li><b>退回这条路不发消息</b>：用户刚取消完，再补一条「券过期了」是二次打击。
 *       发消息只发生在自然到期那条路（{@code expireOverdue}）；</li>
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
        lenient().when(userCouponMapper.releaseItem(anyLong(), anyLong())).thenReturn(1);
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
        coupon.setDurationValue(7);
        coupon.setDurationUnit(DurationUnit.DAY);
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
        // 退回不再改这两列（v3.107），但夹具仍要给全：这两个字段是「券本来什么时候可用」的事实
        item.setStartAt(expireAt == null ? null : expireAt.minusDays(7));
        item.setLockedAt(lockedAt);
        return item;
    }

    /** 过期任务扫出来的行：只需要 id / user_id / coupon_id */
    private static UserCoupon due(long itemId, long userId) {
        UserCoupon item = new UserCoupon();
        item.setId(itemId);
        item.setCouponId(7L);
        item.setUserId(userId);
        item.setExpireAt(LocalDateTime.now().minusMinutes(5));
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
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong());
    }

    /**
     * v3.107 的核心：退回**不改有效期**。
     *
     * <p>曾经的「顺延被锁定时长」让每次取消白赚一段时间，反复下单-取消就是无限续命 ——
     * 而业内没有一家这么做（微信小店「不因退回而延长」、饿了么/美团「已过期不返还」）。
     * {@code releaseItem} 现在只收两个参数，**已经没有地方能写时刻了**。
     */
    @Test
    @DisplayName("用户取消：券原样退回，生效与到期时刻一个字节都不动")
    void cancelReturnsCouponWithoutTouchingValidity() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(3);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusHours(2)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L);
        verify(userCouponMapper, never()).expireItem(anyLong(), anyLong());
        // 退回不通知：用户刚取消完，再补一条「券过期了」是二次打击
        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("锁了 6 小时再取消，到期时刻仍是原来那个：顺延已彻底删掉")
    void cancelDoesNotExtendByLockedDuration() {
        LocalDateTime expireAt = LocalDateTime.now().plusDays(3);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusHours(6)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L);
        // 退回这条路上再也没有「写时刻」的参数 —— 想加顺延必须先改签名，改签名会让这条编译不过
        verify(userCouponMapper, times(1)).releaseItem(anyLong(), anyLong());
    }

    @Test
    @DisplayName("取消时券已经到期：直接置过期，且不发消息（用户刚取消完，不要再打击一次）")
    void cancelAfterExpiryMarksExpiredSilently() {
        LocalDateTime expireAt = LocalDateTime.now().minusHours(1);
        givenLocked(locked(99L, 11L, expireAt, LocalDateTime.now().minusDays(1)));

        service.settleOnTerminal(order(500L, OrderStatus.REJECTED));

        verify(userCouponMapper).expireItem(99L, 500L);
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong());
        // 券会进「已过期」页签，他自己看得到；补一条消息只是二次打击
        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
    }

    /**
     * 退回只能走那条带条件的单句 SQL。
     *
     * <p>「读出来 → 改对象 → {@code updateById} 写回」是最容易滑回去的实现：今天写回的
     * {@code start_at} / {@code expire_at} 恰好是原值，看不出问题；下一版有人顺手
     * {@code plusDays(n)} 一下，「顺延」就静默复活了，而且没有任何一条用例会红。
     */
    @Test
    @DisplayName("退回只走条件更新，绝不把整行读出来再写回去：那是顺延复活的唯一入口")
    void releaseNeverWritesTheRowBack() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusDays(3), LocalDateTime.now().minusHours(1)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L);
        verify(userCouponMapper, never()).updateById(any(UserCoupon.class));
        verify(userCouponMapper, never()).update(any(), any());
    }

    /**
     * 到期时刻**刚过一秒**就算过期。
     *
     * <p>不能给判定留「余量」（例如 {@code isBefore(now.minusMinutes(1))}）：那一秒里
     * 下单校验已经判它不可用、这里还把它退回成「未使用」，用户会看到一张点不了的券。
     * 边界另一侧（还剩一分钟 → 仍然退回 {@code UNUSED}）见下一条。
     */
    @Test
    @DisplayName("到期时刻刚过 1 秒也算过期：判定不留余量")
    void expiredByOneSecondCountsAsExpired() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().minusSeconds(1), LocalDateTime.now().minusHours(1)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).expireItem(99L, 500L);
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong());
    }

    /**
     * 只剩一分钟到期，也是用户的券。
     *
     * <p>这条防的是把「临期」当成「已过期」：小程序上「剩余 &lt; 2 小时」会标红催他尽快用，
     * 那是**提示**，不是判死。真按临期门槛判，用户一取消就白丢一张还能用的券。
     */
    @Test
    @DisplayName("只剩 1 分钟到期仍退回「未使用」：临期是提示，不是判死")
    void stillValidEvenIfOnlyOneMinuteLeft() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusMinutes(1), LocalDateTime.now().minusHours(1)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L);
        verify(userCouponMapper, never()).expireItem(anyLong(), anyLong());
    }

    /**
     * 一单锁了两张券（数据异常才会有，比如重复提交时写坏了），一张过期一张没过期：
     * 必须各走各的支。
     *
     * <p>写在循环外、或者拿第一张的结果去决定第二张，都会让其中一张走错 ——
     * 走错的代价是「还能用的券被判死」或「死券回到未使用」。
     */
    @Test
    @DisplayName("两张券一张过期一张没过期：各走各的支，不许用一张替另一张做决定")
    void eachCouponTakesItsOwnBranch() {
        givenLocked(
                locked(99L, 11L, LocalDateTime.now().plusDays(3), LocalDateTime.now().minusHours(1)),
                locked(98L, 11L, LocalDateTime.now().minusHours(2), LocalDateTime.now().minusHours(1)));

        service.settleOnTerminal(order(500L, OrderStatus.CANCELLED));

        verify(userCouponMapper).releaseItem(99L, 500L);
        verify(userCouponMapper).expireItem(98L, 500L);
        // 两张都要带本单 id：串成别的单号会让条件更新影响 0 行，券永远卡在 LOCKED
        verify(userCouponMapper, times(1)).releaseItem(anyLong(), eq(500L));
        verify(userCouponMapper, times(1)).expireItem(anyLong(), eq(500L));
    }

    @Test
    @DisplayName("非终态状态推进不结算券：提前调一下不该炸掉一条正常流程")
    void nonTerminalIsIgnored() {
        givenLocked(locked(99L, 11L, LocalDateTime.now().plusDays(3), null));

        service.settleOnTerminal(order(500L, OrderStatus.ACCEPTED));

        verify(userCouponMapper, never()).markUsedByOrder(anyLong(), any());
        verify(userCouponMapper, never()).releaseItem(anyLong(), anyLong());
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

    /*
     * 三条旧用例随 v3.107 一起删掉了：
     *   - 「locked_at 为空按刚锁上处理」—— 退回不再看 locked_at，这个参数已不参与计算；
     *   - 「模板已被删按固定期处理」—— 退回不再查模板，只看 expire_at；
     *   - 「影响 0 行不发假消息」—— 取消这条路现在本来就不发消息（自然到期那条才发）。
     * 删掉它们不是为了少写测试，是因为它们描述的行为**已经不存在**，
     * 留着会让下一个人以为「退回还看模板 / 还看 locked_at」。
     */

    /* ==================== 过期任务 ==================== */

    @Test
    @DisplayName("只对更新成功的发消息：被并发改过的那张不发")
    void expireOverdueOnlyNotifiesChanged() {
        when(userCouponMapper.selectDue(eq(0L), eq(100), any()))
                .thenReturn(List.of(due(1L, 11L), due(2L, 12L)));
        when(userCouponMapper.expireItemAuto(1L)).thenReturn(1);
        // 另一实例已经改过 → 影响 0 行 → 不能说「你的券过期了」（它早过期了，消息是重复的）
        when(userCouponMapper.expireItemAuto(2L)).thenReturn(0);
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        assertThat(service.expireOverdue(100)).isEqualTo(1);

        verify(messageService, times(1)).recordToUser(eq(11L), eq(NoticeType.COUPON_EXPIRED),
                anyString(), anyString());
        verify(messageService, never()).recordToUser(eq(12L), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("同一用户同时过期 3 张：归并成一条「你有 3 张券已过期」，不逐张刷屏")
    void expireOverdueMergesByUser() {
        when(userCouponMapper.selectDue(eq(0L), eq(100), any()))
                .thenReturn(List.of(due(1L, 11L), due(2L, 11L), due(3L, 11L)));
        when(userCouponMapper.expireItemAuto(anyLong())).thenReturn(1);
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        assertThat(service.expireOverdue(100)).isEqualTo(3);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        // 落点是「我的优惠券」列表页，落地看不到具体哪张券 —— 逐张发只是刷屏
        verify(messageService, times(1)).recordToUser(eq(11L), eq(NoticeType.COUPON_EXPIRED),
                anyString(), content.capture());
        assertThat(content.getValue()).contains("3 张");
    }

    @Test
    @DisplayName("单张过期：文案带券名，用户知道没的是哪一张")
    void expireOverdueSingleNamesCoupon() {
        when(userCouponMapper.selectDue(eq(0L), eq(100), any())).thenReturn(List.of(due(1L, 11L)));
        when(userCouponMapper.expireItemAuto(1L)).thenReturn(1);
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        service.expireOverdue(100);

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_EXPIRED),
                anyString(), content.capture());
        assertThat(content.getValue()).contains("满 20 减 3");
    }

    @Test
    @DisplayName("一张都没命中：返回 0、不发消息、不查券名")
    void expireOverdueNoop() {
        when(userCouponMapper.selectDue(eq(0L), eq(100), any())).thenReturn(List.of());

        assertThat(service.expireOverdue(100)).isZero();

        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
        verify(couponService, never()).couponsOf(any());
    }

    @Test
    @DisplayName("按 id 游标翻页：跑满一页就继续，不满一页说明扫完了")
    void expireOverdueWalksCursor() {
        // 第一页跑满（limit = 2），第二页只有 1 条 → 退出
        when(userCouponMapper.selectDue(eq(0L), eq(2), any()))
                .thenReturn(List.of(due(1L, 11L), due(2L, 11L)));
        when(userCouponMapper.selectDue(eq(2L), eq(2), any()))
                .thenReturn(List.of(due(3L, 11L)));
        when(userCouponMapper.expireItemAuto(anyLong())).thenReturn(1);
        when(couponService.couponsOf(any())).thenReturn(Map.of(7L, coupon(ValidType.RELATIVE)));

        assertThat(service.expireOverdue(2)).isEqualTo(3);

        // 游标推进到上一页最后一条的 id，不是 offset —— offset 会在边跑边改时整体前移、导致漏扫
        verify(userCouponMapper).selectDue(eq(2L), eq(2), any());
    }
}
