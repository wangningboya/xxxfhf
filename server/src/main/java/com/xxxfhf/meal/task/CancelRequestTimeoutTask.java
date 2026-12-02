package com.xxxfhf.meal.task;

import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.order.domain.OrderQuery;
import com.xxxfhf.meal.order.service.OrderAdminService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 取消申请超时自动同意（N-14）。
 *
 * 解决的问题：用户截单后提交退订申请，商家一直不处理，订单卡在待接单，
 * 份数一直被占 —— 这份盒饭再也卖不出去，用户也不知道到底批不批。
 *
 * <p>P0-4 起区分两类单笔异常：{@link BizException}（商家恰好同时处理了这一单）
 * 属正常竞争，只计数不报警；其余异常计失败并让整条记录标 fail ——
 * 否则「3 单一直批不动」这件事永远只在日志里。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CancelRequestTimeoutTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(CancelRequestTimeoutTask.class);

    private final JdbcTemplate jdbcTemplate;
    private final ConfigService configService;
    private final OrderAdminService orderAdminService;
    private final TaskRunRecorder recorder;

    public CancelRequestTimeoutTask(JdbcTemplate jdbcTemplate, ConfigService configService,
                                    OrderAdminService orderAdminService, TaskRunRecorder recorder) {
        this.jdbcTemplate = jdbcTemplate;
        this.configService = configService;
        this.orderAdminService = orderAdminService;
        this.recorder = recorder;
    }

    @Override
    public TaskDef def() {
        return TaskDef.CANCEL_REQUEST_TIMEOUT;
    }

    @Scheduled(cron = "${app.schedule.cancel-request-cron}")
    public void scan() {
        recorder.run(def(), TriggerType.SCHEDULE, 0L, this::execute);
    }

    @Override
    public int execute() {
        int hours = configService.getInt(ConfigKey.CANCEL_REQUEST_TIMEOUT_HOURS, 0);
        if (hours <= 0) {
            // 配置为 0 = 关闭自动同意，这条日志用 debug，免得每 10 分钟刷一次。
            // 这不算失败：功能被主动关掉，记 success + 0 条才是实情
            log.debug("取消申请自动同意已关闭（cancelRequestTimeoutHours={}）", hours);
            return 0;
        }
        List<Long> ids = jdbcTemplate.queryForList(OrderQuery.CANCEL_REQUEST_SCAN_SQL,
                Long.class, hours, OrderQuery.SCAN_BATCH_LIMIT);
        if (ids.isEmpty()) {
            log.debug("取消申请超时扫描：无命中");
            return 0;
        }

        int approved = 0;
        int skipped = 0;
        int failed = 0;
        String firstError = null;
        for (Long orderId : ids) {
            try {
                orderAdminService.autoApproveCancelRequest(orderId, hours);
                approved++;
            } catch (BizException ex) {
                // 商家恰好同时手动处理了这一单：并发下的正常结果，不该算任务失败
                skipped++;
                log.debug("自动同意跳过 orderId={}（{}）", orderId, ex.getMessage());
            } catch (Exception ex) {
                failed++;
                if (firstError == null) {
                    firstError = "orderId=" + orderId + "：" + ex.getMessage();
                }
                log.error("自动同意取消失败 orderId={}", orderId, ex);
            }
        }
        log.info("取消申请超时扫描：命中 {} 单（门槛 {} 小时），自动同意 {} 单，跳过 {} 单",
                ids.size(), hours, approved, skipped);
        if (failed > 0) {
            throw new TaskPartialFailureException(ids.size(), failed, firstError);
        }
        return approved;
    }
}
