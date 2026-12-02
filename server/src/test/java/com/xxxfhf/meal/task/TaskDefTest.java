package com.xxxfhf.meal.task;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 任务注册表的 cron 反推（P0-4 / FR-03）。
 *
 * <p>这些数字直接决定「什么时候报警」，所以每个都钉死：
 * <ul>
 *   <li>间隔由 cron 反推 —— 商家改 {@code APP_*_CRON} 之后判定跟着变，不用改代码；</li>
 *   <li>「下次该跑」用 cron 从上次成功时间往后推，不是「上次 + 间隔」（后者会一路漂移）；</li>
 *   <li>cron 写错时必须**降级**（回落 1 小时）而不是抛异常 —— 健康页打不开比判定不准更糟。</li>
 * </ul>
 */
class TaskDefTest {

    @Test
    @DisplayName("每 5 分钟的任务：间隔 300 秒")
    void fiveMinuteCronIs300Seconds() {
        assertThat(TaskDef.PREPAY_RELEASE.intervalSeconds(new MockEnvironment())).isEqualTo(300);
    }

    @Test
    @DisplayName("每天 02:00 的任务：间隔 86400 秒")
    void dailyCronIsOneDay() {
        assertThat(TaskDef.FINANCE_CLOSE.intervalSeconds(new MockEnvironment())).isEqualTo(86400);
    }

    @Test
    @DisplayName("fixedDelay 型任务没有 cron：用注册表里声明的 60 秒")
    void fixedDelayTaskUsesDeclaredInterval() {
        assertThat(TaskDef.INVITE_EXPIRE.intervalSeconds(new MockEnvironment())).isEqualTo(60);
    }

    @Test
    @DisplayName("配置覆盖 cron：商家把它改成每 2 分钟，判定跟着变")
    void envOverridesCron() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("app.schedule.prepay-release-cron", "0 */2 * * * *");

        assertThat(TaskDef.PREPAY_RELEASE.intervalSeconds(env)).isEqualTo(120);
    }

    @Test
    @DisplayName("cron 写错：回落 1 小时，不抛异常（健康页不能因为它打不开）")
    void brokenCronFallsBackInsteadOfThrowing() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("app.schedule.prepay-release-cron", "这不是 cron");

        assertThat(TaskDef.PREPAY_RELEASE.intervalSeconds(env)).isEqualTo(3600);
        assertThat(TaskDef.PREPAY_RELEASE.nextDue(env, LocalDateTime.now())).isNull();
    }

    @Test
    @DisplayName("下次该跑：从上次成功往后推一个触发点，不是「上次 + 间隔」")
    void nextDueFollowsCronNotSimpleAddition() {
        // 上次成功在 03:17:42（比预定 02:00 晚），下一次仍应是次日 02:00
        LocalDateTime lastSuccess = LocalDateTime.of(2026, 12, 1, 3, 17, 42);

        assertThat(TaskDef.FINANCE_CLOSE.nextDue(new MockEnvironment(), lastSuccess))
                .isEqualTo(LocalDateTime.of(2026, 12, 2, 2, 0));
    }

    @Test
    @DisplayName("宽限：高频任务 1 个周期，日频任务 30 分钟")
    void graceDependsOnFrequency() {
        MockEnvironment env = new MockEnvironment();

        assertThat(TaskDef.PREPAY_RELEASE.graceSeconds(env)).isEqualTo(300);
        // 日任务按 2.5 倍间隔算要等到第二天中午才报警，那时商家已经营业半天
        assertThat(TaskDef.FINANCE_CLOSE.graceSeconds(env)).isEqualTo(1800);
    }

    @Test
    @DisplayName("按 code 反查；不认识的 code 返回 null，由调用方给 404")
    void ofUnknownReturnsNull() {
        assertThat(TaskDef.of("expire-order")).isEqualTo(TaskDef.EXPIRE_ORDER);
        assertThat(TaskDef.of("not-a-task")).isNull();
    }

    @Test
    @DisplayName("级别决定连续失败阈值：P0 一次、P1 两次、P2 永不升级红点")
    void levelThresholds() {
        assertThat(TaskDef.Level.P0.failThreshold()).isEqualTo(1);
        assertThat(TaskDef.Level.P1.failThreshold()).isEqualTo(2);
        assertThat(TaskDef.Level.P2.failThreshold()).isEqualTo(Integer.MAX_VALUE);
    }
}
