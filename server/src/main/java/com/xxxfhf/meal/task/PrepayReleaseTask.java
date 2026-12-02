package com.xxxfhf.meal.task;

import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.order.domain.OrderQuery;
import com.xxxfhf.meal.order.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 超时未付款扫描（F-E06）。
 *
 * 动作只有两个：**释放份数**、置 `stock_released = 1`。订单状态**不变**，仍在待接单。
 *
 * 为什么不直接取消订单：截单在供餐日前一天，商家多半次日上午统一接单；
 * 把超时的单直接取消，等于把截单前下的单几乎全废掉（技术文档 4.4）。
 *
 * 三条不释放的红线（口径见 {@link OrderQuery}，SQL 与 Service 共用同一组常量）：
 * - 已经不是待接单（被接 / 被拒 / 被取消）
 * - 用户点过「我已完成付款」（`claimed` 及以上）—— 宁可少释放，不可误伤已付款用户
 * - 已经释放过（`stock_released = 1`）
 *
 * <p>P0-4 起执行体拆到 {@link #execute()}，定时与手动共用同一个入口与同一把锁；
 * 单笔失败不再静默吞掉 —— 释放失败意味着份数还被死单占着，只记「释放了 47 单」
 * 会让人以为一共就 47 单。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class PrepayReleaseTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(PrepayReleaseTask.class);

    private final JdbcTemplate jdbcTemplate;
    private final ConfigService configService;
    private final OrderService orderService;
    private final TaskRunRecorder recorder;

    public PrepayReleaseTask(JdbcTemplate jdbcTemplate, ConfigService configService,
                             OrderService orderService, TaskRunRecorder recorder) {
        this.jdbcTemplate = jdbcTemplate;
        this.configService = configService;
        this.orderService = orderService;
        this.recorder = recorder;
    }

    @Override
    public TaskDef def() {
        return TaskDef.PREPAY_RELEASE;
    }

    @Scheduled(cron = "${app.schedule.prepay-release-cron}")
    public void scan() {
        recorder.run(def(), TriggerType.SCHEDULE, 0L, this::execute);
    }

    @Override
    public int execute() {
        // 分钟数读配置不写死：商家可能想把 30 分钟改成 20 分钟
        int minutes = Math.max(1, configService.getInt(ConfigKey.PREPAY_RELEASE_MINUTES, 30));
        List<Long> ids = jdbcTemplate.queryForList(OrderQuery.PREPAY_RELEASE_SCAN_SQL,
                Long.class, minutes, OrderQuery.SCAN_BATCH_LIMIT);
        if (ids.isEmpty()) {
            log.debug("超时未付款扫描：无命中");
            return 0;
        }

        int released = 0;
        int failed = 0;
        String firstError = null;
        for (Long orderId : ids) {
            try {
                if (orderService.releaseForTimeout(orderId)) {
                    released++;
                }
            } catch (Exception ex) {
                // 单笔失败不能中断整批：一单数据异常不该让后面几十单都释放不了
                failed++;
                if (firstError == null) {
                    firstError = "orderId=" + orderId + "：" + ex.getMessage();
                }
                log.error("释放份数失败 orderId={}", orderId, ex);
            }
        }
        log.info("超时未付款扫描：命中 {} 单（门槛 {} 分钟），实际释放 {} 单",
                ids.size(), minutes, released);
        if (failed > 0) {
            throw new TaskPartialFailureException(ids.size(), failed, firstError);
        }
        return released;
    }
}
