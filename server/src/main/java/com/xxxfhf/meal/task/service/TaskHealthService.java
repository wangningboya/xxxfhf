package com.xxxfhf.meal.task.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.task.TaskDef;
import com.xxxfhf.meal.task.TaskRunner;
import com.xxxfhf.meal.task.domain.TaskRunLog;
import com.xxxfhf.meal.task.mapper.TaskRunLogMapper;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 定时任务健康视图（P0-4）。
 *
 * <p>这里只做「读 + 判断」，不触发任何任务：健康页本身不能成为新的风险源。
 *
 * <p>三个判断口径都写死在注释里，因为它们决定了红点什么时候亮 —— 口径要是靠
 * 看代码反推，改起来没人敢动：
 * <ul>
 *   <li><b>超期未执行</b>：{@code now > cron.next(上次成功) + 宽限}，<b>且</b> 该跑的那个点上
 *       确实没跑过（或者跑过之后再无动静）。基准用「上次成功」而不是「上次执行」：连续失败时
 *       "上次执行"是刚刚，看着正常，其实已经三天没成功了。后半句不能省 —— 少了它，一个每
 *       5 分钟都在跑、只是报错的任务会被写成「超期未执行」，商家照着这句话去查调度和机器，
 *       而真正的问题在任务本身；两个方向的排查成本差一个数量级，状态名必须指向对的方向。</li>
 *   <li><b>从未成功</b>：一条记录都没有 = 「等待首次执行」，**不判异常**（新部署时全是空表，
 *       直接判红会让上线第一天满屏告警，之后就没人看了）；有失败记录没成功记录 = 正常判失败。</li>
 *   <li><b>连续失败</b>：从最新一条往回数，遇到 success 停。P0 单次即红点，P1 连续 2 次，
 *       P2 永不升级（只标黄）。</li>
 * </ul>
 */
@Service
public class TaskHealthService {

    /** 每个任务取最近多少条：够算连续失败，也不至于让页面变成日志浏览器 */
    private static final int RECENT_LIMIT = 20;

    private static final String SUCCESS = "success";
    private static final String FAIL = "fail";

    private final TaskRunLogMapper mapper;
    private final TaskRunner runner;
    private final AuditService auditService;
    private final Environment env;

    public TaskHealthService(TaskRunLogMapper mapper, TaskRunner runner,
                             AuditService auditService, Environment env) {
        this.mapper = mapper;
        this.runner = runner;
        this.auditService = auditService;
        this.env = env;
    }

    /* ==================== 健康总览 ==================== */

    public TaskHealthView health() {
        Set<String> enabled = new HashSet<>(runner.enabledCodes());
        LocalDateTime now = LocalDateTime.now();

        List<TaskHealth> tasks = new ArrayList<>();
        int abnormal = 0;
        int warn = 0;
        LocalDateTime latestRun = null;

        for (TaskDef def : TaskDef.values()) {
            TaskHealth item = inspect(def, now, enabled.contains(def.code()));
            tasks.add(item);
            if (item.lastRunAt() != null
                    && (latestRun == null || item.lastRunAt().isAfter(latestRun))) {
                latestRun = item.lastRunAt();
            }
            if (Status.FAILED.code().equals(item.status())
                    || Status.OVERDUE.code().equals(item.status())) {
                abnormal++;
            } else if (Status.WARN.code().equals(item.status())
                    || Status.DISABLED.code().equals(item.status())) {
                warn++;
            }
        }

        String overall = abnormal > 0 ? "fail" : (warn > 0 ? "warn" : "ok");
        return new TaskHealthView(overall, abnormal, warn,
                message(overall, abnormal, warn, latestRun, now), tasks);
    }

    /**
     * 工作台只用这一句。
     *
     * <p>刻意写得口语：工作台是商家看的，不需要知道「超期未执行」这种词，
     * 只需要知道「有没有事、要不要点进去」。
     */
    private static String message(String overall, int abnormal, int warn,
                                  LocalDateTime latestRun, LocalDateTime now) {
        if ("fail".equals(overall)) {
            return abnormal + " 个定时任务异常，账或库存可能已经不对";
        }
        if ("warn".equals(overall)) {
            return "定时任务有 " + warn + " 项需留意";
        }
        if (latestRun == null) {
            return "定时任务等待首次执行";
        }
        long minutes = Math.max(0, Duration.between(latestRun, now).toMinutes());
        return "定时任务正常（最近执行 " + minutes + " 分钟前）";
    }

