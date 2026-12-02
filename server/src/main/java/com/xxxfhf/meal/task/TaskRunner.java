package com.xxxfhf.meal.task;

import com.xxxfhf.meal.common.BizException;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务执行入口（手动触发的唯一通道）。
 *
 * <p>为什么不直接在 Controller 里按 code 分支调各任务的方法：那等于把任务清单抄了第二遍，
 * 新增任务时一定会漏。这里从 Spring 容器收集所有 {@link ScheduledTask}，按
 * {@link TaskDef#code()} 建索引，Controller 只认 code。
 *
 * <p>定时触发**不经过这里**：各任务类自己调 {@link TaskRunRecorder}（否则
 * TaskRunner → tasks → TaskRunner 会形成循环依赖）。两条路径共用同一个记录器与同一把锁，
 * 所以「手动跑」和「定时跑」的执行体、记录格式、并发控制完全一致。
 */
@Component
public class TaskRunner {

    private final Map<String, ScheduledTask> byCode;
    private final TaskRunRecorder recorder;

    public TaskRunner(List<ScheduledTask> tasks, TaskRunRecorder recorder) {
        Map<String, ScheduledTask> map = new LinkedHashMap<>();
        for (ScheduledTask task : tasks) {
            map.put(task.def().code(), task);
        }
        this.byCode = Map.copyOf(map);
        this.recorder = recorder;
    }

    /**
     * 手动执行一次。
     *
     * @param code       任务标识
     * @param operatorId 操作人，落进执行记录
     */
    public TaskRunRecorder.RunResult runManual(String code, Long operatorId) {
        TaskDef def = TaskDef.of(code);
        if (def == null) {
            throw BizException.notFound("没有这个任务：" + code);
        }
        ScheduledTask task = byCode.get(code);
        if (task == null) {
            // 关掉 app.schedule.enabled 时任务 bean 根本不存在 —— 这时手动跑同样不该放行，
            // 否则「已关闭调度」只是一个骗人的开关
            throw BizException.conflict("任务「" + def.label() + "」当前未启用（定时调度已关闭）");
        }
        return recorder.run(def, TriggerType.MANUAL, operatorId, task::execute);
    }

    /** 当前容器里真正存在的任务，健康页据此判断谁「未启用」 */
    public List<String> enabledCodes() {
        return List.copyOf(byCode.keySet());
    }
}
