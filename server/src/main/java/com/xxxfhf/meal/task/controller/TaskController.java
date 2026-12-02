package com.xxxfhf.meal.task.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.task.TaskRunRecorder;
import com.xxxfhf.meal.task.TaskRunner;
import com.xxxfhf.meal.task.service.TaskHealthService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 任务与健康（P0-4）。
 *
 * <p>三项都归 {@code task.view}，**包括手动执行**：不拆 {@code task.run}。理由是这个页面
 * 本身就是「系统内部状态」，能看到它的人已经是超管级别；再拆一项，角色页会多出一个
 * 「能看任务但不能点执行」的中间态，实际没人会那样配。
 *
 * <p>手动执行失败返回 200 + {@code result=fail}，不抛 5xx：页面要展示「为什么失败」，
 * 走 5xx 会被全局处理器统一成「服务暂时不可用」，原因就丢了。
 */
@RestController
@RequestMapping("/admin/task")
public class TaskController {

    private final TaskHealthService healthService;
    private final TaskRunner runner;

    public TaskController(TaskHealthService healthService, TaskRunner runner) {
        this.healthService = healthService;
        this.runner = runner;
    }

    /** 每个任务一条：最近执行、耗时、影响行数、连续失败、超期标记 */
    @GetMapping("/health")
    @RequirePerm(Perms.TASK_VIEW)
    public ApiResponse<TaskHealthService.TaskHealthView> health() {
        return ApiResponse.ok(healthService.health());
    }

    /** 历史记录；{@code code} 留空则返回全部任务的最新若干条 */
    @GetMapping("/runs")
    @RequirePerm(Perms.TASK_VIEW)
    public ApiResponse<List<TaskHealthService.RunRow>> runs(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(healthService.runs(code, limit));
    }

    /** 手动执行一次。同一任务正在跑时返回 409 */
    @PostMapping("/{code}/run")
    @RequirePerm(Perms.TASK_VIEW)
    public ApiResponse<TaskRunRecorder.RunResult> run(@PathVariable String code) {
        return ApiResponse.ok(runner.runManual(code, UserContext.userId()));
    }
}
