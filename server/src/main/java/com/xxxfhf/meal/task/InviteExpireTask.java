package com.xxxfhf.meal.task;

import com.xxxfhf.meal.invite.service.InviteCodeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 邀请码过期标记任务。
 *
 * 只是把「过了 expire_at 但状态还是 unused」的码刷成 expired，让后台列表看起来准确。
 * 核销判定**不依赖**这个状态：核销 SQL 自带 expire_at > NOW() 条件，
 * 所以即使本任务停掉，过期码也绝不可能被用掉。
 *
 * <p>正因为「停掉也不影响业务」，它是 P2 级：失败只标黄，不进工作台红点。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InviteExpireTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(InviteExpireTask.class);

    private final InviteCodeService inviteCodeService;
    private final TaskRunRecorder recorder;

    public InviteExpireTask(InviteCodeService inviteCodeService, TaskRunRecorder recorder) {
        this.inviteCodeService = inviteCodeService;
        this.recorder = recorder;
    }

    @Override
    public TaskDef def() {
        return TaskDef.INVITE_EXPIRE;
    }

    /** 每 1 分钟一次。码量极小，扫描成本可忽略；列表查询前也会兜一次，不让商家看到「未使用」的过期码。 */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public void markExpired() {
        recorder.run(def(), TriggerType.SCHEDULE, 0L, this::execute);
    }

    @Override
    public int execute() {
        int affected = inviteCodeService.markExpired();
        if (affected > 0) {
            log.info("邀请码过期标记：{} 条", affected);
        }
        return affected;
    }
}
