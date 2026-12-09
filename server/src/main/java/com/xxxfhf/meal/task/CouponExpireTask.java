package com.xxxfhf.meal.task;

import com.xxxfhf.meal.coupon.service.CouponSettleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 优惠券过期标记（v3.91 / 优惠券需求 4.2 / `F-L10`）。
 *
 * <p>把「未使用且已到到期时刻」的券标记为已过期，并按用户发一条站内消息（v3.110 / `F-L22`）。
 *
 * <p><b>频率演进</b>：每天 00:20 → 每小时整点（v3.94，天级粒度会让一张券过期后最长 24 小时
 * 还显示「未使用」）→ <b>每 10 分钟</b>（v3.110）。再往下调没有收益：券能不能用是前端按
 * {@code expire_at} 实时判的，晚标只影响「已过期」页签位置与消息到达；
 * 而每分钟跑一次只会让日志多十倍。
 *
 * <p><b>为什么不塞进 {@code ExpireOrderTask}</b>：它扫的是订单表，与券的口径完全不同，
 * 混在一起后「这个任务跑了 3 秒」查不出是哪一段慢，而这两段的失败后果也不一样 ——
 * 订单不关是账挂着，券不过期是用户白白丢一张券。
 *
 * <p><b>为什么只有这一个券任务</b>：临期提醒不做定时任务（「我的优惠券」页按
 * {@code expire_at} 实时算）；自动发券本期不做。三个任务变一个，健康页上不会出现
 * 两个永远 0 行的任务。
 *
 * <p>幂等：先查后逐条条件更新，第二次扫到 0 行；消息只对「更新成功」的那几张发。
 * P1 级：失败一次下个周期会自己补上，连续两次才告警。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CouponExpireTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(CouponExpireTask.class);

    /** 单次最多处理多少行：避免一次锁住大量行，剩下的一次循环下一轮继续 */
    private static final int BATCH_LIMIT = 500;

    /** 一晚上最多跑几轮。500 × 20 = 1 万张，足够这个小店用一年 */
    private static final int MAX_ROUNDS = 20;

    private final CouponSettleService settleService;
    private final TaskRunRecorder recorder;

    public CouponExpireTask(CouponSettleService settleService, TaskRunRecorder recorder) {
        this.settleService = settleService;
        this.recorder = recorder;
    }

    @Override
    public TaskDef def() {
        return TaskDef.COUPON_EXPIRE;
    }

    @Scheduled(cron = "${app.schedule.coupon-expire-cron}")
    public void scan() {
        recorder.run(def(), TriggerType.SCHEDULE, 0L, this::execute);
    }

    @Override
    public int execute() {
        int total = 0;
        for (int round = 1; round <= MAX_ROUNDS; round++) {
            int affected = settleService.expireOverdue(BATCH_LIMIT);
            total += affected;
            // 不到一批说明已经扫完，不必再跑一轮
            if (affected < BATCH_LIMIT) {
                break;
            }
            if (round == MAX_ROUNDS) {
                // 剩下的留给明天：一次跑太多会长时间占着行锁，而多等一天只影响几张券的显示
                log.warn("优惠券过期处理达到单次上限 {} 轮，剩余留待下次", MAX_ROUNDS);
            }
        }
        if (total == 0) {
            log.debug("优惠券过期处理：无命中");
        }
        return total;
    }
}
