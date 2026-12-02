package com.xxxfhf.meal.task;

import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.service.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * 过期未接单自动关闭（v3.50 / 需求 4.9 / `F-E11`）。
 *
 * <p>扫描 {@code serve_date < 今天} 且仍是待接单的订单，逐单交给
 * {@link OrderService#expirePending(Long)}：转已取消、释放份数、已收钱转待退款、给用户发站内消息。
 *
 * <p>为什么是「供餐日次日」而不是「截单后」：截单在供餐日前一天，商家多半第二天早上才统一接单。
 * 截单一过就关，等于把当天所有订单都废掉 —— 这正是现有超时释放任务**只释放份数、不改状态**的原因。
 * 只有这一天过完，才算真的没人管。
 *
 * <p>逐单独立事务（由 {@code expirePending} 的 {@code @Transactional} 保证）：
 * 一单数据异常不该让后面几十单都关不掉。
 *
 * <p>P0-4 起：这是 **P0 级任务**（一天只跑一次，失败一次就错一整天），单次失败即告警；
 * 汇总消息加了「关闭 0 单不发」的守卫 —— 否则手动点一次也会给商家推一条
 * 「今天关闭了 0 单」的骚扰。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ExpireOrderTask implements ScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(ExpireOrderTask.class);

    /** 一次最多处理多少单，避免历史脏数据一次扫出几万条 */
    private static final int BATCH_LIMIT = 500;

    private static final String SCAN_SQL = "SELECT id FROM `order` "
            + "WHERE status = 'pending_accept' AND serve_date < ? "
            + "ORDER BY serve_date ASC, id ASC LIMIT ?";

    private final JdbcTemplate jdbcTemplate;
    private final OrderService orderService;
    private final NotifyService notifyService;
    private final ServeDateClock clock;
    private final TaskRunRecorder recorder;

    public ExpireOrderTask(JdbcTemplate jdbcTemplate, OrderService orderService,
                           NotifyService notifyService, ServeDateClock clock,
                           TaskRunRecorder recorder) {
        this.jdbcTemplate = jdbcTemplate;
        this.orderService = orderService;
        this.notifyService = notifyService;
        this.clock = clock;
        this.recorder = recorder;
    }

    @Override
    public TaskDef def() {
        return TaskDef.EXPIRE_ORDER;
    }

    @Scheduled(cron = "${app.schedule.expire-order-cron}")
    public void scan() {
        recorder.run(def(), TriggerType.SCHEDULE, 0L, this::execute);
    }

    @Override
    public int execute() {
        LocalDate today = clock.today();
        List<Long> ids = jdbcTemplate.queryForList(SCAN_SQL, Long.class, today, BATCH_LIMIT);
        if (ids.isEmpty()) {
            log.debug("过期未接单扫描：无命中（today={}）", today);
            return 0;
        }

        int closed = 0;
        int failed = 0;
        String firstError = null;
        for (Long orderId : ids) {
            try {
                if (orderService.expirePending(orderId)) {
                    closed++;
                }
            } catch (Exception ex) {
                failed++;
                if (firstError == null) {
                    firstError = "orderId=" + orderId + "：" + ex.getMessage();
                }
                log.error("关闭过期订单失败 orderId={}", orderId, ex);
            }
        }
        log.info("过期未接单扫描：命中 {} 单，实际关闭 {} 单", ids.size(), closed);
        // 商家只收一条汇总：早上不该被几十条「已自动关闭」刷屏。
        // 0 单不发：手动执行或空跑时会多一条「关闭了 0 单」的无意义推送
        if (closed > 0) {
            notifyService.orderExpiredSummary(closed);
        }
        if (failed > 0) {
            throw new TaskPartialFailureException(ids.size(), failed, firstError);
        }
        return closed;
    }
}
