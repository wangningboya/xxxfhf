package com.xxxfhf.meal.task.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.task.TaskDef;
import com.xxxfhf.meal.task.TaskRunner;
import com.xxxfhf.meal.task.domain.TaskRunLog;
import com.xxxfhf.meal.task.mapper.TaskRunLogMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.env.MockEnvironment;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 任务健康判定（P0-4）。
 *
 * <p>这套判定的输出就是工作台上的那个红点，所以每条规则都用「这个任务、这个状态、
 * 会不会亮红」来钉。三个最容易写错的地方：
 * <ul>
 *   <li>用「上次执行」算超期 —— 连续失败时上次执行是刚刚，看起来一切正常；</li>
 *   <li>没有记录就判红 —— 新部署第一天满屏告警，之后没人再看；</li>
 *   <li>清理类任务失败也亮红 —— 表变大和账错了不是一个量级，混在一起真异常会被稀释。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class TaskHealthServiceTest {

    private static final List<String> ALL_CODES = new ArrayList<>();

    static {
        for (TaskDef def : TaskDef.values()) {
            ALL_CODES.add(def.code());
        }
    }

    @Mock
    private TaskRunLogMapper mapper;
    @Mock
    private TaskRunner runner;
    @Mock
    private AuditService auditService;

    private TaskHealthService service;

    /**
     * 预热 lambda 缓存：测试要用 wrapper 的 SQL 片段反查 taskCode，
     * 而没有 MyBatis 上下文时 {@code LambdaQueryWrapper} 会抛「can not find lambda cache」。
     */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, TaskRunLog.class);
    }

    @BeforeEach
    void setUp() {
        service = new TaskHealthService(mapper, runner, auditService, new MockEnvironment());
        lenient().when(runner.enabledCodes()).thenReturn(ALL_CODES);
        lenient().when(auditService.operatorName(anyLong())).thenReturn("张三");
    }

    /* ==================== 造数据 ==================== */

    private static TaskRunLog row(String code, String result, LocalDateTime startedAt) {
        TaskRunLog row = new TaskRunLog();
        row.setTaskCode(code);
        row.setResult(result);
        row.setTriggerType("schedule");
        row.setOperatorId(0L);
        row.setStartedAt(startedAt);
        row.setFinishedAt(startedAt.plusSeconds(1));
        row.setDurationMs(1000);
        row.setAffectedRows(0);
        row.setInstance("test");
        return row;
    }

    /** 按 code 分发不同记录：health() 会对 7 个任务各查一次 */
    private void stub(Map<String, List<TaskRunLog>> byCode) {
        // doAnswer 而不是 when(...).thenAnswer(...)：后者会先真的调一次 mock，
        // 已有 stub 的 Answer 会拿到 null 参数直接 NPE（同一用例第二次 stub 时必踩）
        doAnswer(inv -> {
            AbstractWrapper<?, ?, ?> wrapper = inv.getArgument(0);
            wrapper.getSqlSegment();
            String code = wrapper.getParamNameValuePairs().values().stream()
                    .filter(v -> v instanceof String)
                    .map(String::valueOf)
                    .findFirst()
                    .orElse(null);
            return byCode.getOrDefault(code, List.of());
        }).when(mapper).selectList(any());
    }

    private TaskHealthService.TaskHealth item(TaskHealthService.TaskHealthView view, String code) {
        return view.tasks().stream()
                .filter(t -> code.equals(t.code()))
                .findFirst()
                .orElseThrow();
    }

    /* ==================== 用例 ==================== */

    @Test
    @DisplayName("一条记录都没有（新部署）：全部「等待首次执行」，不判红")
    void noRecordsMeansNeverNotFailure() {
        stub(Map.of());

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(view.overall()).isEqualTo("ok");
        assertThat(view.abnormalCount()).isZero();
        assertThat(view.message()).contains("等待首次执行");
        assertThat(item(view, "expire-order").status()).isEqualTo("never");
    }

    @Test
    @DisplayName("刚跑过且成功：正常，工作台给「最近执行 X 分钟前」")
    void recentSuccessIsOk() {
        stub(Map.of("prepay-release",
                List.of(row("prepay-release", "success", LocalDateTime.now().minusMinutes(2)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "prepay-release").status()).isEqualTo("ok");
        assertThat(view.message()).contains("最近执行").contains("分钟前");
        assertThat(view.overall()).isEqualTo("ok");
    }

    @Test
    @DisplayName("P0 任务失败一次就亮红：一天只跑一次，等不到第二次")
    void p0FailsOnceIsAbnormal() {
        stub(Map.of("expire-order",
                List.of(row("expire-order", "fail", LocalDateTime.now().minusMinutes(1)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "expire-order").status()).isEqualTo("fail");
        assertThat(item(view, "expire-order").failStreak()).isEqualTo(1);
        assertThat(view.abnormalCount()).isEqualTo(1);
        assertThat(view.overall()).isEqualTo("fail");
        assertThat(view.message()).contains("1 个定时任务异常");
    }

    @Test
    @DisplayName("P1 任务失败一次只标红不打扰；连续两次才升级")
    void p1NeedsTwoConsecutiveFailures() {
        LocalDateTime now = LocalDateTime.now();
        stub(Map.of("prepay-release", List.of(
                row("prepay-release", "fail", now.minusMinutes(2)))));

        TaskHealthService.TaskHealthView one = service.health();
        assertThat(item(one, "prepay-release").status()).isEqualTo("warn");
        assertThat(one.abnormalCount()).isZero();

        // 新的 stub 覆盖：连续两条 fail
        stub(Map.of("prepay-release", List.of(
                row("prepay-release", "fail", now.minusMinutes(2)),
                row("prepay-release", "fail", now.minusMinutes(7)))));
        TaskHealthService.TaskHealthView two = service.health();
        assertThat(item(two, "prepay-release").status()).isEqualTo("fail");
        assertThat(item(two, "prepay-release").failStreak()).isEqualTo(2);
    }

    @Test
    @DisplayName("中间成功过一次就重新计数：不是「历史上有两次失败」")
    void streakResetsAfterSuccess() {
        LocalDateTime now = LocalDateTime.now();
        // 三条都落在当前周期内（1/2/3 分钟前）：这条用例只钉「连续失败怎么数」，
        // 时间戳要是跨出周期就会顺带触发超期，断言会被另一个规则抢走
        stub(Map.of("prepay-release", List.of(
                row("prepay-release", "fail", now.minusMinutes(1)),
                row("prepay-release", "success", now.minusMinutes(2)),
                row("prepay-release", "fail", now.minusMinutes(3)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "prepay-release").failStreak()).isEqualTo(1);
        assertThat(item(view, "prepay-release").status()).isEqualTo("warn");
    }

    @Test
    @DisplayName("一直在跑但一直失败：不写「超期未执行」，否则商家会去查调度和机器")
    void keepsRunningButFailingIsNotOverdue() {
        LocalDateTime now = LocalDateTime.now();
        // 三天没成功过，但 1 分钟前刚跑过（失败）：这个任务在跑，问题在任务自己身上
        stub(Map.of("prepay-release", List.of(
                row("prepay-release", "fail", now.minusMinutes(1)),
                row("prepay-release", "fail", now.minusMinutes(6)),
                row("prepay-release", "success", now.minusDays(3)))));

        TaskHealthService.TaskHealthView view = service.health();

        TaskHealthService.TaskHealth item = item(view, "prepay-release");
        assertThat(item.overdue()).isFalse();
        // 连续两次 → P1 升级为红点；红点照旧，只是文案指向「连续失败」
        assertThat(item.status()).isEqualTo("fail");
        assertThat(item.failStreak()).isEqualTo(2);
    }

    @Test
    @DisplayName("失败一次之后调度彻底停掉：仍然算超期（不能因为「跑过」就放过）")
    void failedOnceThenWentSilentIsOverdue() {
        LocalDateTime now = LocalDateTime.now();
        // 最后一次记录是 40 分钟前的一次失败，之后一次都没再跑（5 分钟任务早该跑 8 次了）
        stub(Map.of("prepay-release", List.of(
                row("prepay-release", "fail", now.minusMinutes(40)),
                row("prepay-release", "success", now.minusDays(3)))));

        TaskHealthService.TaskHealthView view = service.health();

        TaskHealthService.TaskHealth item = item(view, "prepay-release");
        assertThat(item.overdue()).isTrue();
        assertThat(item.status()).isEqualTo("overdue");
    }

    @Test
    @DisplayName("清理类失败只标黄，永不进红点：表变大和账错了不是一个量级")
    void cleanupFailureNeverTurnsRed() {
        LocalDateTime now = LocalDateTime.now();
        stub(Map.of("qr-cleanup", List.of(
                row("qr-cleanup", "fail", now.minusMinutes(2)),
                row("qr-cleanup", "fail", now.minusDays(1)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "qr-cleanup").status()).isEqualTo("warn");
        assertThat(view.abnormalCount()).isZero();
    }

    @Test
    @DisplayName("超期未执行：上次成功是 30 分钟前（5 分钟任务），判定异常而不是「正常」")
    void overdueWhenLastSuccessTooOld() {
        stub(Map.of("prepay-release",
                List.of(row("prepay-release", "success", LocalDateTime.now().minusMinutes(30)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "prepay-release").overdue()).isTrue();
        assertThat(item(view, "prepay-release").status()).isEqualTo("overdue");
        assertThat(view.abnormalCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("一条成功记录都没有：算不出「下次该跑」，只能靠连续失败兜住")
    void noSuccessRecordFallsBackToStreak() {
        LocalDateTime now = LocalDateTime.now();
        // 刚失败过（1 分钟前），但已经 3 天没成功
        stub(Map.of("finance-close", List.of(
                row("finance-close", "fail", now.minusMinutes(1)),
                row("finance-close", "fail", now.minusDays(3)))));

        TaskHealthService.TaskHealthView view = service.health();

        TaskHealthService.TaskHealth item = item(view, "finance-close");
        assertThat(item.lastRunAt()).isNotNull();
        assertThat(item.lastSuccessAt()).isNull();
        // 没有成功记录就无法反推下次该跑，靠连续失败兜住
        assertThat(item.status()).isEqualTo("fail");
    }

    @Test
    @DisplayName("清理类超期只标黄：删旧数据晚一天不影响任何人")
    void cleanupOverdueIsWarnOnly() {
        stub(Map.of("message-cleanup",
                List.of(row("message-cleanup", "success", LocalDateTime.now().minusDays(3)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "message-cleanup").status()).isEqualTo("warn");
        assertThat(view.abnormalCount()).isZero();
    }

    @Test
    @DisplayName("调度关闭（bean 不存在）：标「未启用」，不算异常")
    void disabledTaskIsNotAbnormal() {
        List<String> withoutQr = new ArrayList<>(ALL_CODES);
        withoutQr.remove("qr-cleanup");
        when(runner.enabledCodes()).thenReturn(withoutQr);
        stub(Map.of());

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "qr-cleanup").status()).isEqualTo("disabled");
        assertThat(view.abnormalCount()).isZero();
        assertThat(view.warnCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("影响行数的单位按任务区分：商家看得懂「释放 3 单」而不是「影响 3 行」")
    void affectedUnitPerTask() {
        stub(Map.of("prepay-release",
                List.of(row("prepay-release", "success", LocalDateTime.now().minusMinutes(1)))));

        TaskHealthService.TaskHealthView view = service.health();

        assertThat(item(view, "prepay-release").affectedUnit()).isEqualTo("单释放");
        assertThat(item(view, "finance-close").affectedUnit()).isEqualTo("天结账");
    }

    @Test
    @DisplayName("历史列表：定时记录显示「系统」，只有手动记录才去查姓名（避免 N+1）")
    void runsOnlyResolveOperatorForManualRows() {
        TaskRunLog manual = row("expire-order", "success", LocalDateTime.now());
        manual.setTriggerType("manual");
        manual.setOperatorId(9L);
        when(mapper.selectList(any())).thenReturn(List.of(manual));

        List<TaskHealthService.RunRow> rows = service.runs("expire-order", 20);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).operator()).isEqualTo("张三");
        assertThat(rows.get(0).triggerLabel()).isEqualTo("手动");
        verify(auditService).operatorName(9L);
    }

    @Test
    @DisplayName("历史列表：定时记录不查用户表")
    void runsSkipOperatorLookupForScheduledRows() {
        when(mapper.selectList(any())).thenReturn(
                List.of(row("expire-order", "success", LocalDateTime.now())));

        List<TaskHealthService.RunRow> rows = service.runs("expire-order", 20);

        assertThat(rows.get(0).operator()).isEqualTo("系统");
        verify(auditService, never()).operatorName(anyLong());
    }

    @Test
    @DisplayName("历史列表 limit 夹在 1~200：页面传 100000 不该把整张表拉出来")
    void runsClampLimitStillWorks() {
        when(mapper.selectList(any())).thenReturn(List.of());

        // 上下界都试一遍：夹紧逻辑写在实现里，这里保证极端入参不会抛
        assertThat(service.runs(null, 100000)).isEmpty();
        assertThat(service.runs(null, 0)).isEmpty();
        assertThat(service.runs(null, null)).isEmpty();
    }
}
