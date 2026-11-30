package com.xxxfhf.meal.task;

import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * 日结兜底（P0-1）：替那些没被手动结账的日子把账固定下来。
 *
 * <p><b>为什么是「兜底」而不是「自动结账」</b>：结账时点本来就该由商家定 ——
 * 他知道尾款什么时候收齐。系统替他决定，就会切在「还没收完」的中间，
 * 上午收回的尾款全变成结账后的差异。但完全靠人点也不行：后台不是每天开的，
 * 忙起来连开三天没登录，那几天的账就一直浮动，月底再也说不清当时是什么样。
 *
 * <p>所以分工是：<b>商家随时可结，系统只保证不漏</b>。
 *
 * <p><b>时点为什么是 D+2 凌晨 2 点</b>：供餐日 D 的尾款多在 D+1 上午收齐
 * （配送单门口收现金、次日上门收）。等到 D+2 再兜底，那时基本都收完了，
 * 补收几乎不会发生。同时它晚于 00:10 的过期关单任务，结出来的数字是干净的。
 *
 * <p><b>回溯窗口</b>：默认最多补最近 30 天。上线前更早的历史不批量钉成「正式账」——
 * 那些日子的数据本身可能不完整，一次性盖上章反而制造了一份不可信的账。
 * 需要时可以在对账页逐日手动结。
 */
@Component
@ConditionalOnProperty(prefix = "app.schedule", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FinanceCloseTask {

    private static final Logger log = LoggerFactory.getLogger(FinanceCloseTask.class);

    /** 系统操作人固定写 0，与 refund_operator 的约定一致 */
    private static final long SYSTEM_OPERATOR = 0L;

    private final JdbcTemplate jdbcTemplate;
    private final FinanceSnapshotService snapshotService;
    private final ServeDateClock clock;

    /** 兜底最多往回看多少天；设 0 表示只补「到期那一天」 */
    @Value("${app.finance.close-lookback-days:30}")
    private int lookbackDays;

    public FinanceCloseTask(JdbcTemplate jdbcTemplate, FinanceSnapshotService snapshotService,
                            ServeDateClock clock) {
        this.jdbcTemplate = jdbcTemplate;
        this.snapshotService = snapshotService;
        this.clock = clock;
    }

    @Scheduled(cron = "${app.schedule.finance-close-cron}")
    public void scan() {
        try {
            LocalDate today = clock.today();
            // 供餐日之后第 2 天才到期：D+1 那天还在收尾款，不该提前盖章
            LocalDate due = today.minusDays(2);
            LocalDate floor = lookbackDays <= 0 ? due : due.minusDays(lookbackDays - 1L);
            if (floor.isAfter(due)) {
                floor = due;
            }

            List<LocalDate> dates = jdbcTemplate.queryForList(
                    "SELECT DISTINCT o.serve_date FROM `order` o "
                            + "WHERE o.serve_date BETWEEN ? AND ? "
                            + "AND NOT EXISTS (SELECT 1 FROM finance_daily_snapshot s "
                            + "                WHERE s.serve_date = o.serve_date) "
                            + "ORDER BY o.serve_date ASC",
                    LocalDate.class, floor, due);

            if (dates.isEmpty()) {
                log.debug("日结兜底：无待结日期（{} ~ {}）", floor, due);
                return;
            }

            int closed = 0;
            for (LocalDate date : dates) {
                try {
                    snapshotService.close(date, FinanceSnapshotService.TRIGGER_AUTO,
                            SYSTEM_OPERATOR, null);
                    closed++;
                } catch (Exception ex) {
                    // 单日失败不中断整批：某天数据异常不该让后面几天都结不了
                    log.error("日结兜底失败 serveDate={}", date, ex);
                }
            }
            log.info("日结兜底完成：待结 {} 天，实际生成 {} 份快照", dates.size(), closed);
        } catch (Exception ex) {
            // 定时任务异常不能抛出去，否则调度线程会静默停止后续触发
            log.error("日结兜底任务执行失败", ex);
        }
    }
}
