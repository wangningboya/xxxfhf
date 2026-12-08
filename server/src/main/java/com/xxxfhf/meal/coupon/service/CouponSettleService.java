package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.domain.ValidType;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.message.domain.NoticeType;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 券与订单的交接：**下单锁券、终态结算、过期清理**（见 技术文档 4.20 / 优惠券需求 第四章）。
 *
 * <p>本项目**没有支付环节**：用户线下转账或付现，系统只记收款状态，没有任何扣款回调。
 * 常规电商那套「支付成功回调核销券」在这里没有落点，所以只有一条路：
 * <pre>
 * 下单成功 → LOCKED（与份数占用同一事务）
 *               ↓
 *    订单 completed → USED
 *    订单 cancelled / rejected → 退回（相对期顺延，固定期已过节则 EXPIRED）
 * </pre>
 *
 * <p><b>超时释放份数时不放券</b>：订单此时仍是 {@code pending_accept}，商家随时可能接。
 * 放了券，用户就能拿同一张券再开一单，两个单都可能被接 —— 一张券付了两份钱。
 * 所以 {@code PrepayReleaseTask} 只管份数，本类也刻意不去监听它。
 */
@Service
public class CouponSettleService {

    private static final Logger log = LoggerFactory.getLogger(CouponSettleService.class);

    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("MM-dd");

    private final UserCouponMapper userCouponMapper;
    private final CouponService couponService;
    private final MessageService messageService;

    public CouponSettleService(UserCouponMapper userCouponMapper, CouponService couponService,
                               MessageService messageService) {
        this.userCouponMapper = userCouponMapper;
        this.couponService = couponService;
        this.messageService = messageService;
    }

    /**
     * 下单锁券。
     *
     * <p>条件更新写在 SQL 里（{@code WHERE status='UNUSED' AND expire_at > now}），
     * 影响行数为 0 就抛 —— <b>不能写成「先 select 判断 status、再 update」</b>：
     * 两个并发请求会同时读到 {@code UNUSED}，都判定通过，然后都扣掉。
     * 这种 bug 在压测里表现正常，只在两个人同一秒下单时出现。
     *
     * <p>调用方必须保证它在**订单事务内**：锁了券但订单没落库，事务回滚时券会一起回滚。
     */
    @Transactional
    public UserCoupon lockForOrder(Long userId, Long itemId, Long orderId) {
        LocalDateTime now = LocalDateTime.now();
        UserCoupon item = couponService.requireUsableItem(userId, itemId, now);
        int affected = userCouponMapper.lockForOrder(itemId, userId, orderId, now);
        if (affected == 0) {
            // 走到这里说明「刚才查的时候还能用，更新时已经不行了」—— 被另一单抢走，
            // 或恰好在这一秒过期。给用户一句能行动的话，不自动换一张（换一张等于替他花钱）
            throw com.xxxfhf.meal.common.BizException.conflict(
                    "这张券刚被用掉了（或已过期），请刷新后重新选择");
        }
        log.info("券已锁定 item={} coupon={} user={} order={}",
                itemId, item.getCouponId(), userId, orderId);
        return item;
    }

