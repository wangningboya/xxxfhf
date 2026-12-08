package com.xxxfhf.meal.task;

import org.springframework.core.env.Environment;
import org.springframework.scheduling.support.CronExpression;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

/**
 * 定时任务注册表（P0-4）。
 *
 * <p><b>为什么要有这张表</b>：页面要显示「这个任务多久该跑一次」「下次该在什么时候」，
 * 这些都只能从 cron 推出来。硬编码在页面或注册表里的固定间隔，会在商家改
 * {@code APP_*_CRON} 之后立刻变成错的 —— 那种错误不会报错，只会让人对着一个
 * 「明明在跑却标红」的任务失去对这套监控的信任。
 *
 * <p><b>cron 默认值必须与 {@code application.yml} 里的一致</b>。两边不一致时，
 * env 没配的情况下这里算出的间隔与实际调度不符，判定就会偏。改一处要改两处，
 * 这是刻意的：默认值写死在代码里才能在没有 Spring 上下文时（单测）算间隔。
 *
 * <p><b>级别决定告警强度</b>，不是所有任务都该用同一把尺子：
 * <ul>
 *   <li>{@link Level#P0}：一天只跑一次，失败一次就错一整天（过期单挂着、账没结），
 *       单次失败即红点；</li>
 *   <li>{@link Level#P1}：5~10 分钟一次的扫描型任务，失败后下个周期会自己补上，
 *       连续 2 次才红点（单次只标红，不打扰）；</li>
 *   <li>{@link Level#P2}：清理类，失败最坏是表变大、磁盘涨，只标黄，永不进红点。</li>
 * </ul>
 * 这条分级基于一个事实：这些任务都是**幂等扫描型**，本次没扫到下次还会扫到，
 * 所以只需要「知道」，不需要重试队列与补偿机制。
 */
public enum TaskDef {

    PREPAY_RELEASE("prepay-release", "超时未付款释放份数", Level.P1,
            "app.schedule.prepay-release-cron", "0 */5 * * * *", 0,
            "把超过配置分钟数、仍未申报支付的订单释放份数。已释放的单不会重复释放，重复执行安全。"),

    CANCEL_REQUEST_TIMEOUT("cancel-request-timeout", "取消申请超时自动同意", Level.P1,
            "app.schedule.cancel-request-cron", "0 */10 * * * *", 0,
            "把超过配置小时数仍未处理的取消申请自动同意。已处理的申请不会再次命中。"),

    EXPIRE_ORDER("expire-order", "过期未接单自动关闭", Level.P0,
            "app.schedule.expire-order-cron", "0 10 0 * * *", 0,
            "立即关闭「供餐日已过、仍是待接单」的订单，已收的钱转待退款。已关闭的单不再命中，重复执行安全。"),

    FINANCE_CLOSE("finance-close", "日结兜底", Level.P0,
            "app.schedule.finance-close-cron", "0 0 2 * * *", 0,
            "补结「供餐日已过 2 天、仍未结账」的日子。**已结账的日子会被跳过，不会生成新版本**，重复执行安全。"),

    INVITE_EXPIRE("invite-expire", "邀请码过期标记", Level.P2,
            null, null, 60,
            "把已过有效期、仍有剩余次数的邀请码标记为过期。重复执行安全。"),

    MESSAGE_CLEANUP("message-cleanup", "站内消息清理", Level.P2,
            "app.schedule.message-cleanup-cron", "0 30 3 * * *", 0,
            "删除 90 天前的站内消息（含任务执行记录：成功 30 天、失败 180 天）。删除操作幂等。"),

    QR_CLEANUP("qr-cleanup", "小程序码清理", Level.P2,
            "app.schedule.qr-cleanup-cron", "0 40 3 * * *", 0,
            "删除超过保留天数的小程序码文件。重复执行安全。"),

    /**
     * 优惠券过期（v3.91）。
     *
     * <p><b>不塞进 {@code expire-order}</b>：那个任务扫的是订单表，与券的口径完全不同，
     * 混在一起后「这个任务跑了 3 秒」查不出是哪一段慢。
     *
     * <p>只处理 {@code UNUSED}：使用中的券到期了也不能改状态 —— 它正被一张订单占着，
     * 那张单完成后要记「已使用」，中途改成过期就核销不上了。
     */
    COUPON_EXPIRE("coupon-expire", "优惠券过期标记", Level.P1,
            "app.schedule.coupon-expire-cron", "0 20 0 * * *", 0,
            "把未使用且已过到期时刻的优惠券标记为已过期。使用中的券不动，重复执行安全。");