    private TaskHealth inspect(TaskDef def, LocalDateTime now, boolean enabled) {
        List<TaskRunLog> rows = recent(def);
        TaskRunLog latest = rows.isEmpty() ? null : rows.get(0);
        LocalDateTime lastRunAt = latest == null ? null : latest.getStartedAt();
        LocalDateTime lastSuccessAt = null;
        for (TaskRunLog row : rows) {
            if (SUCCESS.equals(row.getResult())) {
                lastSuccessAt = row.getStartedAt();
                break;
            }
        }
        int failStreak = 0;
        for (TaskRunLog row : rows) {
            if (FAIL.equals(row.getResult())) {
                failStreak++;
            } else {
                break;
            }
        }

        LocalDateTime nextExpectAt = def.nextDue(env, lastSuccessAt);

        // 「超期未执行」只在两种情况下成立，两个条件缺一个都会误报：
        // ① 该跑的那个点上没跑过 —— 已经跑过（哪怕失败了）就不叫超期，交给「连续失败」去说；
        // ② 或者跑过之后就彻底没动静了 —— 少了这一条，「失败一次后调度挂掉」会永远停在黄灯，
        //    而调停了的任务恰恰是这套监控最该抓到的东西。
        boolean ranSinceExpect = lastRunAt != null && nextExpectAt != null
                && !lastRunAt.isBefore(nextExpectAt);
        boolean alive = lastRunAt != null
                && !lastRunAt.isBefore(now.minusSeconds(
                        (long) def.intervalSeconds(env) + def.graceSeconds(env)));
        boolean overdue = !enabled ? false
                : nextExpectAt != null
                && now.isAfter(nextExpectAt.plusSeconds(def.graceSeconds(env)))
                && !(ranSinceExpect && alive);

        Status status;
        if (!enabled) {
            status = Status.DISABLED;
        } else if (lastRunAt == null) {
            // 一条记录都没有：新部署或刚加了任务。判红会让上线第一天满屏告警
            status = Status.NEVER;
        } else if (overdue) {
            // P2 清理类超期只标黄：它挂掉的后果是表变大，与「账错了」不是一个量级
            status = def.level() == TaskDef.Level.P2 ? Status.WARN : Status.OVERDUE;
        } else if (failStreak >= def.level().failThreshold()) {
            status = Status.FAILED;
        } else if (failStreak > 0) {
            status = Status.WARN;
        } else {
            status = Status.OK;
        }

        return new TaskHealth(def.code(), def.label(), def.level().name(),
                def.level().reason(), status.code(), status.label(),
                lastRunAt, lastSuccessAt, nextExpectAt, overdue,
                latest == null ? 0 : latest.getDurationMs(),
                latest == null ? null : latest.getResult(),
                latest == null ? 0 : latest.getAffectedRows(),
                unitOf(def.code()),
                failStreak,
                latest == null ? null : latest.getErrorMsg(),
                latest == null ? null : latest.getTriggerType(),
                latest == null ? null : operatorLabel(latest),
                def.manualHint());
    }

    /** 定时触发显示「定时」，手动显示是谁按的 */
    private String operatorLabel(TaskRunLog row) {
        if (!"manual".equals(row.getTriggerType())) {
            return "定时触发";
        }
        return auditService.operatorName(row.getOperatorId()) + "（手动）";
    }

    /* ==================== 历史 ==================== */

    public List<RunRow> runs(String code, Integer limit) {
        int size = limit == null ? 50 : Math.min(200, Math.max(1, limit));
        List<TaskRunLog> rows = mapper.selectList(Wrappers.<TaskRunLog>lambdaQuery()
                .eq(code != null && !code.isBlank(), TaskRunLog::getTaskCode, code)
                .orderByDesc(TaskRunLog::getStartedAt)
                .last("LIMIT " + size));

        Map<Long, String> names = new HashMap<>();
        List<RunRow> result = new ArrayList<>(rows.size());
        for (TaskRunLog row : rows) {
            boolean manual = "manual".equals(row.getTriggerType());
            // 只对手动记录查名字：定时记录占 99%，逐条查会把这个页面变成 N+1
            String operator = manual
                    ? names.computeIfAbsent(row.getOperatorId(), auditService::operatorName)
                    : "系统";
            TaskDef def = TaskDef.of(row.getTaskCode());
            result.add(new RunRow(row.getId(), row.getTaskCode(),
                    def == null ? row.getTaskCode() : def.label(),
                    row.getTriggerType(), manual ? "手动" : "定时", operator,
                    row.getStartedAt(), row.getFinishedAt(), row.getDurationMs(),
                    row.getResult(), row.getAffectedRows(), unitOf(row.getTaskCode()),
                    row.getErrorMsg(), row.getInstance()));
        }
        return result;
    }

    private List<TaskRunLog> recent(TaskDef def) {
        return mapper.selectList(Wrappers.<TaskRunLog>lambdaQuery()
                .eq(TaskRunLog::getTaskCode, def.code())
                .orderByDesc(TaskRunLog::getStartedAt)
                .last("LIMIT " + RECENT_LIMIT));
    }

    /**
     * 影响行数的单位。页面不能统一写「影响 N 行」：
     * 「释放 3 行」商家看不懂，「释放 3 单」才看得懂。
     */
    private static String unitOf(String code) {
        return switch (code) {
            case "prepay-release" -> "单释放";
            case "cancel-request-timeout" -> "单同意";
            case "expire-order" -> "单关闭";
            case "finance-close" -> "天结账";
            case "invite-expire" -> "个过期";
            case "message-cleanup" -> "条删除";
            case "qr-cleanup" -> "张删除";
            default -> "行";
        };
    }

    /* ==================== 视图 ==================== */

    public record TaskHealthView(String overall, int abnormalCount, int warnCount,
                                 String message, List<TaskHealth> tasks) {
    }

    public record TaskHealth(String code, String label, String level, String levelHint,
                             String status, String statusLabel,
                             LocalDateTime lastRunAt, LocalDateTime lastSuccessAt,
                             LocalDateTime nextExpectAt, boolean overdue,
                             int durationMs, String result, int affectedRows, String affectedUnit,
                             int failStreak, String errorMsg, String triggerType,
                             String operator, String manualHint) {
    }

    public record RunRow(Long id, String code, String label, String triggerType, String triggerLabel,
                         String operator, LocalDateTime startedAt, LocalDateTime finishedAt,
                         int durationMs, String result, int affectedRows, String affectedUnit,
                         String errorMsg, String instance) {
    }

    /** 任务状态。顺序即严重程度（从轻到重），方便页面排序与配色 */
    public enum Status {
        OK("ok", "正常"),
        WARN("warn", "需留意"),
        OVERDUE("overdue", "超期未执行"),
        FAILED("fail", "连续失败"),
        NEVER("never", "等待首次执行"),
        DISABLED("disabled", "未启用");

        private final String code;
        private final String label;

        Status(String code, String label) {
            this.code = code;
            this.label = label;
        }

        public String code() {
            return code;
        }

        public String label() {
            return label;
        }
    }
}
