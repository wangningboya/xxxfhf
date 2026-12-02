package com.xxxfhf.meal.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.task.domain.TaskRunLog;
import com.xxxfhf.meal.task.mapper.TaskRunLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.LocalDateTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

/**
 * 定时任务执行记录器（P0-4）。
 *
 * <p><b>它解决的问题</b>：6 个任务此前全部静默运行，失败只在 logs/ 里留一行文本。
 * 而它们的失败后果是「份数被死单占着」「过期单挂着，账错一天」—— 商家永远不知道。
 *
 * <p><b>三条设计约束</b>：
 * <ol>
 *   <li><b>不抛异常给调度线程</b>。{@code @Scheduled} 方法抛出的异常会让调度线程
 *       静默停止后续触发，表现是「任务只跑了一次就再也不跑了」。这里兜住并记 fail。</li>
 *   <li><b>写记录失败不能再抛</b>。任务本身已经跑完（数据已改），记录写不进去
 *       是「观测面缺失」，不是「业务失败」；抛出去只会让调用方误以为任务没执行。
 *       只打 ERROR，等下次执行再补一条。</li>
 *   <li><b>同一任务同时只跑一份</b>。定时与手动共用一把进程内锁：手动点击时若定时任务
 *       正在跑，直接返回 409，而不是并发跑两遍（影响行数会翻倍，页面上看不出是谁的锅）。</li>
 * </ol>
 *
 * <p><b>为什么锁是进程内的</b>：当前单实例部署，进程内锁足够。多实例部署时同一任务
 * 会在每台机器上各跑一遍 —— 那时需要换成数据库锁或分布式调度，这已超出本期范围，
 * 但 {@code instance} 字段会先把「两台机器都跑了」这件事记下来，不至于无从查起。
 */
@Component
public class TaskRunRecorder {

    private static final Logger log = LoggerFactory.getLogger(TaskRunRecorder.class);

    /** error_msg 列宽 500。超出的部分对排查没有帮助，只会撑爆行 */
    private static final int ERROR_MAX = 500;

    private final TaskRunLogMapper mapper;

    /** 每个任务一把锁；用 computeIfAbsent 懒建，避免启动时枚举顺序影响 */
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    /** 主机名:PID，进程内算一次 */
    private final String instance = resolveInstance();

    public TaskRunRecorder(TaskRunLogMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 执行并记录。
     *
     * @param def        任务定义（提供 code / label 与告警级别）
     * @param trigger    定时还是手动
     * @param operatorId 手动执行的操作人；定时传 0
     * @param body       任务执行体，返回影响行数
     * @return 本次执行结果（失败也会返回，由调用方决定怎么展示）
     */
    public RunResult run(TaskDef def, TriggerType trigger, Long operatorId, IntSupplier body) {
        ReentrantLock lock = locks.computeIfAbsent(def.code(), key -> new ReentrantLock());
        if (!lock.tryLock()) {
            // 409 而不是排队等待：手动点击的人等 5 分钟没有意义，他需要知道「已经在跑」
            throw BizException.conflict("任务「" + def.label() + "」正在执行，请稍后再试");
        }

        LocalDateTime startedAt = LocalDateTime.now();
        long startedNanos = System.nanoTime();
        int affected = 0;
        String result = "success";
        String error = null;
        try {
            affected = body.getAsInt();
        } catch (Exception ex) {
            // 兜住：抛给调度线程会让它停止后续触发，任务从此「再也不跑了」
            result = "fail";
            error = truncate(describe(ex));
            log.error("定时任务执行失败 code={}", def.code(), ex);
        } finally {
            lock.unlock();
        }

        LocalDateTime finishedAt = LocalDateTime.now();
        int durationMs = (int) Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000);
        long operator = operatorId == null ? 0L : operatorId;

        write(def, trigger, operator, startedAt, finishedAt, durationMs, result, affected, error);

        log.info("任务执行 code={} trigger={} result={} affected={} 耗时={}ms",
                def.code(), trigger.code(), result, affected, durationMs);
        return new RunResult(def.code(), def.label(), result, affected, durationMs,
                trigger.code(), operator, startedAt, finishedAt, error);
    }

    /**
     * 清理过期的执行记录：成功 30 天、失败 180 天（P0-4 / FR-02）。
     *
     * <p>为什么失败留得更久：排查「上周三那笔账为什么不对」时，失败记录才是线索；
     * 而成功记录只需要证明「它跑过」，留 30 天足够。
     *
     * <p>由一个已有的清理任务（站内消息清理）同批调用，不新增任务：
     * 任务越多，监控本身越难维护。
     *
     * @return 删除条数
     */
    public int purge(int successKeepDays, int failKeepDays) {
        LocalDateTime now = LocalDateTime.now();
        int purged = mapper.delete(Wrappers.<TaskRunLog>lambdaQuery()
                .lt(TaskRunLog::getStartedAt, now.minusDays(failKeepDays))
                .or(w -> w.eq(TaskRunLog::getResult, "success")
                        .lt(TaskRunLog::getStartedAt, now.minusDays(successKeepDays))));
        if (purged > 0) {
            log.info("任务执行记录清理：删除 {} 条（成功保留 {} 天、失败保留 {} 天）",
                    purged, successKeepDays, failKeepDays);
        }
        return purged;
    }

    private void write(TaskDef def, TriggerType trigger, long operatorId,
                       LocalDateTime startedAt, LocalDateTime finishedAt, int durationMs,
                       String result, int affected, String error) {
        TaskRunLog row = new TaskRunLog();
        row.setTaskCode(def.code());
        row.setTriggerType(trigger.code());
        row.setOperatorId(operatorId);
        row.setStartedAt(startedAt);
        row.setFinishedAt(finishedAt);
        row.setDurationMs(durationMs);
        row.setResult(result);
        row.setAffectedRows(affected);
        row.setErrorMsg(error);
        row.setInstance(instance);
        try {
            mapper.insert(row);
        } catch (Exception ex) {
            // 数据已经改了，记录没写进去只是「观测缺失」；再抛出去会让调用方以为任务没跑
            log.error("任务执行记录写入失败 code={} result={}，下次执行会继续记录",
                    def.code(), result, ex);
        }
    }

    /** 异常描述：类名 + 根因消息。只要根因，堆栈留在日志里，500 字放不下也读不完 */
    private static String describe(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        String type = root.getClass().getSimpleName();
        return message == null || message.isBlank() ? type : type + ": " + message;
    }

    private static String truncate(String text) {
        if (text == null) {
            return null;
        }
        return text.length() <= ERROR_MAX ? text : text.substring(0, ERROR_MAX);
    }

    private static String resolveInstance() {
        try {
            // 形如 12345@hostname；截到列宽以内
            String name = ManagementFactory.getRuntimeMXBean().getName();
            return name.length() <= 64 ? name : name.substring(0, 64);
        } catch (Exception ex) {
            return "unknown";
        }
    }

    /**
     * 一次执行的结果。
     *
     * <p>失败也返回 200 的对象而不是抛异常：手动执行失败时页面要展示「为什么失败」，
     * 走 5xx 会被全局处理器吞成「服务暂时不可用」，原因就丢了。
     */
    public record RunResult(String code, String label, String result, int affectedRows,
                            int durationMs, String triggerType, Long operatorId,
                            LocalDateTime startedAt, LocalDateTime finishedAt, String errorMsg) {
    }
}