    /**
     * 告警级别。{@code failThreshold} 是「连续失败几次才升级为红点」。
     *
     * <p>P2 用 {@link Integer#MAX_VALUE} 表达「永不升级」：它的失败只影响表大小与磁盘，
     * 值与上面两个不在一个量级，混进红点会让真正的 P0 异常被稀释。
     */
    public enum Level {
        P0(1, "关掉一天就是错一天的账"),
        P1(2, "下个周期会自己补上，连续失败才说明真挂了"),
        P2(Integer.MAX_VALUE, "清理类，失败最坏是表变大");

        private final int failThreshold;
        private final String reason;

        Level(int failThreshold, String reason) {
            this.failThreshold = failThreshold;
            this.reason = reason;
        }

        public int failThreshold() {
            return failThreshold;
        }

        public String reason() {
            return reason;
        }
    }

    /** 一天（秒）。用来区分「高频扫描」与「日频」的宽限口径 */
    private static final int ONE_HOUR = 3600;

    private final String code;
    private final String label;
    private final Level level;
    private final String cronProperty;
    private final String cronDefault;
    private final int fixedIntervalSeconds;
    private final String manualHint;

    TaskDef(String code, String label, Level level, String cronProperty, String cronDefault,
            int fixedIntervalSeconds, String manualHint) {
        this.code = code;
        this.label = label;
        this.level = level;
        this.cronProperty = cronProperty;
        this.cronDefault = cronDefault;
        this.fixedIntervalSeconds = fixedIntervalSeconds;
        this.manualHint = manualHint;
    }

    public String code() {
        return code;
    }

    public String label() {
        return label;
    }

    public Level level() {
        return level;
    }

    /** 手动执行前给用户看的后果说明（页面对话框直接引用，不各写一份） */
    public String manualHint() {
        return manualHint;
    }

    /** 实际生效的 cron：配置优先，缺省用注册表里的默认值；fixedDelay 型任务返回 null */
    public String cron(Environment env) {
        if (cronProperty == null) {
            return null;
        }
        String value = env == null ? null : env.getProperty(cronProperty);
        return value == null || value.isBlank() ? cronDefault : value;
    }

    /**
     * 预期间隔（秒）。cron 型由表达式反推（相邻两次触发的时间差），
     * 这样商家改 {@code APP_*_CRON} 之后判定跟着变，不用改代码。
     */
    public int intervalSeconds(Environment env) {
        if (fixedIntervalSeconds > 0) {
            return fixedIntervalSeconds;
        }
        CronExpression expr = cronExpression(env);
        if (expr == null) {
            return ONE_HOUR;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime first = expr.next(now);
        if (first == null) {
            return ONE_HOUR;
        }
        LocalDateTime second = expr.next(first);
        if (second == null) {
            return ONE_HOUR;
        }
        long seconds = ChronoUnit.SECONDS.between(first, second);
        // cron 有可能写出「几年才跑一次」的表达式，夹一个下限避免除零与荒谬的宽限
        return (int) Math.max(1, seconds);
    }

    /**
     * 给定上次成功时间，下一次**应该**成功的时间。
     *
     * <p>用 cron 反推而不是「上次 + 间隔」：cron 是固定时刻（如每天 02:00），
     * 而「上次 + 间隔」在任务延迟启动后会一路漂移。
     */
    public LocalDateTime nextDue(Environment env, LocalDateTime lastSuccess) {
        CronExpression expr = cronExpression(env);
        if (expr == null || lastSuccess == null) {
            return null;
        }
        return expr.next(lastSuccess);
    }

    /**
     * 超期宽限（秒）：超过「下一次该跑的时间 + 宽限」还没成功，才算超期。
     *
     * <p>高频任务给 1 个周期（容忍错过一次）；日频任务给 30 分钟（给任务本身与
     * 机器重启留余量）。需求文档里写的「2.5 倍间隔」对日频任务太钝 ——
     * 按 2.5 倍算，03:30 的任务要第二天 12:15 才报警，那时商家已经营业半天了。
     */
    public int graceSeconds(Environment env) {
        int interval = intervalSeconds(env);
        return interval <= ONE_HOUR ? interval : 1800;
    }

    private CronExpression cronExpression(Environment env) {
        String cron = cron(env);
        if (cron == null) {
            return null;
        }
        try {
            return CronExpression.parse(cron);
        } catch (RuntimeException ex) {
            // 配置写错时不能让整个健康页打不开：宁可退回 1 小时间隔，也不能抛异常
            return null;
        }
    }

    public static TaskDef of(String code) {
        for (TaskDef def : values()) {
            if (def.code.equals(code)) {
                return def;
            }
        }
        return null;
    }
}
