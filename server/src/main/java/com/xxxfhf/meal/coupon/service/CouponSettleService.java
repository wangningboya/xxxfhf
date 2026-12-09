package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.message.domain.NoticeType;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 券与订单的交接：**下单锁券、终态结算、过期清理**（见 技术文档 4.20 / 优惠券需求 第四章）。
 *
 * <p>本项目**没有支付环节**：用户线下转账或付现，系统只记收款状态，没有任何扣款回调。
 * 常规电商那套「支付成功回调核销券」在这里没有落点，所以只有一条路：
 * <pre>
 * 下单成功 → LOCKED（与份数占用同一事务）
 *               ↓
 *    订单 completed → USED
 *    订单 cancelled / rejected → expire_at > now 原样退回 UNUSED / <= now 直接 EXPIRED
 * </pre>
 *
 * <p>退回**不顺延有效期**（v3.107）：券是商家给出的承诺，「下单再取消」不该把它变长。
 * 取消导致的过期**不发站内消息**；自然到期才发（{@link #expireOverdue}）。
 *
 * <p><b>超时释放份数时不放券</b>：订单此时仍是 {@code pending_accept}，商家随时可能接。
 * 放了券，用户就能拿同一张券再开一单，两个单都可能被接 —— 一张券付了两份钱。
 * 所以 {@code PrepayReleaseTask} 只管份数，本类也刻意不去监听它。
 */
@Service
public class CouponSettleService {

    private static final Logger log = LoggerFactory.getLogger(CouponSettleService.class);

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
     * 退回：**有效期一个字节都不动**，只在「有没有过期」上分两岔（v3.107）。
     *
     * <p>{@code expire_at > now} → 原样退回 {@code UNUSED}；{@code <= now} → 直接 {@code EXPIRED}。
     * 不分相对期 / 固定期，一个判断两支。
     *
     * <p>曾经按「顺延被锁定时长」写过：两列一起推、可用窗口恒定，逻辑自洽，但**业内没有一家这么做**
     * （微信小店「以原有效期为准，不因退回而延长」；饿了么/美团「已过期不返还」；
     * 微信支付代金券「有效期内才退给用户」）。效果是每取消一次白赚一段时间，
     * 反复下单-取消就是无限续命。
     *
     * <p><b>过期必须在这一刻判、不能留给定时任务</b>：过期任务只扫 {@code UNUSED}，
     * 而这张券此刻是 {@code LOCKED}（任务刻意不碰）。不在这里判，用户会在「未使用」里
     * 看到一张点不了的券，直到下一轮任务（最长 10 分钟）把它挪走。
     *
     * <p><b>取消导致的过期不发站内消息</b>：用户刚取消完，再补一条「你的券过期了」是二次打击；
     * 券会进「已过期」页签，他自己看得到。自然到期那条路才发（见 {@link #expireOverdue}）。
     */
    private void release(Order order, List<UserCoupon> locked) {
        LocalDateTime now = LocalDateTime.now();
        for (UserCoupon item : locked) {
            if (item.getExpireAt() != null && item.getExpireAt().isAfter(now)) {
                int affected = userCouponMapper.releaseItem(item.getId(), order.getId());
                log.info("券退回（仍在有效期）item={} orderNo={} 影响={}",
                        item.getId(), order.getOrderNo(), affected);
            } else {
                int affected = userCouponMapper.expireItem(item.getId(), order.getId());
                log.info("券退回即过期 item={} orderNo={} 影响={}",
                        item.getId(), order.getOrderNo(), affected);
            }
        }
    }

    /**
     * 过期任务：{@code UNUSED} 且已到到期时刻 → {@code EXPIRED}，并给用户发一条站内消息。
     *
     * <p><b>先查后逐条更，不能先批量更再发</b>：批量更新拿不到「哪几张是我改的」，
     * 只能按查询结果发 —— 而查询结果里可能包含别的实例刚改过的券，
     * 于是用户收到「券早过期了，消息又来一遍」。
     * 逐条条件更新的**影响行数就是「我抢到了」的唯一凭据**。
     *
     * <p><b>不加 {@code @Transactional}</b>：这里没有任何需要原子性的东西，
     * {@code recordToUser} 自己是 {@code REQUIRES_NEW}。加了反而多出「更新已提交、消息没发」
     * 与「消息发了、更新回滚」两种时序要处理。
     *
     * <p><b>按用户归并成一条</b>：{@code COUPON_EXPIRED} 的点击落点是「我的优惠券」列表页，
     * 落地看不到具体哪张券，逐张发只是刷屏。
     *
     * @return 实际置为过期的张数（不是发出去的消息条数）
     */
    public int expireOverdue(int limit) {
        LocalDateTime now = LocalDateTime.now();
        List<UserCoupon> changed = new ArrayList<>();
        long lastId = 0;
        while (true) {
            List<UserCoupon> due = userCouponMapper.selectDue(lastId, limit, now);
            if (due.isEmpty()) {
                break;
            }
            for (UserCoupon item : due) {
                if (userCouponMapper.expireItemAuto(item.getId()) > 0) {
                    changed.add(item);
                }
            }
            lastId = due.get(due.size() - 1).getId();
            if (due.size() < limit) {
                break;
            }
        }
        if (changed.isEmpty()) {
            return 0;
        }
        notifyExpiredNaturally(changed);
        log.info("优惠券过期处理：{} 张，涉及 {} 人", changed.size(),
                changed.stream().map(UserCoupon::getUserId).distinct().count());
        return changed.size();
    }

    /** 自然到期消息：一个用户本轮一条，不逐张发 */
    private void notifyExpiredNaturally(List<UserCoupon> changed) {
        // 一次取齐券名：逐张查库会让「过期 500 张」变成 500 次查询
        List<Long> couponIds = changed.stream().map(UserCoupon::getCouponId).distinct().toList();
        Map<Long, Coupon> coupons = couponService.couponsOf(couponIds);
        Map<Long, List<UserCoupon>> byUser = new LinkedHashMap<>();
        for (UserCoupon item : changed) {
            byUser.computeIfAbsent(item.getUserId(), k -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<Long, List<UserCoupon>> entry : byUser.entrySet()) {
            List<UserCoupon> items = entry.getValue();
            String content;
            if (items.size() == 1) {
                // couponId 非空，但模板可能已被删/查不到 —— get 一个非空 key 是安全的，
                // 只有 key 为 null 时 Map.of() 才会抛（v3.101 的教训）
                Coupon coupon = coupons.get(items.get(0).getCouponId());
                String name = coupon == null ? "优惠券" : coupon.getName();
                content = "你有一张券已过期：" + name;
            } else {
                content = "你有 " + items.size() + " 张券已过期";
            }
            messageService.recordToUser(entry.getKey(), NoticeType.COUPON_EXPIRED,
                    "优惠券已过期", content + "。下次下单前可以在「我的优惠券」里看看还有哪些可用。");
        }
    }
}