    /**
     * 订单进入终态后的券结算。**挂在状态真正被改的地方**，而不是各个调用方。
     *
     * <p>六个入口全都必须调：用户主动取消、商家拒单（含批量）、系统过期关单、
     * 商家同意取消申请、推进到完成、取餐码核销。漏一处的表现是「这单取消了但券还是使用中」，
     * 用户下次用不了，只能来问 —— 而这类问题在后台看不出来，只有用户会撞上。
     *
     * <p>幂等：条件更新受 {@code status='LOCKED'} 保护，
     * 同一张订单被并发推进两次时第二次影响 0 行，只记 WARN、不报错。
     *
     * @param order 状态已落库后的订单（调用方重新查一次再传，别传更新前的对象）
     */
    @Transactional
    public void settleOnTerminal(Order order) {
        if (order == null || order.getId() == null) {
            return;
        }
        List<UserCoupon> locked = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getLockOrderId, order.getId())
                .eq(UserCoupon::getStatus, CouponState.LOCKED));
        if (locked.isEmpty()) {
            return;
        }
        String status = order.getStatus();
        if (OrderStatus.COMPLETED.equals(status)) {
            int affected = userCouponMapper.markUsedByOrder(order.getId(), LocalDateTime.now());
            if (affected == 0) {
                log.warn("订单 {} 已完成，但没有可核销的券（可能已被并发处理）", order.getOrderNo());
            }
            log.info("券核销 orderNo={} 共 {} 张", order.getOrderNo(), affected);
            return;
        }
        if (OrderStatus.CANCELLED.equals(status) || OrderStatus.REJECTED.equals(status)) {
            release(order, locked);
            return;
        }
        // 其它状态（待接单 / 已接单 / 出餐）不该有终态结算，静默忽略而不是报错：
        // 提前调用一下不该炸掉一笔正常的状态推进
        log.debug("订单 {} 状态 {} 不是终态，跳过券结算", order.getOrderNo(), status);
    }

    /**
     * 退回：相对期券顺延被锁定的时长，固定期券原样退回或置过期。
     *
     * <p><b>顺延算的是「被锁了多久」</b>，不是「重新给 N 天」：
     * 后者会让用户反复下单-取消就把一张券永久续命，等于无限券。
     *
     * <p><b>`start_at` 与 `expire_at` 两列一起推</b>：可用窗口 = 到期 − 生效，
     * 只推到期那一列，每取消一次窗口就长一截 —— 与「重新给 N 天」是同一个 bug 的两种写法。
     *
     * <p>固定期券在订单取消时活动已结束 → 置 {@code EXPIRED} 并**发一条站内消息**。
     * 静默吞掉一张券，用户下次下单会发现「我明明有张券」却找不到，然后来问；
     * 一条消息的成本远低于一次解释。
     */
    private void release(Order order, List<UserCoupon> locked) {
        LocalDateTime now = LocalDateTime.now();
        for (UserCoupon item : locked) {
            Coupon coupon = couponService.couponsOf(List.of(item.getCouponId())).get(item.getCouponId());
            boolean relative = coupon != null && ValidType.RELATIVE.equals(coupon.getValidType());
            if (relative) {
                LocalDateTime lockedAt = item.getLockedAt() == null ? now : item.getLockedAt();
                long lockedSeconds = Math.max(0, Duration.between(lockedAt, now).getSeconds());
                LocalDateTime newExpire = item.getExpireAt() == null
                        ? now.plusSeconds(lockedSeconds)
                        : item.getExpireAt().plusSeconds(lockedSeconds);
                // 老数据（v1.93 之前发放）没有 start_at，按「释放时刻」起算即可 ——
                // 那些券本来都是领取即生效的，推不推 start_at 不影响它们能不能用
                LocalDateTime baseStart = item.getStartAt() == null ? now : item.getStartAt();
                LocalDateTime newStart = baseStart.plusSeconds(lockedSeconds);
                int affected = userCouponMapper.releaseItem(item.getId(), order.getId(), newStart, newExpire);
                log.info("券退回（顺延 {} 秒）item={} orderNo={} 影响={}",
                        lockedSeconds, item.getId(), order.getOrderNo(), affected);
                continue;
            }
            // 固定期券：活动没结束就原样退回；结束了就置过期并告知
            if (item.getExpireAt() != null && item.getExpireAt().isAfter(now)) {
                int affected = userCouponMapper.releaseItem(item.getId(), order.getId(),
                        item.getStartAt(), item.getExpireAt());
                log.info("券退回（固定期未结束）item={} orderNo={} 影响={}",
                        item.getId(), order.getOrderNo(), affected);
            } else {
                int affected = userCouponMapper.expireItem(item.getId(), order.getId());
                if (affected > 0) {
                    notifyExpiredByCancel(item, coupon);
                }
                log.info("券退回即过期（活动已结束）item={} orderNo={} 影响={}",
                        item.getId(), order.getOrderNo(), affected);
            }
        }
    }

    private void notifyExpiredByCancel(UserCoupon item, Coupon coupon) {
        String name = coupon == null ? "优惠券" : coupon.getName();
        String expireText = item.getExpireAt() == null ? ""
                : "（有效期到 " + item.getExpireAt().format(DAY_FMT) + "）";
        messageService.recordToUser(item.getUserId(), NoticeType.COUPON_EXPIRED,
                "优惠券已失效",
                "订单已取消，你使用的「" + name + "」" + expireText
                        + " 已过有效期，不能再使用。下次下单时可以在「我的优惠券」里看看还有哪些可用。");
    }

    /**
     * 过期任务：把 {@code UNUSED} 且已过到期时刻的券置为 {@code EXPIRED}。
     *
     * <p>条件更新，重复执行无副作用。**不碰 LOCKED**：使用中的券到期了也不能改状态 ——
     * 它正被一张订单占着，那张单完成后要记「已使用」，中途改成过期就核销不上了。
     *
     * @return 实际置为过期的张数
     */
    @Transactional
    public int expireOverdue(int limit) {
        int affected = userCouponMapper.expireOverdue(LocalDateTime.now(), limit);
        if (affected > 0) {
            log.info("优惠券过期处理：{} 张", affected);
        }
        return affected;
    }
}
